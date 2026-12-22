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
 * 统一计算 API 26+ 0-saveLayer 合成参数：
 * - 顶点色 / LightingColorFilter 仅承载 HDR 压暗后的 RGB（Alpha 恒 0xFF）；
 * - opacity 唯一写入 drawPaint.alpha（0..255），确保 API 26–28 与 API 29+ 数学完全一致且零 α²。
 */
internal data class CompositeColorParams(
    val dimmedRgb: Int,
    val opaqueVertexColor: Int,
    val paintAlpha: Int,
)

internal fun computeCompositeColorParams(
    rgb: Int,
    overlayBrightness: Float,
    opacity: Float,
): CompositeColorParams {
    val dimmedRgb = applyHdrBrightnessToRgb(rgb, overlayBrightness)
    val paintAlpha = (opacity.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
    return CompositeColorParams(
        dimmedRgb = dimmedRgb,
        opaqueVertexColor = (-0x1000000) or dimmedRgb,
        paintAlpha = paintAlpha,
    )
}

/**
 * 宽弹幕画布裁剪平移切片计划（纯函数，可用于 JVM 单测校验边界与 1px 内侧防缝重叠）。
 */
internal data class AtlasTileSliceSpec(
    val tileIndex: Int,
    val sliceStartX: Int,
    val drawWidth: Int,
    val leftOverlap: Int,
    val allocWidth: Int,
)

internal fun planAtlasTileSlices(totalWidth: Int, pageSize: Int): List<AtlasTileSliceSpec> {
    val maxTileWidth = (pageSize - AndroidAtlasDanmakuEngine.ATLAS_TILE_MARGIN).coerceAtLeast(32)
    if (totalWidth <= maxTileWidth) {
        return listOf(
            AtlasTileSliceSpec(
                tileIndex = 0,
                sliceStartX = 0,
                drawWidth = totalWidth,
                leftOverlap = 0,
                allocWidth = totalWidth,
            ),
        )
    }
    val sliceCount = ceil(totalWidth.toDouble() / maxTileWidth.toDouble()).toInt()
    val result = ArrayList<AtlasTileSliceSpec>(sliceCount)
    for (k in 0 until sliceCount) {
        val start = k * maxTileWidth
        val end = minOf(totalWidth, start + maxTileWidth)
        val drawW = end - start
        val leftOverlap = if (k > 0) 1 else 0
        val rightOverlap = if (k < sliceCount - 1) 1 else 0
        result.add(
            AtlasTileSliceSpec(
                tileIndex = k,
                sliceStartX = start,
                drawWidth = drawW,
                leftOverlap = leftOverlap,
                allocWidth = drawW + leftOverlap + rightOverlap,
            ),
        )
    }
    return result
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

    private data class CacheKey(
        val text: String,
        val fontBits: Int,
        val strokeBits: Int,
        val bold: Boolean,
        val tileIndex: Int = 0,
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

    private data class AtlasTile(
        val region: AtlasRegion,
        val offsetX: Int,
        val drawWidth: Int,
        val uvLeftOffset: Int,
    )

    private data class TiledAtlasPayload(
        val tiles: List<AtlasTile>,
        val metrics: TextMetrics,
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
        require(pageSize >= MIN_PAGE_SIZE) { "atlas page 太小: $pageSize" }
        require(maxPages in 1..MAX_PAGE_COUNT) { "atlas page 数必须在 1..$MAX_PAGE_COUNT" }
        require(cacheMax > 0) { "atlas cacheMax 必须大于 0" }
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
        when (val payload = item.payload) {
            is AtlasRegion -> payload.activeUsers = (payload.activeUsers - 1).coerceAtLeast(0)
            is TiledAtlasPayload -> payload.tiles.forEach { tile ->
                tile.region.activeUsers = (tile.region.activeUsers - 1).coerceAtLeast(0)
            }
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
        val fontPx = effectiveFontSp(lastScreenW, lastScreenH) * fontScalePx
        val strokePx = effectiveStrokePx(fontPx)
        val key = CacheKey(entry.text, fontPx.toRawBits(), strokePx.toRawBits(), config.bold, tileIndex = 0)
        return !cache.containsKey(key)
    }

    override fun activationCandidateBudgetPerFrame(): Int = MAX_ACTIVATION_CANDIDATES_PER_FRAME

    override fun activate(e: DanmakuEntry, posSec: Double, screenW: Float, baseSpeed: Float): Boolean {
        if (e.text.isEmpty()) return false
        val fontPx = effectiveFontSp(screenW, lastScreenH) * fontScalePx
        val strokePx = effectiveStrokePx(fontPx)
        val fontBits = fontPx.toRawBits()
        val strokeBits = strokePx.toRawBits()
        val bold = config.bold
        val baseKey = CacheKey(e.text, fontBits, strokeBits, bold, tileIndex = 0)
        val cachedSingle = cache[baseKey]
        val maxTileWidth = (pageSize - ATLAS_TILE_MARGIN).coerceAtLeast(32)
        val metrics = if (cachedSingle != null && cachedSingle.width <= maxTileWidth &&
            !cache.containsKey(baseKey.copy(tileIndex = 1))
        ) {
            TextMetrics(cachedSingle.width, cachedSingle.height, ceil(strokePx).toInt() + 1)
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

    private fun releasePayloadUsers(payload: Any) {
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
        metrics: TextMetrics,
    ): TiledAtlasPayload? {
        val specs = planAtlasTileSlices(metrics.width, pageSize)
        if (specs.size > MAX_TILES_PER_DANMAKU) return null
        val acquired = ArrayList<AtlasTile>(specs.size)
        for (spec in specs) {
            val tileKey = CacheKey(text, fontBits, strokeBits, bold, tileIndex = spec.tileIndex)
            val region = cache[tileKey] ?: run {
                rasterMissesThisFrame++
                ensureRegion(
                    key = tileKey,
                    metrics = TextMetrics(spec.allocWidth, metrics.height, metrics.padding),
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
            val dimmedRgb = applyHdrBrightnessToRgb(item.entry.color, brightness)
            when (val payload = item.payload) {
                is DirectTextPayload -> {
                    flushVertexBatch(canvas, currentPage)
                    vertexBatch.reset()
                    currentPage = null
                    val y = laneY(item.entry.mode, item.lane, screenHeight) +
                        (laneHeight - payload.metrics.height) / 2f
                    drawDirectText(canvas, item, payload.metrics, y, dimmedRgb, paintAlpha)
                }
                is AtlasRegion -> {
                    if (payload.page.isClosed) {
                        flushVertexBatch(canvas, currentPage)
                        vertexBatch.reset()
                        currentPage = null
                        val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.height) / 2f
                        drawDirectText(canvas, item, TextMetrics(payload.width, payload.height, closedFallbackPadding), y, dimmedRgb, paintAlpha)
                        continue
                    }
                    if (currentPage !== payload.page || vertexBatch.quadCount >= MAX_BATCH_QUADS) {
                        flushVertexBatch(canvas, currentPage)
                        vertexBatch.reset()
                        currentPage = payload.page
                    }
                    val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.height) / 2f
                    if (!vertexBatch.add(
                            x = item.x,
                            y = y,
                            srcLeft = payload.left,
                            srcTop = payload.top,
                            width = payload.width,
                            height = payload.height,
                            color = dimmedRgb,
                        )
                    ) break
                    lastDrawQuadCount++
                }
                is TiledAtlasPayload -> {
                    val anyClosed = payload.tiles.any { it.region.page.isClosed }
                    if (anyClosed) {
                        flushVertexBatch(canvas, currentPage)
                        vertexBatch.reset()
                        currentPage = null
                        val y = laneY(item.entry.mode, item.lane, screenHeight) +
                            (laneHeight - payload.metrics.height) / 2f
                        drawDirectText(canvas, item, payload.metrics, y, dimmedRgb, paintAlpha)
                        continue
                    }
                    val y = laneY(item.entry.mode, item.lane, screenHeight) +
                        (laneHeight - payload.metrics.height) / 2f
                    for (tile in payload.tiles) {
                        val region = tile.region
                        if (currentPage !== region.page || vertexBatch.quadCount >= MAX_BATCH_QUADS) {
                            flushVertexBatch(canvas, currentPage)
                            vertexBatch.reset()
                            currentPage = region.page
                        }
                        if (!vertexBatch.add(
                                x = item.x + tile.offsetX,
                                y = y,
                                srcLeft = region.left + tile.uvLeftOffset,
                                srcTop = region.top,
                                width = tile.drawWidth,
                                height = region.height,
                                color = dimmedRgb,
                            )
                        ) break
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
            val dimmedRgb = applyHdrBrightnessToRgb(item.entry.color, brightness)
            when (val payload = item.payload) {
                is DirectTextPayload -> {
                    val y = laneY(item.entry.mode, item.lane, screenHeight) +
                        (laneHeight - payload.metrics.height) / 2f
                    drawDirectText(canvas, item, payload.metrics, y, dimmedRgb, paintAlpha)
                }
                is AtlasRegion -> {
                    if (payload.page.isClosed) {
                        val y = laneY(item.entry.mode, item.lane, screenHeight) + (laneHeight - payload.height) / 2f
                        drawDirectText(canvas, item, TextMetrics(payload.width, payload.height, closedFallbackPadding), y, dimmedRgb, paintAlpha)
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
                    val anyClosed = payload.tiles.any { it.region.page.isClosed }
                    if (anyClosed) {
                        val y = laneY(item.entry.mode, item.lane, screenHeight) +
                            (laneHeight - payload.metrics.height) / 2f
                        drawDirectText(canvas, item, payload.metrics, y, dimmedRgb, paintAlpha)
                        continue
                    }
                    bindFallbackColorFilter(dimmedRgb)
                    val y = laneY(item.entry.mode, item.lane, screenHeight) +
                        (laneHeight - payload.metrics.height) / 2f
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
        metrics: TextMetrics,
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
        key: CacheKey,
        metrics: TextMetrics,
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
        key: CacheKey,
        metrics: TextMetrics,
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

    private fun measure(key: CacheKey): TextMetrics {
        val fontPx = Float.fromBits(key.fontBits)
        val strokePx = Float.fromBits(key.strokeBits).coerceAtLeast(0f)
        val padding = ceil(strokePx).toInt() + 1
        measurePaint.textSize = fontPx
        measurePaint.typeface = if (key.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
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

    private class AtlasPage private constructor(
        val index: Int,
        private val size: Int,
        val bitmap: Bitmap,
    ) {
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

        fun add(
            key: CacheKey,
            metrics: TextMetrics,
            sliceStartX: Int,
            leftOverlap: Int,
        ): AtlasRegion? {
            check(!closed) { "atlas page 已关闭" }
            val packedWidth = metrics.width + ATLAS_GUTTER
            val packedHeight = metrics.height + ATLAS_GUTTER
            if (packedWidth + ATLAS_GUTTER > size || packedHeight + ATLAS_GUTTER > size) return null
            if (allocateHole(packedWidth, packedHeight)) {
                val region = AtlasRegion(this, allocatedHoleLeft, allocatedHoleTop, metrics.width, metrics.height)
                drawText(key, metrics, region, sliceStartX, leftOverlap)
                return region
            }
            if (cursorX + packedWidth > size) {
                cursorX = ATLAS_GUTTER
                cursorY += rowHeight
                rowHeight = 0
            }
            if (cursorY + packedHeight > size) return null
            val region = AtlasRegion(this, cursorX, cursorY, metrics.width, metrics.height)
            drawText(key, metrics, region, sliceStartX, leftOverlap)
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

        private fun drawText(
            key: CacheKey,
            metrics: TextMetrics,
            region: AtlasRegion,
            sliceStartX: Int,
            leftOverlap: Int,
        ) {
            val fontPx = Float.fromBits(key.fontBits)
            val strokePx = Float.fromBits(key.strokeBits).coerceAtLeast(0f)
            textPaint.textSize = fontPx
            textPaint.typeface = if (key.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            val ascent = -ceil(textPaint.ascent().toDouble()).toInt()
            val baseline = (region.top + metrics.padding + ascent).toFloat()
            val textX = (region.left + leftOverlap + metrics.padding - sliceStartX).toFloat()
            val needsClip = sliceStartX > 0 || leftOverlap > 0 || key.tileIndex > 0
            if (needsClip) {
                canvas.save()
                canvas.clipRect(
                    region.left,
                    region.top,
                    region.left + region.width,
                    region.top + region.height,
                )
            }
            if (strokePx > 0f) {
                textPaint.style = Paint.Style.STROKE
                textPaint.strokeWidth = strokePx
                textPaint.color = android.graphics.Color.BLACK
                canvas.drawText(key.text, textX, baseline, textPaint)
            }
            textPaint.style = Paint.Style.FILL
            textPaint.color = android.graphics.Color.WHITE
            canvas.drawText(key.text, textX, baseline, textPaint)
            if (needsClip) {
                canvas.restore()
            }
        }

        fun close() {
            if (closed) return
            closed = true
            if (!bitmap.isRecycled) bitmap.recycle()
        }

        companion object {
            fun tryCreate(index: Int, size: Int): AtlasPage? = try {
                val bmp: Bitmap? = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                if (bmp == null) {
                    null
                } else {
                    bmp.eraseColor(0)
                    AtlasPage(index, size, bmp)
                }
            } catch (_: Throwable) {
                null
            }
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
        const val ATLAS_TILE_MARGIN = 8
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
