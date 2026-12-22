package io.github.beingnoability.uvuplayer.core.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioFocusStateTest {
    @Test
    fun `瞬时 LOSS 保留请求且 GAIN 自动恢复`() {
        val state = AudioFocusState()
        assertEquals(true to false, state.beginPlaybackRequest())
        state.completePlaybackRequest(true)

        assertTrue(state.transientLoss())

        assertTrue(state.waitingForGain)
        assertEquals(true to false, state.gain())
        assertFalse(state.waitingForGain)
        assertEquals(false to false, state.beginPlaybackRequest())
    }

    @Test
    fun `永久 LOSS 清理请求且手动恢复会重新申请`() {
        val state = AudioFocusState()
        assertEquals(true to false, state.beginPlaybackRequest())
        state.completePlaybackRequest(true)
        assertTrue(state.transientLoss())

        assertEquals(true to false, state.permanentLoss())

        assertFalse(state.waitingForGain)
        assertEquals(false to false, state.gain())
        assertEquals(true to false, state.beginPlaybackRequest())
    }

    @Test
    fun `主动放弃后的迟到 LOSS 不改变状态`() {
        val state = AudioFocusState()
        assertEquals(true to false, state.beginPlaybackRequest())
        state.completePlaybackRequest(true)
        assertEquals(true to false, state.abandon())

        assertFalse(state.transientLoss())
        assertEquals(false to false, state.permanentLoss())
        assertFalse(state.waitingForGain)
        assertEquals(false to false, state.gain())
    }

    @Test
    fun `CAN_DUCK 压低音量并在 GAIN 或 abandon 时准确还原`() {
        val state = AudioFocusState()
        state.beginPlaybackRequest()
        state.completePlaybackRequest(true)

        assertTrue(state.beginDuck())
        assertTrue(state.isDucked)
        assertFalse(state.beginDuck()) // 幂等

        assertEquals(false to true, state.gain())
        assertFalse(state.isDucked)

        assertTrue(state.beginDuck())
        assertEquals(true to true, state.abandon())
        assertFalse(state.isDucked)
    }
}
