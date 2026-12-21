package io.github.beingnoability.uvuplayer.core.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MpvHdrBackendDecisionTest {

    @Test
    fun `explicit SDR gamma clears previous HDR metadata to null`() {
        val prevHdr = HdrInfo(isHDR = true, gamma = "pq", primaries = "bt.2020", maxCll = 1000.0)

        // 瞬态空 gamma 保留现有值
        assertEquals(
            prevHdr,
            resolveUpdatedHdrInfo(gamma = null, primaries = null, maxCll = 0.0, existing = prevHdr),
        )
        assertEquals(
            prevHdr,
            resolveUpdatedHdrInfo(gamma = "  ", primaries = "bt.709", maxCll = 0.0, existing = prevHdr),
        )

        // 明确报告 SDR gamma 时必须归 null
        assertNull(resolveUpdatedHdrInfo(gamma = "bt.1886", primaries = "bt.709", maxCll = 0.0, existing = prevHdr))
        assertNull(resolveUpdatedHdrInfo(gamma = "srgb", primaries = "bt.709", maxCll = 0.0, existing = prevHdr))
        assertNull(resolveUpdatedHdrInfo(gamma = "gamma2.2", primaries = "bt.709", maxCll = 0.0, existing = prevHdr))

        // 再次遇到 HDR 时填充 HdrInfo
        val updated = resolveUpdatedHdrInfo(gamma = "hlg", primaries = "bt.2020", maxCll = 400.0, existing = null)
        assertNotNull(updated)
        assertEquals("hlg", updated.gamma)
        assertEquals(true, updated.isHDR)
    }

    @Test
    fun `HDR to Vulkan switch prevents ping-pong when reinitDone stays true on restore`() {
        // 新文件在 OpenGL 上检测为 HDR + AUTO 支持直出 -> 切 Vulkan
        assertEquals(
            BackendSwitchDecision.SWITCH_TO_VULKAN,
            decideBackendSwitch(
                currentBackend = RenderBackend.OPENGL,
                reinitDone = false,
                reiniting = false,
                hdrMode = HdrMode.AUTO,
                displaySupportsHdr = true,
                gamma = "pq",
                isHdr = true,
                fromVideoReconfig = false,
            ),
        )

        // isReinitRestore = true 时 reinitDone 维持 true，相同文件任意后续事件不得再次切回 OpenGL
        assertEquals(
            BackendSwitchDecision.NONE,
            decideBackendSwitch(
                currentBackend = RenderBackend.VULKAN,
                reinitDone = true,
                reiniting = false,
                hdrMode = HdrMode.AUTO,
                displaySupportsHdr = true,
                gamma = "bt.1886",
                isHdr = false,
                fromVideoReconfig = true,
            ),
        )
    }

    @Test
    fun `Vulkan only switches back to OpenGL on new file when VIDEO_RECONFIG confirms SDR or HDR disabled`() {
        // 新文件 load（reinitDone=false）处于 Vulkan 且 FILE_LOADED 尚未确认参数时先等待
        assertEquals(
            BackendSwitchDecision.NONE,
            decideBackendSwitch(
                currentBackend = RenderBackend.VULKAN,
                reinitDone = false,
                reiniting = false,
                hdrMode = HdrMode.AUTO,
                displaySupportsHdr = true,
                gamma = "bt.1886",
                isHdr = false,
                fromVideoReconfig = false,
            ),
        )

        // VIDEO_RECONFIG 确认明确非 HDR gamma -> 安全回切 OpenGL
        assertEquals(
            BackendSwitchDecision.SWITCH_TO_OPENGL,
            decideBackendSwitch(
                currentBackend = RenderBackend.VULKAN,
                reinitDone = false,
                reiniting = false,
                hdrMode = HdrMode.AUTO,
                displaySupportsHdr = true,
                gamma = "bt.1886",
                isHdr = false,
                fromVideoReconfig = true,
            ),
        )

        // 用户关闭 HDR 或切 TONE_MAP_SDR -> 新片直接回切 OpenGL
        assertEquals(
            BackendSwitchDecision.SWITCH_TO_OPENGL,
            decideBackendSwitch(
                currentBackend = RenderBackend.VULKAN,
                reinitDone = false,
                reiniting = false,
                hdrMode = HdrMode.TONE_MAP_SDR,
                displaySupportsHdr = true,
                gamma = null,
                isHdr = false,
                fromVideoReconfig = false,
            ),
        )
    }
}
