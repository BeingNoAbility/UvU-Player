package io.github.beingnoability.uvuplayer.danmaku.source

import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuMode
import io.github.beingnoability.uvuplayer.danmaku.model.DanmakuSource
import kotlin.test.Test
import kotlin.test.assertEquals

class BiliXmlSourceTest {
    @Test
    fun `解析B站XML弹幕并按时间升序排序且还原实体`() {
        val xml = """
            <i>
              <d p="12.5,5,25,16711680,1700000001,0,abc,2">Top &amp; &lt;Tag&gt;</d>
              <d p="3.2,1,25,16777215,1700000000,0,abc,1">First &quot;Hello&quot;</d>
              <d p="bad,1,25,0">skip</d>
              <d p="5.0,1,25,16777215">   </d>
              <d p="1,2">short</d>
            </i>
        """.trimIndent()
        val parsed = BiliXmlSource.parse(xml)
        assertEquals(2, parsed.size)
        assertEquals(3.2, parsed[0].timeSec)
        assertEquals(DanmakuMode.SCROLL, parsed[0].mode)
        assertEquals("First \"Hello\"", parsed[0].text)
        assertEquals(DanmakuSource.BILI, parsed[0].source)
        assertEquals(12.5, parsed[1].timeSec)
        assertEquals(DanmakuMode.TOP, parsed[1].mode)
        assertEquals("Top & <Tag>", parsed[1].text)
    }
}
