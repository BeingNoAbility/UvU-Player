package io.github.beingnoability.uvuplayer.ext.danmaku.android.render

import android.graphics.Canvas as AndroidCanvas
import android.graphics.LightingColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Looper
import android.text.TextPaint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuItem
import io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuMode
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 纯函数 HDR 亮度 RGB 系数压暗（仅按比例缩放 RGB、绝不写入 Alpha，彻底消除 API 26–28 / 29+ 下的 α² 与全屏 saveLayer）。
 */
internal fun applyHdrBrightnessToRgb(rgb: Int, brightness: Float): Int {
    val b = brightness.coerceIn(0.4f, 1.0f)
    val clean = rgb and 0x00FFFFFF
    if (b >= 0.995f) return clean
    val r = (((clean shr 16) and 0xFF) * b).roundToInt().coerceIn(0, 255)
    val g = (((clean shr 8) and 0xFF) * b).roundToInt().coerceIn(0, 255)
    val bl = ((clean and 0xFF) * b).roundToInt().coerceIn(0, 255)
    return (r shl 16) or (g shl 8) or bl
}

/**
 * Android Atlas 批渲染弹幕内核。
 * - 32 位 / TV / 受限内存设备：1024×4（16 MiB 像素预算）；
 * - 64 位非受限内存手机：2048×2（32 MiB 封顶，杜绝 128 MiB 回归，超宽弹幕采用整串画布裁剪平移切片）。
 */
internal class AndroidAtlasDanmakuEngine(
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
    private val maxPages: Int = DEFAULT_MAX_PAGES,
    private val cacheMax: Int = DEFAULT_CACHE_MAX,
    isTv: Boolean = false,
) : BaseDanmakuEngine(isTv = isTv) {

    private data class AtlasTile(
        val region: AtlasRegion,
        val offsetX: Int,
        val drawWidth: Int,
        val uvLeftOffset: Int,
    )

    private data class TiledAtlasPayload(
        val tiles: List<AtlasTile>,
        val metrics: AtlasTextMetrics,
    )

    private data class DirectTextPayload(val metrics: AtlasTextMetrics)

    private val cache = LinkedHashMap<AtlasCacheKey, AtlasRegion>(256, 0.75f, true)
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
    internal val configuredPageSize: Int get() = pageSize
    internal val configuredMaxPages: Int get() = maxPages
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
        require(pageSize >= MIN_PAGE_SIZE) { "atlas page size too small: $pageSize" }
        require(maxPages in 1..MAX_PAGE_COUNT) { "atlas maxPages must be in 1..$MAX_PAGE_COUNT" }
        require(cacheMax > 0) { "atlas cacheMax must be > 0" }
        registerActiveEngine(this)
    }

    override fun engineName(): String = "android-atlas"

    override fun onEntriesReplaced() = releaseAtlas()

    // 密度、字号、描边或粗体变化时释放旧字形页，避免图集池残留废字形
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
        releasePayloadUsers(item.payload)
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

    override fun shouldDeferActivation(entry: DanmakuItem): Boolean {
        if (rasterMissesThisFrame < MAX_RASTER_MISSES_PER_FRAME) return false
        val fontPx = effectiveFontSp(lastScreenW, lastScreenH) * fontScalePx
        val strokePx = effectiveStrokePx(fontPx)
        val key = AtlasCacheKey(entry.text, fontPx.toRawBits(), strokePx.toRawBits(), config.bold, tileIndex = 0)
        return !cache.containsKey(key)
    }

    override fun activationCandidateBudgetPerFrame(): Int = MAX_ACTIVATION_CANDIDATES_PER_FRAME

    override fun activate(e: DanmakuItem, posSec: Double, screenW: Float, baseSpeed: Float): Boolean {
        if (e.text.isEmpty()) return false
        val fontPx = effectiveFontSp(screenW, lastScreenH) * fontScalePx
        val strokePx = effectiveStrokePx(fontPx)
        val fontBits = fontPx.toRawBits()
        val strokeBits = strokePx.toRawBits()
        val bold = config.bold
        val baseKey = AtlasCacheKey(e.text, fontBits, strokeBits, bold, tileIndex = 0)
        val cachedSingle = cache[baseKey]
        val maxTileWidth = (pageSize - ATLAS_TILE_MARGIN).coerceAtLeast(32)
        val metrics = if (cachedSingle != null && cachedSingle.width <= maxTileWidth &&
            !cache.containsKey(baseKey.copy(tileIndex = 1))
        ) {
            AtlasTextMetrics(cachedSingle.width, cachedSingle.height, ceil(strokePx).toInt() + 1)
        } else {
            measure(baseKey)
        }
        if (metrics.width <= 0 || metrics.height <= 0) return false
        val width = metrics.width.toFloat()
        val lane = when (e.mode) {
            DanmakuMode.SCROLL -> scrollAllocator.findAvailableLane(e.timeSec, baseSpeed)
            DanmakuMode.TOP -> topAllocator.findAvailableLane(e.timeSec)
            DanmakuMode.BOTTOM -> bottomAllocator.findAvailableLane(e.timeSec)
            else -> -1
        }
        if (lane < 0) return false

        val payload: Any = if (metrics.height + ATLAS_GUTTER * 2 > pageSize) {
            DirectTextPayload(metrics).also { atlasInsertionFailureCount++ }
        } else if (metrics.width <= maxTileWidth) {
            val region = cachedSingle ?: run {
                rasterMissesThisFrame++
                ensureRegion(baseKey, metrics, sliceStartX = 0, leftOverlap = 0)
            }
            region?.also { it.activeUsers++ } ?: DirectTextPayload(metrics).also {
                atlasInsertionFailureCount++
            }
        } else {
            acquireTiledPayload(e.text, fontBits, strokeBits, bold, metrics)
                ?: DirectTextPayload(metrics).also { atlasInsertionFailureCount++ }
        }

        when (e.mode) {
            DanmakuMode.SCROLL -> scrollAllocator.occupy(lane, e.timeSec, width + scrollGapPx(fontPx))
            DanmakuMode.TOP -> topAllocator.occupy(lane, e.timeSec, FIXED_DURATION)
            DanmakuMode.BOTTOM -> bottomAllocator.occupy(lane, e.timeSec, FIXED_DURATION)
            else -> {
                releasePayloadUsers(payload)
                return false
            }
        }

        val x = if (e.mode == DanmakuMode.TOP || e.mode == DanmakuMode.BOTTOM) {
            (screenW - width) / 2f
        } else {
            (screenW - (posSec - e.timeSec) * baseSpeed).toFloat()
        }
        active.add(ActiveDanmaku(e, lane, width, x, payload))
        return true
    }

    private fun releasePayloadUsers(payload: Any?) {
        when (payload) {
            is AtlasRegion -> payload.activeUsers = (payload.activeUsers - 1).coerceAtLeast(0)
            is TiledAtlasPayload -> payload.tiles.forEach {
                it.region.activeUsers = (it.region.activeUsers - 1).coerceAtLeast(0)
            }
        }
    }

    /**
     * 超长弹幕整串画布裁剪平移切片分配：
     * - 绝不切碎 UTF-16 代理对或字形连字；
     * - 每片分配成功即立刻递增 `activeUsers++` 防止后续分片误驱逐同条前置分片；
     * - 任一分片分配失败时全量回滚 `0..k-1` 的 `activeUsers--`，杜绝永久槽位泄漏。
     */
    private fun acquireTiledPayload(
        text: String,
        fontBits: Int,
        strokeBits: Int,
        bold: Boolean,
        metrics: AtlasTextMetrics,
    ): TiledAtlasPayload? {
        val specs = planAtlasTileSlices(metrics.width, pageSize)
        if (specs.size > MAX_TILES_PER_DANMAKU) return null
        val acquired = ArrayList<AtlasTile>(specs.size)
        for (spec in specs) {
            val tileKey = AtlasCacheKey(text, fontBits, strokeBits, bold, tileIndex = spec.tileIndex)
            val region = cache[tileKey] ?: run {
                rasterMissesThisFrame++
                ensureRegion(
                    key = tileKey,
                    metrics = AtlasTextMetrics(spec.allocWidth, metrics.height, metrics.padding),
                    sliceStartX = spec.sliceStartX,
                    leftOverlap = spec.leftOverlap,
                )
            }
            if (region == null) {
                for (prev in acquired) {
                    prev.region.activeUsers = (prev.region.activeUsers - 1).coerceAtLeast(0)
                }
                return null
            }
            region.activeUsers++
            acquired.add(
                AtlasTile(
                    region = region,
                    offsetX = spec.sliceStartX,
                    drawWidth = spec.drawWidth,
                    uvLeftOffset = spec.leftOverlap,
                ),
            )
        }
        return TiledAtlasPayload(acquired, metrics)
    }

    override fun draw(scope: DrawScope) {
        lastDrawBatchCount = 0
        lastDrawQuadCount = 0
        if (active.isEmpty()) return
        val paintAlpha = (config.opacity.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        if (paintAlpha == 0) return
        drawPaint.alpha = paintAlpha
        val screenHeight = scope.size.height
        val brightness = overlayBrightness
        scope.drawIntoCanvas { composeCanvas ->
            val nativeCanvas = composeCanvas.nativeCanvas
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && nativeCanvas.isHardwareAccelerated) {
                drawVertexBatches(nativeCanvas, screenHeight, brightness, paintAlpha)
            } else {
                drawBitmapFallback(nativeCanvas, screenHeight, brightness, paintAlpha)
            }
        }
    }

    private fun drawVertexBatches(
        canvas: AndroidCanvas,
        screenHeight: Float,
        brightness: Float,
        paintAlpha: Int,
    ) {
        drawPaint.colorFilter = null
        drawPaint.alpha = paintAlpha
        vertexBatch.reset()
        var currentPage: AtlasPage? = null
        val fontPx = effectiveFontSp(lastScreenW, screenHeight) * fontScalePx
        val closedFallbackPadding = ceil(effectiveStrokePx(fontPx)).toInt() + 1

        for (index in active.indices) {
            val item = active[index]
            val dimmedRgb = applyHdrBrightnessToRgb(item.entry.colorRgb, brightness)
            when (val payload = item.payload) {
                is DirectTextPayload -> {
                    flushVertexBatch(canvas, currentPage)
                    vertexBatch.reset()
                    currentPage = null
                    val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.metrics.height) / 2f
                    drawDirectText(canvas, item, payload.metrics, y, dimmedRgb, paintAlpha)
                }
                is AtlasRegion -> {
                    if (payload.page.isClosed) {
                        flushVertexBatch(canvas, currentPage)
                        vertexBatch.reset()
                        currentPage = null
                        val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.height) / 2f
                        drawDirectText(canvas, item, AtlasTextMetrics(payload.width, payload.height, closedFallbackPadding), y, dimmedRgb, paintAlpha)
                        continue
                    }
                    if (currentPage !== payload.page || vertexBatch.quadCount >= MAX_BATCH_QUADS) {
                        flushVertexBatch(canvas, currentPage)
                        vertexBatch.reset()
                        currentPage = payload.page
                    }
                    val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.height) / 2f
                    if (!vertexBatch.add(item.x, y, payload.left, payload.top, payload.width, payload.height, dimmedRgb)) break
                    lastDrawQuadCount++
                }
                is TiledAtlasPayload -> {
                    if (payload.tiles.any { it.region.page.isClosed }) {
                        flushVertexBatch(canvas, currentPage)
                        vertexBatch.reset()
                        currentPage = null
                        val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.metrics.height) / 2f
                        drawDirectText(canvas, item, payload.metrics, y, dimmedRgb, paintAlpha)
                        continue
                    }
                    val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.metrics.height) / 2f
                    for (tile in payload.tiles) {
                        val region = tile.region
                        if (currentPage !== region.page || vertexBatch.quadCount >= MAX_BATCH_QUADS) {
                            flushVertexBatch(canvas, currentPage)
                            vertexBatch.reset()
                            currentPage = region.page
                        }
                        if (!vertexBatch.add(item.x + tile.offsetX, y, region.left + tile.uvLeftOffset, region.top, tile.drawWidth, region.height, dimmedRgb)) break
                        lastDrawQuadCount++
                    }
                }
            }
        }
        flushVertexBatch(canvas, currentPage)
    }

    private fun flushVertexBatch(canvas: AndroidCanvas, page: AtlasPage?) {
        if (page == null || vertexBatch.quadCount == 0) return
        page.drawVertices(canvas, vertexBatch, drawPaint)
        lastDrawBatchCount++
    }

    private fun drawBitmapFallback(
        canvas: AndroidCanvas,
        screenHeight: Float,
        brightness: Float,
        paintAlpha: Int,
    ) {
        drawPaint.shader = null
        drawPaint.alpha = paintAlpha
        val fontPx = effectiveFontSp(lastScreenW, screenHeight) * fontScalePx
        val closedFallbackPadding = ceil(effectiveStrokePx(fontPx)).toInt() + 1

        for (index in active.indices) {
            val item = active[index]
            val dimmedRgb = applyHdrBrightnessToRgb(item.entry.colorRgb, brightness)
            when (val payload = item.payload) {
                is DirectTextPayload -> {
                    val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.metrics.height) / 2f
                    drawDirectText(canvas, item, payload.metrics, y, dimmedRgb, paintAlpha)
                }
                is AtlasRegion -> {
                    if (payload.page.isClosed) {
                        val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.height) / 2f
                        drawDirectText(canvas, item, AtlasTextMetrics(payload.width, payload.height, closedFallbackPadding), y, dimmedRgb, paintAlpha)
                        continue
                    }
                    bindFallbackColorFilter(dimmedRgb)
                    val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.height) / 2f
                    srcRect.set(payload.left, payload.top, payload.left + payload.width, payload.top + payload.height)
                    dstRect.set(item.x, y, item.x + payload.width, y + payload.height)
                    canvas.drawBitmap(payload.page.bitmap, srcRect, dstRect, drawPaint)
                    lastDrawBatchCount++
                    lastDrawQuadCount++
                }
                is TiledAtlasPayload -> {
                    if (payload.tiles.any { it.region.page.isClosed }) {
                        val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.metrics.height) / 2f
                        drawDirectText(canvas, item, payload.metrics, y, dimmedRgb, paintAlpha)
                        continue
                    }
                    bindFallbackColorFilter(dimmedRgb)
                    val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.metrics.height) / 2f
                    for (tile in payload.tiles) {
                        val region = tile.region
                        val srcL = region.left + tile.uvLeftOffset
                        srcRect.set(srcL, region.top, srcL + tile.drawWidth, region.top + region.height)
                        val dstL = item.x + tile.offsetX
                        dstRect.set(dstL, y, dstL + tile.drawWidth, y + region.height)
                        canvas.drawBitmap(region.page.bitmap, srcRect, dstRect, drawPaint)
                        lastDrawBatchCount++
                        lastDrawQuadCount++
                    }
                }
            }
        }
    }

    private fun bindFallbackColorFilter(dimmedRgb: Int) {
        val colorFilter = fallbackColorFilters.getOrPut(dimmedRgb) {
            LightingColorFilter(dimmedRgb, 0)
        }
        if (drawPaint.colorFilter !== colorFilter) drawPaint.colorFilter = colorFilter
    }

    private fun drawDirectText(
        canvas: AndroidCanvas,
        item: ActiveDanmaku,
        metrics: AtlasTextMetrics,
        y: Float,
        dimmedRgb: Int,
        paintAlpha: Int,
    ) {
        val fontPx = effectiveFontSp(lastScreenW, lastScreenH) * fontScalePx
        val strokePx = effectiveStrokePx(fontPx)
        directTextPaint.textSize = fontPx
        directTextPaint.typeface = if (config.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        val ascent = -ceil(directTextPaint.ascent().toDouble()).toInt()
        val baseline = y + metrics.padding + ascent
        val textX = item.x + metrics.padding
        if (strokePx > 0f) {
            directTextPaint.style = Paint.Style.STROKE
            directTextPaint.strokeWidth = strokePx
            directTextPaint.color = (paintAlpha shl 24)
            canvas.drawText(item.entry.text, textX, baseline, directTextPaint)
        }
        directTextPaint.style = Paint.Style.FILL
        directTextPaint.color = (paintAlpha shl 24) or (dimmedRgb and 0x00FFFFFF)
        canvas.drawText(item.entry.text, textX, baseline, directTextPaint)
        directTextFallbackCount++
        lastDrawBatchCount++
        lastDrawQuadCount++
    }

    private fun ensureRegion(
        key: AtlasCacheKey,
        metrics: AtlasTextMetrics,
        sliceStartX: Int,
        leftOverlap: Int,
    ): AtlasRegion? {
        if (metrics.width + ATLAS_GUTTER * 2 > pageSize || metrics.height + ATLAS_GUTTER * 2 > pageSize) {
            return null
        }

        if (cache.size < cacheMax) insertDirect(key, metrics, sliceStartX, leftOverlap)?.let { return it }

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
            if (cache.size < cacheMax) insertDirect(key, metrics, sliceStartX, leftOverlap)?.let { return it }
        }
        return null
    }

    private fun insertDirect(
        key: AtlasCacheKey,
        metrics: AtlasTextMetrics,
        sliceStartX: Int,
        leftOverlap: Int,
    ): AtlasRegion? {
        pages.forEach { page ->
            page.add(key, metrics, sliceStartX, leftOverlap)?.let { region ->
                cache[key] = region
                page.residentKeys.add(key)
                rasterCount++
                return region
            }
        }
        if (pages.size >= maxPages) return null
        val page = AtlasPage.tryCreate(pages.size, pageSize) ?: return null
        pages.add(page)
        val region = page.add(key, metrics, sliceStartX, leftOverlap) ?: return null
        cache[key] = region
        page.residentKeys.add(key)
        rasterCount++
        return region
    }

    private fun measure(key: AtlasCacheKey): AtlasTextMetrics {
        val fontPx = Float.fromBits(key.fontBits)
        val strokePx = Float.fromBits(key.strokeBits).coerceAtLeast(0f)
        val padding = ceil(strokePx).toInt() + 1
        measurePaint.textSize = fontPx
        measurePaint.typeface = if (key.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        val ascent = -ceil(measurePaint.ascent().toDouble()).toInt()
        val descent = ceil(measurePaint.descent().toDouble()).toInt()
        val width = (ceil(measurePaint.measureText(key.text).toDouble()).toInt() + padding * 2).coerceAtLeast(1)
        val height = (ascent + descent + padding * 2).coerceAtLeast(1)
        return AtlasTextMetrics(width, height, padding)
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
        private const val MAX_BATCH_QUADS = BaseDanmakuEngine.MAX_ON_SCREEN_HARD_LIMIT
        const val ATLAS_TILE_MARGIN = io.github.beingnoability.uvuplayer.ext.danmaku.android.render.ATLAS_TILE_MARGIN
        private const val MAX_TILES_PER_DANMAKU = 16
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
