package io.github.beingnoability.uvuplayer.danmaku.render

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas as AndroidCanvas
import android.graphics.LightingColorFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Looper
import android.text.TextPaint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil

/**
 * Android Atlas 批渲染弹幕内核。
 * 在 2.7GB 内存的 Android TV 上支持通过 maxPages=4（16MiB 像素预算）限制内存，
 * 手机端保留 maxPages=8（32MiB 像素预算）。
 */
internal class AndroidAtlasDanmakuEngine(
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
    private val maxPages: Int = DEFAULT_MAX_PAGES,
    private val cacheMax: Int = DEFAULT_CACHE_MAX,
) : BaseDanmakuEngine() {

    private data class CacheKey(
        val text: String,
        val fontBits: Int,
        val strokeBits: Int,
    )

    private data class TextMetrics(
        val width: Int,
        val height: Int,
        val padding: Int,
    )

    private data class AtlasRegion(
        val page: AtlasPage,
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        var activeUsers: Int = 0,
    )

    private data class DirectTextPayload(val metrics: TextMetrics)

    private val cache = LinkedHashMap<CacheKey, AtlasRegion>(256, 0.75f, true)
    private val pages = ArrayList<AtlasPage>(maxPages)
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
    private val directTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val vertexBatch = AndroidAtlasVertexBatch(maxQuads = MAX_BATCH_QUADS)
    private val fallbackColorFilters = object : LinkedHashMap<Int, LightingColorFilter>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, LightingColorFilter>?): Boolean =
            size > MAX_FALLBACK_COLOR_FILTERS
    }
    private var rasterMissesThisFrame = 0

    private val measurePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    internal val cachedRegionCount: Int get() = cache.size
    internal val atlasPageCount: Int get() = pages.size
    internal val residentKeyTotal: Int get() = pages.sumOf { it.residentKeys.size }
    internal val atlasPixelBytes: Long get() = pages.size.toLong() * pageSize * pageSize * BYTES_PER_PIXEL
    internal val vertexCapacity: Int get() = vertexBatch.capacity
    internal val maxHoleCount: Int get() = pages.maxOfOrNull { it.holeCount } ?: 0
    internal var lastDrawBatchCount: Int = 0
        private set
    internal var lastDrawQuadCount: Int = 0
        private set
    internal var rasterCount: Int = 0
        private set
    internal var evictionCount: Int = 0
        private set
    internal var directTextFallbackCount: Int = 0
        private set
    internal var atlasInsertionFailureCount: Int = 0
        private set

    private val pendingTrimMemory = AtomicBoolean(false)

    init {
        require(pageSize >= MIN_PAGE_SIZE) { "atlas page 太小: $pageSize" }
        require(maxPages in 1..MAX_PAGE_COUNT) { "atlas page 数必须在 1..$MAX_PAGE_COUNT" }
        require(cacheMax > 0) { "atlas cacheMax 必须大于 0" }
        registerActiveEngine(this)
    }

    override fun engineName(): String = "android-atlas"

    override fun onEntriesReplaced() = releaseAtlas()

    // TV 密度归一化或字号倍率变化时释放旧字形页，避免 4 页 16MiB 池残留旧尺寸废字形
    override fun onFontScaleChanged() = releaseAtlas()

    override fun onDispose() {
        unregisterActiveEngine(this)
        super.onDispose()
    }

    /** 显式低内存缓存回收：释放当前屏幕活跃引用与 LRU 字形区缓存、所有 ARGB_8888 Atlas 页面位图。 */
    internal fun trimMemory() {
        val onMainThread = runCatching { Looper.getMainLooper()?.thread == Thread.currentThread() }.getOrDefault(false)
        if (onMainThread) {
            pendingTrimMemory.set(false)
            performTrimMemoryReset()
        } else {
            pendingTrimMemory.set(true)
        }
    }

    override fun onActiveRemoved(item: ActiveDanmaku) {
        (item.payload as? AtlasRegion)?.let { region ->
            region.activeUsers = (region.activeUsers - 1).coerceAtLeast(0)
        }
    }

    override fun onFrameStarted() {
        if (pendingTrimMemory.compareAndSet(true, false)) {
            performTrimMemoryReset()
        }
        rasterMissesThisFrame = 0
    }

    private fun performTrimMemoryReset() {
        resetActiveForMemoryTrim()
        releaseAtlas()
    }

    override fun shouldDeferActivation(entry: DanmakuEntry): Boolean {
        if (rasterMissesThisFrame < MAX_RASTER_MISSES_PER_FRAME) return false
        val fontPx = effectiveFontSp() * fontScalePx
        val key = CacheKey(entry.text, fontPx.toRawBits(), config.strokeWidth.toRawBits())
        return !cache.containsKey(key)
    }

    override fun activationCandidateBudgetPerFrame(): Int = MAX_ACTIVATION_CANDIDATES_PER_FRAME

    override fun activate(e: DanmakuEntry, posSec: Double, screenW: Float, baseSpeed: Float): Boolean {
        if (e.text.isEmpty()) return false
        val fontPx = effectiveFontSp() * fontScalePx
        val key = CacheKey(e.text, fontPx.toRawBits(), config.strokeWidth.toRawBits())
        val cached = cache[key]
        val metrics = cached?.let { TextMetrics(it.width, it.height, 0) } ?: measure(key)
        if (metrics.width <= 0 || metrics.height <= 0) return false
        val width = metrics.width.toFloat()
        val lane = when (e.mode) {
            DanmakuMode.SCROLL -> scrollAllocator.findAvailableLane(e.timeSec, baseSpeed)
            DanmakuMode.TOP -> topAllocator.findAvailableLane(e.timeSec)
            DanmakuMode.BOTTOM -> bottomAllocator.findAvailableLane(e.timeSec)
            else -> -1
        }
        if (lane < 0) return false

        val region = cached ?: run {
            rasterMissesThisFrame++
            ensureRegion(key, metrics)
        }
        val payload: Any = region?.also { it.activeUsers++ } ?: DirectTextPayload(metrics).also {
            atlasInsertionFailureCount++
        }

        when (e.mode) {
            DanmakuMode.SCROLL -> scrollAllocator.occupy(lane, e.timeSec, width)
            DanmakuMode.TOP -> topAllocator.occupy(lane, e.timeSec, FIXED_DURATION)
            DanmakuMode.BOTTOM -> bottomAllocator.occupy(lane, e.timeSec, FIXED_DURATION)
            else -> return false
        }

        val x = if (e.mode == DanmakuMode.TOP || e.mode == DanmakuMode.BOTTOM) {
            (screenW - width) / 2f
        } else {
            (screenW - (posSec - e.timeSec) * baseSpeed).toFloat()
        }
        active.add(ActiveDanmaku(e, lane, width, x, payload))
        return true
    }

    override fun draw(scope: DrawScope) {
        lastDrawBatchCount = 0
        lastDrawQuadCount = 0
        if (active.isEmpty()) return
        val screenHeight = scope.size.height
        scope.drawIntoCanvas { composeCanvas ->
            val nativeCanvas = composeCanvas.nativeCanvas
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && nativeCanvas.isHardwareAccelerated) {
                drawVertexBatches(nativeCanvas, screenHeight)
            } else {
                drawBitmapFallback(nativeCanvas, screenHeight)
            }
        }
    }

    private fun drawVertexBatches(canvas: AndroidCanvas, screenHeight: Float) {
        drawPaint.colorFilter = null
        vertexBatch.reset()
        var currentPage: AtlasPage? = null
        for (index in active.indices) {
            val item = active[index]
            val direct = item.payload as? DirectTextPayload
            if (direct != null) {
                flushVertexBatch(canvas, currentPage)
                vertexBatch.reset()
                currentPage = null
                val y = laneY(item.entry.mode, item.lane, screenHeight) +
                    (laneHeight - direct.metrics.height) / 2f
                drawDirectText(canvas, item, direct.metrics, y)
                continue
            }
            val region = item.payload as? AtlasRegion ?: continue
            if (region.page.isClosed) {
                flushVertexBatch(canvas, currentPage)
                vertexBatch.reset()
                currentPage = null
                val padding = ceil(config.strokeWidth.coerceAtLeast(0f)).toInt() + 1
                val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - region.height) / 2f
                drawDirectText(canvas, item, TextMetrics(region.width, region.height, padding), y)
                continue
            }
            if (currentPage !== region.page || vertexBatch.quadCount >= MAX_BATCH_QUADS) {
                flushVertexBatch(canvas, currentPage)
                vertexBatch.reset()
                currentPage = region.page
            }
            val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - region.height) / 2f
            if (!vertexBatch.add(
                    x = item.x,
                    y = y,
                    srcLeft = region.left,
                    srcTop = region.top,
                    width = region.width,
                    height = region.height,
                    color = item.entry.color,
                )
            ) break
            lastDrawQuadCount++
        }
        flushVertexBatch(canvas, currentPage)
    }

    private fun flushVertexBatch(canvas: AndroidCanvas, page: AtlasPage?) {
        if (page == null || vertexBatch.quadCount == 0) return
        page.drawVertices(canvas, vertexBatch, drawPaint)
        lastDrawBatchCount++
    }

    private fun drawBitmapFallback(canvas: AndroidCanvas, screenHeight: Float) {
        drawPaint.shader = null
        for (index in active.indices) {
            val item = active[index]
            val direct = item.payload as? DirectTextPayload
            if (direct != null) {
                val y = laneY(item.entry.mode, item.lane, screenHeight) +
                    (laneHeight - direct.metrics.height) / 2f
                drawDirectText(canvas, item, direct.metrics, y)
                continue
            }
            val region = item.payload as? AtlasRegion ?: continue
            if (region.page.isClosed) {
                val padding = ceil(config.strokeWidth.coerceAtLeast(0f)).toInt() + 1
                val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - region.height) / 2f
                drawDirectText(canvas, item, TextMetrics(region.width, region.height, padding), y)
                continue
            }
            val colorFilter = fallbackColorFilters.getOrPut(item.entry.color) {
                LightingColorFilter(item.entry.color, 0)
            }
            if (drawPaint.colorFilter !== colorFilter) drawPaint.colorFilter = colorFilter
            val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - region.height) / 2f
            srcRect.set(region.left, region.top, region.left + region.width, region.top + region.height)
            dstRect.set(item.x, y, item.x + region.width, y + region.height)
            canvas.drawBitmap(region.page.bitmap, srcRect, dstRect, drawPaint)
            lastDrawBatchCount++
            lastDrawQuadCount++
        }
    }

    private fun drawDirectText(canvas: AndroidCanvas, item: ActiveDanmaku, metrics: TextMetrics, y: Float) {
        val fontPx = effectiveFontSp() * fontScalePx
        val strokePx = config.strokeWidth.coerceAtLeast(0f)
        directTextPaint.textSize = fontPx
        val ascent = -ceil(directTextPaint.ascent().toDouble()).toInt()
        val baseline = y + metrics.padding + ascent
        val textX = item.x + metrics.padding
        if (strokePx > 0f) {
            directTextPaint.style = Paint.Style.STROKE
            directTextPaint.strokeWidth = strokePx
            directTextPaint.color = android.graphics.Color.BLACK
            canvas.drawText(item.entry.text, textX, baseline, directTextPaint)
        }
        directTextPaint.style = Paint.Style.FILL
        directTextPaint.color = rgbToAndroid(item.entry.color)
        canvas.drawText(item.entry.text, textX, baseline, directTextPaint)
        directTextFallbackCount++
        lastDrawBatchCount++
        lastDrawQuadCount++
    }

    private fun rgbToAndroid(rgb: Int): Int = android.graphics.Color.rgb(
        (rgb shr 16) and 0xFF,
        (rgb shr 8) and 0xFF,
        rgb and 0xFF,
    )

    private fun ensureRegion(key: CacheKey, metrics: TextMetrics): AtlasRegion? {
        if (metrics.width + ATLAS_GUTTER * 2 > pageSize || metrics.height + ATLAS_GUTTER * 2 > pageSize) {
            return null
        }

        if (cache.size < cacheMax) insertDirect(key, metrics)?.let { return it }

        var removed = 0
        var scanned = 0
        val iterator = cache.entries.iterator()
        while (iterator.hasNext() && removed < MAX_EVICTIONS_PER_MISS && scanned < MAX_EVICTION_CANDIDATES) {
            val node = iterator.next()
            scanned++
            val region = node.value
            if (region.activeUsers > 0) continue
            region.page.release(region)
            region.page.residentKeys.remove(node.key)
            iterator.remove()
            removed++
            evictionCount++
            if (cache.size < cacheMax) insertDirect(key, metrics)?.let { return it }
        }
        return null
    }

    private fun insertDirect(key: CacheKey, metrics: TextMetrics): AtlasRegion? {
        pages.forEach { page ->
            page.add(key, metrics)?.let { region ->
                cache[key] = region
                page.residentKeys.add(key)
                rasterCount++
                return region
            }
        }
        if (pages.size >= maxPages) return null
        val page = AtlasPage(pages.size, pageSize).also(pages::add)
        val region = page.add(key, metrics) ?: return null
        cache[key] = region
        page.residentKeys.add(key)
        rasterCount++
        return region
    }

    private fun measure(key: CacheKey): TextMetrics {
        val fontPx = Float.fromBits(key.fontBits)
        val strokePx = Float.fromBits(key.strokeBits).coerceAtLeast(0f)
        val padding = ceil(strokePx).toInt() + 1
        measurePaint.textSize = fontPx
        val ascent = -ceil(measurePaint.ascent().toDouble()).toInt()
        val descent = ceil(measurePaint.descent().toDouble()).toInt()
        val width = (ceil(measurePaint.measureText(key.text).toDouble()).toInt() + padding * 2).coerceAtLeast(1)
        val height = (ascent + descent + padding * 2).coerceAtLeast(1)
        return TextMetrics(width, height, padding)
    }

    private fun releaseAtlas() {
        drawPaint.shader = null
        drawPaint.colorFilter = null
        fallbackColorFilters.clear()
        cache.clear()
        pages.forEach(AtlasPage::close)
        pages.clear()
        vertexBatch.reset()
        directTextFallbackCount = 0
        atlasInsertionFailureCount = 0
    }

    private class AtlasPage(
        val index: Int,
        private val size: Int,
    ) {
        val bitmap: Bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { it.eraseColor(0) }
        private val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        private val canvas = AndroidCanvas(bitmap)
        private val holes = IntArray(MAX_HOLES_PER_PAGE * HOLE_COMPONENTS)
        var holeCount: Int = 0
            private set
        private var allocatedHoleLeft = 0
        private var allocatedHoleTop = 0
        val residentKeys: MutableSet<CacheKey> = HashSet()
        private var cursorX = ATLAS_GUTTER
        private var cursorY = ATLAS_GUTTER
        private var rowHeight = 0
        private var closed = false
        val isClosed: Boolean get() = closed || bitmap.isRecycled

        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            typeface = Typeface.DEFAULT
        }
        private val eraserPaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }

        fun add(key: CacheKey, metrics: TextMetrics): AtlasRegion? {
            check(!closed) { "atlas page 已关闭" }
            val packedWidth = metrics.width + ATLAS_GUTTER
            val packedHeight = metrics.height + ATLAS_GUTTER
            if (packedWidth + ATLAS_GUTTER > size || packedHeight + ATLAS_GUTTER > size) return null
            if (allocateHole(packedWidth, packedHeight)) {
                val region = AtlasRegion(this, allocatedHoleLeft, allocatedHoleTop, metrics.width, metrics.height)
                drawText(key, metrics, region)
                return region
            }
            if (cursorX + packedWidth > size) {
                cursorX = ATLAS_GUTTER
                cursorY += rowHeight
                rowHeight = 0
            }
            if (cursorY + packedHeight > size) return null
            val region = AtlasRegion(this, cursorX, cursorY, metrics.width, metrics.height)
            drawText(key, metrics, region)
            cursorX += packedWidth
            rowHeight = maxOf(rowHeight, packedHeight)
            return region
        }

        fun release(region: AtlasRegion) {
            check(!closed) { "atlas page 已关闭" }
            canvas.drawRect(
                region.left.toFloat(),
                region.top.toFloat(),
                (region.left + region.width + ATLAS_GUTTER).toFloat(),
                (region.top + region.height + ATLAS_GUTTER).toFloat(),
                eraserPaint,
            )
            addHole(region.left, region.top, region.width + ATLAS_GUTTER, region.height + ATLAS_GUTTER)
        }

        private fun allocateHole(packedWidth: Int, packedHeight: Int): Boolean {
            for (index in 0 until holeCount) {
                val offset = index * HOLE_COMPONENTS
                val left = holes[offset]
                val top = holes[offset + 1]
                val width = holes[offset + 2]
                val height = holes[offset + 3]
                if (width < packedWidth || height < packedHeight) continue
                allocatedHoleLeft = left
                allocatedHoleTop = top
                removeHoleAt(index)
                val rightWidth = width - packedWidth
                val bottomHeight = height - packedHeight
                if (rightWidth > 0) addHole(left + packedWidth, top, rightWidth, packedHeight)
                if (bottomHeight > 0) addHole(left, top + packedHeight, width, bottomHeight)
                return true
            }
            return false
        }

        private fun addHole(initialLeft: Int, initialTop: Int, initialWidth: Int, initialHeight: Int) {
            if (initialWidth <= 0 || initialHeight <= 0) return
            var left = initialLeft
            var top = initialTop
            var width = initialWidth
            var height = initialHeight
            var merged: Boolean
            var mergeCount = 0
            do {
                merged = false
                for (index in 0 until holeCount) {
                    val offset = index * HOLE_COMPONENTS
                    val otherLeft = holes[offset]
                    val otherTop = holes[offset + 1]
                    val otherWidth = holes[offset + 2]
                    val otherHeight = holes[offset + 3]
                    val horizontal = top == otherTop && height == otherHeight &&
                        (left + width == otherLeft || otherLeft + otherWidth == left)
                    val vertical = left == otherLeft && width == otherWidth &&
                        (top + height == otherTop || otherTop + otherHeight == top)
                    if (!horizontal && !vertical) continue
                    if (horizontal) {
                        left = minOf(left, otherLeft)
                        width += otherWidth
                    } else {
                        top = minOf(top, otherTop)
                        height += otherHeight
                    }
                    removeHoleAt(index)
                    merged = true
                    mergeCount++
                    break
                }
            } while (merged && mergeCount < MAX_HOLE_MERGES_PER_INSERT)
            val targetIndex = if (holeCount < MAX_HOLES_PER_PAGE) {
                holeCount++
                holeCount - 1
            } else {
                var smallestIndex = 0
                var smallestArea = Int.MAX_VALUE
                for (index in 0 until holeCount) {
                    val candidate = index * HOLE_COMPONENTS
                    val area = holes[candidate + 2] * holes[candidate + 3]
                    if (area < smallestArea) {
                        smallestArea = area
                        smallestIndex = index
                    }
                }
                if (width * height <= smallestArea) return
                smallestIndex
            }
            val offset = targetIndex * HOLE_COMPONENTS
            holes[offset] = left
            holes[offset + 1] = top
            holes[offset + 2] = width
            holes[offset + 3] = height
        }

        private fun removeHoleAt(index: Int) {
            val last = holeCount - 1
            if (index != last) {
                val target = index * HOLE_COMPONENTS
                val source = last * HOLE_COMPONENTS
                holes[target] = holes[source]
                holes[target + 1] = holes[source + 1]
                holes[target + 2] = holes[source + 2]
                holes[target + 3] = holes[source + 3]
            }
            holeCount = last
        }

        fun drawVertices(target: AndroidCanvas, batch: AndroidAtlasVertexBatch, paint: Paint) {
            drawAndroidAtlasVertices(target, shader, batch, paint)
        }

        private fun drawText(key: CacheKey, metrics: TextMetrics, region: AtlasRegion) {
            val fontPx = Float.fromBits(key.fontBits)
            val strokePx = Float.fromBits(key.strokeBits).coerceAtLeast(0f)
            textPaint.textSize = fontPx
            val ascent = -ceil(textPaint.ascent().toDouble()).toInt()
            val baseline = (region.top + metrics.padding + ascent).toFloat()
            val textX = (region.left + metrics.padding).toFloat()
            if (strokePx > 0f) {
                textPaint.style = Paint.Style.STROKE
                textPaint.strokeWidth = strokePx
                textPaint.color = android.graphics.Color.BLACK
                canvas.drawText(key.text, textX, baseline, textPaint)
            }
            textPaint.style = Paint.Style.FILL
            textPaint.color = android.graphics.Color.WHITE
            canvas.drawText(key.text, textX, baseline, textPaint)
        }

        fun close() {
            if (closed) return
            closed = true
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    internal companion object {
        private const val MIN_PAGE_SIZE = 64
        private const val DEFAULT_PAGE_SIZE = 1024
        private const val DEFAULT_MAX_PAGES = 8
        private const val MAX_PAGE_COUNT = 8
        private const val DEFAULT_CACHE_MAX = 4096
        private const val MAX_RASTER_MISSES_PER_FRAME = 12
        private const val MAX_ACTIVATION_CANDIDATES_PER_FRAME = 256
        private const val MAX_EVICTIONS_PER_MISS = 8
        private const val MAX_EVICTION_CANDIDATES = 64
        private const val MAX_FALLBACK_COLOR_FILTERS = 64
        private const val MAX_HOLES_PER_PAGE = 256
        private const val MAX_HOLE_MERGES_PER_INSERT = 8
        private const val HOLE_COMPONENTS = 4
        private const val MAX_BATCH_QUADS = BaseDanmakuEngine.MAX_ON_SCREEN_HARD_LIMIT
        private const val ATLAS_GUTTER = 1
        private const val BYTES_PER_PIXEL = 4L

        private val instancesLock = Any()
        private val activeInstances: MutableSet<AndroidAtlasDanmakuEngine> =
            Collections.newSetFromMap(WeakHashMap())

        private fun registerActiveEngine(engine: AndroidAtlasDanmakuEngine) {
            synchronized(instancesLock) { activeInstances.add(engine) }
        }

        private fun unregisterActiveEngine(engine: AndroidAtlasDanmakuEngine) {
            synchronized(instancesLock) { activeInstances.remove(engine) }
        }

        fun trimAllActiveMemory() {
            val snapshot = synchronized(instancesLock) { activeInstances.toList() }
            snapshot.forEach { it.trimMemory() }
        }
    }
}

internal class AndroidAtlasVertexBatch(
    private val maxQuads: Int = BaseDanmakuEngine.MAX_ON_SCREEN_HARD_LIMIT,
    initialCapacity: Int = 256,
) {
    var positions = FloatArray(0)
        private set
    var textureCoordinates = FloatArray(0)
        private set
    var colors = IntArray(0)
        private set
    var indices = ShortArray(0)
        private set
    var quadCount: Int = 0
        private set
    val capacity: Int get() = colors.size / VERTICES_PER_QUAD
    val vertexFloatCount: Int get() = quadCount * POSITION_FLOATS_PER_QUAD
    val indexCount: Int get() = quadCount * INDICES_PER_QUAD

    init {
        require(maxQuads in 1..MAX_INDEXED_QUADS) { "quad 上限必须在 1..$MAX_INDEXED_QUADS" }
        ensureCapacity(initialCapacity.coerceIn(1, maxQuads))
    }

    fun reset() {
        quadCount = 0
    }

    fun add(
        x: Float,
        y: Float,
        srcLeft: Int,
        srcTop: Int,
        width: Int,
        height: Int,
        color: Int,
    ): Boolean {
        if (quadCount >= maxQuads) return false
        ensureCapacity(quadCount + 1)

        val positionOffset = quadCount * POSITION_FLOATS_PER_QUAD
        val right = x + width
        val bottom = y + height
        positions[positionOffset] = x
        positions[positionOffset + 1] = y
        positions[positionOffset + 2] = right
        positions[positionOffset + 3] = y
        positions[positionOffset + 4] = right
        positions[positionOffset + 5] = bottom
        positions[positionOffset + 6] = x
        positions[positionOffset + 7] = bottom

        val srcRight = (srcLeft + width).toFloat()
        val srcBottom = (srcTop + height).toFloat()
        textureCoordinates[positionOffset] = srcLeft.toFloat()
        textureCoordinates[positionOffset + 1] = srcTop.toFloat()
        textureCoordinates[positionOffset + 2] = srcRight
        textureCoordinates[positionOffset + 3] = srcTop.toFloat()
        textureCoordinates[positionOffset + 4] = srcRight
        textureCoordinates[positionOffset + 5] = srcBottom
        textureCoordinates[positionOffset + 6] = srcLeft.toFloat()
        textureCoordinates[positionOffset + 7] = srcBottom

        val colorOffset = quadCount * VERTICES_PER_QUAD
        val opaqueColor = OPAQUE_ALPHA or (color and RGB_MASK)
        colors[colorOffset] = opaqueColor
        colors[colorOffset + 1] = opaqueColor
        colors[colorOffset + 2] = opaqueColor
        colors[colorOffset + 3] = opaqueColor
        quadCount++
        return true
    }

    private fun ensureCapacity(required: Int) {
        if (required <= capacity) return
        var next = maxOf(1, capacity)
        while (next < required) next = minOf(maxQuads, next * 2)
        val oldCapacity = capacity
        positions = positions.copyOf(next * POSITION_FLOATS_PER_QUAD)
        textureCoordinates = textureCoordinates.copyOf(next * POSITION_FLOATS_PER_QUAD)
        colors = colors.copyOf(next * VERTICES_PER_QUAD)
        indices = indices.copyOf(next * INDICES_PER_QUAD)
        for (quad in oldCapacity until next) {
            val vertex = quad * VERTICES_PER_QUAD
            val offset = quad * INDICES_PER_QUAD
            indices[offset] = vertex.toShort()
            indices[offset + 1] = (vertex + 1).toShort()
            indices[offset + 2] = (vertex + 2).toShort()
            indices[offset + 3] = vertex.toShort()
            indices[offset + 4] = (vertex + 2).toShort()
            indices[offset + 5] = (vertex + 3).toShort()
        }
    }

    private companion object {
        const val VERTICES_PER_QUAD = 4
        const val POSITION_FLOATS_PER_QUAD = VERTICES_PER_QUAD * 2
        const val INDICES_PER_QUAD = 6
        const val MAX_INDEXED_QUADS = Short.MAX_VALUE.toInt() / VERTICES_PER_QUAD
        const val OPAQUE_ALPHA = -0x1000000
        const val RGB_MASK = 0x00FFFFFF
    }
}

internal fun drawAndroidAtlasVertices(
    canvas: AndroidCanvas,
    shader: Shader,
    batch: AndroidAtlasVertexBatch,
    paint: Paint,
) {
    paint.shader = shader
    canvas.drawVertices(
        AndroidCanvas.VertexMode.TRIANGLES,
        batch.vertexFloatCount,
        batch.positions,
        0,
        batch.textureCoordinates,
        0,
        batch.colors,
        0,
        batch.indices,
        0,
        batch.indexCount,
        paint,
    )
}
