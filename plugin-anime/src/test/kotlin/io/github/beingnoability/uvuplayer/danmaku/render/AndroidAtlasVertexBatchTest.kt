package io.github.beingnoability.uvuplayer.danmaku.render

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AndroidAtlasVertexBatchTest {
    @Test
    fun `批次覆盖一千三千五千并在峰值后复用数组`() {
        val batch = AndroidAtlasVertexBatch(initialCapacity = 1)
        intArrayOf(1_000, 3_000, 5_000).forEach { count ->
            batch.reset()
            repeat(count) { index ->
                assertTrue(batch.add(index.toFloat(), 0f, 0, 0, 12, 12, 0xFFFFFF))
            }
            assertEquals(count, batch.quadCount)
            assertTrue(batch.capacity >= count)
        }

        val positions = batch.positions
        val textureCoordinates = batch.textureCoordinates
        val colors = batch.colors
        val indices = batch.indices
        batch.reset()
        repeat(5_000) { index -> batch.add(index.toFloat(), 0f, 0, 0, 12, 12, 0xFFFFFF) }
        assertSame(positions, batch.positions)
        assertSame(textureCoordinates, batch.textureCoordinates)
        assertSame(colors, batch.colors)
        assertSame(indices, batch.indices)
    }

    @Test
    fun `顶点纹理颜色和索引语义正确`() {
        val batch = AndroidAtlasVertexBatch(maxQuads = 2, initialCapacity = 1)

        assertTrue(batch.add(10f, 20f, 30, 40, 50, 60, 0x12AB34))

        assertEquals(listOf(10f, 20f, 60f, 20f, 60f, 80f, 10f, 80f), batch.positions.take(8))
        assertEquals(listOf(30f, 40f, 80f, 40f, 80f, 100f, 30f, 100f), batch.textureCoordinates.take(8))
        assertEquals(List(4) { 0xFF12AB34.toInt() }, batch.colors.take(4))
        assertEquals(listOf<Short>(0, 1, 2, 0, 2, 3), batch.indices.take(6))
        assertEquals(8, batch.vertexFloatCount)
        assertEquals(6, batch.indexCount)

        assertTrue(batch.add(0f, 0f, 0, 0, 1, 1, 0))
        assertFalse(batch.add(0f, 0f, 0, 0, 1, 1, 0))
        assertEquals(2, batch.capacity)
    }

    @Test
    fun `BaseDanmakuEngine triggers onFontScaleChanged hook only when scale changes`() {
        var hookCalls = 0
        val engine = object : BaseDanmakuEngine() {
            override fun activate(
                e: io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEntry,
                posSec: Double,
                screenW: Float,
                baseSpeed: Float,
            ): Boolean = false
            override fun engineName(): String = "fake"
            override fun draw(scope: androidx.compose.ui.graphics.drawscope.DrawScope) = Unit
            override fun onFontScaleChanged() {
                hookCalls++
            }
        }
        engine.setDisplayMetrics(1f, 1f) // same as default 1f -> no-op
        assertEquals(0, hookCalls)
        engine.setDisplayMetrics(1f, 2f) // TV 320dpi density scale -> triggers atlas release hook
        assertEquals(1, hookCalls)
        engine.setDisplayMetrics(1f, 2f) // unchanged -> no-op
        assertEquals(1, hookCalls)
        engine.setDisplayMetrics(1f, 0f) // invalid -> no-op
        assertEquals(1, hookCalls)
        engine.dispose()
    }

    @Test
    fun `HDR 亮度与透明度合成零 saveLayer 且无 alpha 平方衰减`() {
        val full = computeCompositeColorParams(rgb = 0xFFFFFF, overlayBrightness = 1.0f, opacity = 0.5f)
        assertEquals(0xFFFFFF, full.dimmedRgb)
        assertEquals(0xFFFFFFFF.toInt(), full.opaqueVertexColor)
        assertEquals(128, full.paintAlpha)

        val hdrDim = computeCompositeColorParams(rgb = 0xFF8040, overlayBrightness = 0.5f, opacity = 0.6f)
        // RGB 等比压暗 50%，顶点色 Alpha 恒 0xFF，opacity 仅写入 paintAlpha 一次
        assertEquals(0x804020, hdrDim.dimmedRgb)
        assertEquals(0xFF804020.toInt(), hdrDim.opaqueVertexColor)
        assertEquals(153, hdrDim.paintAlpha)
    }

    @Test
    fun `宽弹幕切片保证每片不超上限且内侧带 1px 防缝重叠`() {
        val single = planAtlasTileSlices(totalWidth = 800, pageSize = 1024)
        assertEquals(1, single.size)
        assertEquals(0, single[0].leftOverlap)
        assertEquals(800, single[0].drawWidth)
        assertEquals(800, single[0].allocWidth)

        val tiled = planAtlasTileSlices(totalWidth = 2500, pageSize = 1024)
        assertEquals(3, tiled.size)
        assertEquals(2500, tiled.sumOf { it.drawWidth })
        // 首片右侧 +1px 重叠、中间片两侧各 +1px、末片左侧 +1px
        assertEquals(0, tiled[0].leftOverlap)
        assertEquals(tiled[0].drawWidth + 1, tiled[0].allocWidth)
        assertEquals(1, tiled[1].leftOverlap)
        assertEquals(tiled[1].drawWidth + 2, tiled[1].allocWidth)
        assertEquals(1, tiled[2].leftOverlap)
        assertEquals(tiled[2].drawWidth + 1, tiled[2].allocWidth)
        assertTrue(tiled.all { it.allocWidth <= 1024 - 2 })
    }

    @Test
    fun `设备图集内存预算封顶 32MiB 手机与 16MiB TV`() {
        val phone = createDanmakuEngine(
            type = io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEngineType.ATLAS,
            isTv = false,
            isConstrainedMemory = false,
        ) as AndroidAtlasDanmakuEngine
        val tv = createDanmakuEngine(
            type = io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEngineType.ATLAS,
            isTv = true,
            isConstrainedMemory = true,
        ) as AndroidAtlasDanmakuEngine
        try {
            assertEquals(2048, phone.configuredPageSize)
            assertEquals(2, phone.configuredMaxPages)
            assertEquals(1024, tv.configuredPageSize)
            assertEquals(4, tv.configuredMaxPages)
        } finally {
            phone.dispose()
            tv.dispose()
        }
    }

    @Test
    fun `DanmakuSmoothClock 满足前向推演上限与抖动不回弹和 Seek 保持三不变量`() {
        val clock = DanmakuSmoothClock()
        val ms = 1_000_000L

        // 1) 前向推演上限 <= 250ms
        assertEquals(10_000L, clock.sample(reportedPosMs = 10_000L, frameNanos = 100L * ms, playbackRate = 1.0f, frozen = false))
        var latest = 10_000L
        for (step in 1..40) {
            latest = clock.sample(
                reportedPosMs = 10_000L,
                frameNanos = (100L + step * 16L) * ms,
                playbackRate = 1.0f,
                frozen = false,
            )
        }
        assertTrue(latest <= 10_250L, "extrapolation must not exceed 250ms cap, got=$latest")

        // 2) < 120ms 心跳滞后抖动绝不向后回弹
        val beforeJitter = clock.sample(reportedPosMs = 10_300L, frameNanos = 800L * ms, playbackRate = 1.0f, frozen = false)
        val afterJitter = clock.sample(reportedPosMs = 10_240L, frameNanos = 816L * ms, playbackRate = 1.0f, frozen = false)
        assertTrue(afterJitter >= beforeJitter, "jitter <120ms must not snap backward: $beforeJitter -> $afterJitter")

        // 3) seekGeneration 变更后保持 seekTarget 直至 positionFlow 收敛
        clock.onSeek(targetMs = 60_000L, frameNanos = 1_000L * ms, expectPositionConvergence = true)
        val staleFrame = clock.sample(reportedPosMs = 10_300L, frameNanos = 1_016L * ms, playbackRate = 1.0f, frozen = false)
        assertTrue(staleFrame >= 60_000L, "stale pre-seek position must not drag smoothClock back: $staleFrame")
        val converged = clock.sample(reportedPosMs = 60_050L, frameNanos = 1_048L * ms, playbackRate = 1.0f, frozen = false)
        assertTrue(converged in 60_000L..60_200L, "converged post-seek position unexpected: $converged")
    }

    @Test
    fun `DanmakuSmoothClock 暂停冻结不向后回弹且大跨度偏差仍立即对齐`() {
        val clock = DanmakuSmoothClock()
        val ms = 1_000_000L

        // 播放态以 60Hz 逐帧外推至 ~192ms（单帧 dt 受 MAX_FRAME_STEP 限幅）
        assertEquals(10_000L, clock.sample(reportedPosMs = 10_000L, frameNanos = 100L * ms, playbackRate = 1.0f, frozen = false))
        var extrapolated = 10_000L
        for (step in 1..12) {
            extrapolated = clock.sample(
                reportedPosMs = 10_000L,
                frameNanos = (100L + step * 16L) * ms,
                playbackRate = 1.0f,
                frozen = false,
            )
        }
        assertTrue(extrapolated in 10_150L..10_250L, "expected forward extrapolation, got $extrapolated")

        // 暂停瞬间心跳仍停在 10000ms（差值 ~192ms < HARD_SNAP_THRESHOLD_MS）-> 严禁向后回弹
        val onPause = clock.sample(reportedPosMs = 10_000L, frameNanos = 316L * ms, playbackRate = 1.0f, frozen = true)
        assertTrue(onPause >= extrapolated, "pause must hold forward extrapolated frame without snapback: $extrapolated -> $onPause")

        // 暂停态稳定保持
        val stillPaused = clock.sample(reportedPosMs = 10_000L, frameNanos = 800L * ms, playbackRate = 1.0f, frozen = true)
        assertEquals(onPause, stillPaused)

        // 暂停态发生大跨度跳帧（>= HARD_SNAP_THRESHOLD_MS）-> 必须立即对齐新位置
        val jumped = clock.sample(reportedPosMs = 15_000L, frameNanos = 816L * ms, playbackRate = 1.0f, frozen = true)
        assertEquals(15_000L, jumped)
    }
}
