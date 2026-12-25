package io.github.beingnoability.uvuplayer.ext.danmaku.android.render

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import kotlin.math.ceil

internal const val ATLAS_GUTTER = 1
internal const val ATLAS_TILE_MARGIN = 8

internal data class AtlasCacheKey(
    val text: String,
    val fontBits: Int,
    val strokeBits: Int,
    val bold: Boolean,
    val tileIndex: Int = 0,
)

internal data class AtlasTextMetrics(
    val width: Int,
    val height: Int,
    val padding: Int,
)

internal data class AtlasRegion(
    val page: AtlasPage,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    var activeUsers: Int = 0,
)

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
    val maxTileWidth = (pageSize - ATLAS_TILE_MARGIN).coerceAtLeast(32)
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

internal class AtlasPage private constructor(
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
    val residentKeys: MutableSet<AtlasCacheKey> = HashSet()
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
        key: AtlasCacheKey,
        metrics: AtlasTextMetrics,
        sliceStartX: Int,
        leftOverlap: Int,
    ): AtlasRegion? {
        check(!closed) { "atlas page is closed" }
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
        check(!closed) { "atlas page is closed" }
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
        key: AtlasCacheKey,
        metrics: AtlasTextMetrics,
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
        // 始终裁剪至目标图集槽位：保证多片宽弹幕 Tile 0 及粗体/emoji 外溢绝不污染同行相邻缓存槽
        canvas.save()
        canvas.clipRect(
            region.left,
            region.top,
            region.left + region.width,
            region.top + region.height,
        )
        if (strokePx > 0f) {
            textPaint.style = Paint.Style.STROKE
            textPaint.strokeWidth = strokePx
            textPaint.color = android.graphics.Color.BLACK
            canvas.drawText(key.text, textX, baseline, textPaint)
        }
        textPaint.style = Paint.Style.FILL
        textPaint.color = android.graphics.Color.WHITE
        canvas.drawText(key.text, textX, baseline, textPaint)
        canvas.restore()
    }

    fun close() {
        if (closed) return
        closed = true
        if (!bitmap.isRecycled) bitmap.recycle()
    }

    companion object {
        private const val MAX_HOLES_PER_PAGE = 256
        private const val MAX_HOLE_MERGES_PER_INSERT = 8
        private const val HOLE_COMPONENTS = 4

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
        require(maxQuads in 1..MAX_INDEXED_QUADS) { "maxQuads must be in 1..$MAX_INDEXED_QUADS" }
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
