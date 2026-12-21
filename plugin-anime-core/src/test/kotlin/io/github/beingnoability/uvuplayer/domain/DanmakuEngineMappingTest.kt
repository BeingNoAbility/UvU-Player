package io.github.beingnoability.uvuplayer.domain

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEngineType
import io.github.beingnoability.uvuplayer.danmaku.model.toSupportedDanmakuEngineType
import kotlin.test.Test
import kotlin.test.assertEquals

class DanmakuEngineMappingTest {
    @Test
    fun `现存内核保持映射`() {
        assertEquals(DanmakuEngineType.ATLAS, "ATLAS".toSupportedDanmakuEngineType())
        assertEquals(DanmakuEngineType.COMPOSE, "COMPOSE".toSupportedDanmakuEngineType())
    }

    @Test
    fun `未知值回落Atlas`() {
        listOf("UNKNOWN", "", null).forEach { value ->
            assertEquals(DanmakuEngineType.ATLAS, value.toSupportedDanmakuEngineType())
        }
    }
}
