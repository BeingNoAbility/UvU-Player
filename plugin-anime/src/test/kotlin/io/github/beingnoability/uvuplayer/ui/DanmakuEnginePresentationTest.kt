package io.github.beingnoability.uvuplayer.ui

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuEngineType
import kotlin.test.Test
import kotlin.test.assertEquals

class DanmakuEnginePresentationTest {
    @Test
    fun `界面清单完整覆盖全部受支持内核且默认优先Atlas`() {
        val types = danmakuEnginePresentations.map { it.type }

        assertEquals(DanmakuEngineType.entries.toSet(), types.toSet())
        assertEquals(types.size, types.distinct().size)
        assertEquals(DanmakuEngineType.ATLAS, types.first())
    }
}
