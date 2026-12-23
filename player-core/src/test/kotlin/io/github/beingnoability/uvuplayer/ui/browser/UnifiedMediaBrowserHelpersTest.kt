package io.github.beingnoability.uvuplayer.ui.browser

import io.github.beingnoability.uvuplayer.core.media.MediaEntry
import io.github.beingnoability.uvuplayer.core.media.NaturalMediaNameComparator
import io.github.beingnoability.uvuplayer.core.media.isVideoFile
import io.github.beingnoability.uvuplayer.webdav.WebDavSearchResult
import io.github.beingnoability.uvuplayer.ui.source.joinSmbPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UnifiedMediaBrowserHelpersTest {

    @Test
    fun `BrowserNavigator 区分前进与返回导航并支持不透明 SAF URI 栈`() {
        var stack = listOf(BrowserCrumb("content://tree/root", "本地"))
        var lastForward = true
        var exited = false
        val nav = BrowserNavigator(
            getStack = { stack },
            updateStack = { next, forward ->
                stack = next
                lastForward = forward
            },
            onExitRoot = { exited = true },
        )

        nav.push(BrowserCrumb("content://tree/root/doc/sub1", "Anime"))
        assertTrue(lastForward)
        assertEquals(2, stack.size)
        assertEquals("content://tree/root/doc/sub1", nav.currentPath)

        nav.push(BrowserCrumb("content://tree/root/doc/sub2", "Season 1"))
        assertTrue(lastForward)
        assertEquals(3, stack.size)

        // 返回退回父目录必须标记 isForward = false，避免自动进季目录死循环
        nav.popOrExit()
        assertFalse(lastForward)
        assertEquals(2, stack.size)
        assertEquals("Anime", stack.last().name)
        assertFalse(exited)

        // 点击面包屑回退到根同样标记 isForward = false
        nav.navigateToIndex(0)
        assertFalse(lastForward)
        assertEquals(1, stack.size)
        assertFalse(exited)

        // 根目录再按返回触发退出
        nav.popOrExit()
        assertTrue(exited)
    }

    @Test
    fun `webDavPathToCrumbs 正确拆分路径并保留加号解码百分号段`() {
        val rootOnly = webDavPathToCrumbs("NAS", "/")
        assertEquals(listOf(BrowserCrumb("/", "NAS")), rootOnly)

        val nested = webDavPathToCrumbs("NAS", "/%E5%8A%A8%E6%BC%AB/A+B%20Show/")
        assertEquals(
            listOf(
                BrowserCrumb("/", "NAS"),
                BrowserCrumb("/%E5%8A%A8%E6%BC%AB/", "动漫"),
                BrowserCrumb("/%E5%8A%A8%E6%BC%AB/A+B%20Show/", "A+B Show"),
            ),
            nested,
        )

        val mountedBase = "https://nas.example:8443/openlist/dav"
        val dirHit = WebDavSearchResult(
            file = MediaEntry("铃芽之旅", "/openlist/dav/%E5%8A%A8%E7%94%BB/%E9%93%83%E8%8A%BD%E4%B9%8B%E6%97%85/", isDirectory = true),
            fullPath = "/openlist/dav/%E5%8A%A8%E7%94%BB/%E9%93%83%E8%8A%BD%E4%B9%8B%E6%97%85/",
            relativePath = "%E5%8A%A8%E7%94%BB/%E9%93%83%E8%8A%BD%E4%B9%8B%E6%97%85/",
            connectionId = "c1",
        )
        val dirTarget = resolveWebDavSearchNavigatePath(mountedBase, dirHit)
        assertEquals("/%E5%8A%A8%E7%94%BB/%E9%93%83%E8%8A%BD%E4%B9%8B%E6%97%85/", dirTarget)
        assertEquals(
            listOf(
                BrowserCrumb("/", "OpenList"),
                BrowserCrumb("/%E5%8A%A8%E7%94%BB/", "动画"),
                BrowserCrumb("/%E5%8A%A8%E7%94%BB/%E9%93%83%E8%8A%BD%E4%B9%8B%E6%97%85/", "铃芽之旅"),
            ),
            webDavPathToCrumbs("OpenList", dirTarget, mountedBase),
        )

        val fileHit = WebDavSearchResult(
            file = MediaEntry("01.mkv", "https://nas.example:8443/openlist/dav/EVA/1.旧TV+剧场版/01.mkv", isDirectory = false),
            fullPath = "https://nas.example:8443/openlist/dav/EVA/1.旧TV+剧场版/01.mkv",
            relativePath = "EVA/1.旧TV+剧场版/01.mkv",
            connectionId = "c1",
        )
        val fileParent = resolveWebDavSearchNavigatePath(mountedBase, fileHit)
        assertEquals("/EVA/1.旧TV+剧场版/", fileParent)
        assertEquals(
            listOf(
                BrowserCrumb("/", "OpenList"),
                BrowserCrumb("/EVA/", "EVA"),
                BrowserCrumb("/EVA/1.旧TV+剧场版/", "1.旧TV+剧场版"),
            ),
            webDavPathToCrumbs("OpenList", fileParent, mountedBase),
        )

        val rootFileHit = WebDavSearchResult(
            file = MediaEntry("demo.mkv", "/openlist/dav/demo.mkv", isDirectory = false),
            fullPath = "/openlist/dav/demo.mkv",
            relativePath = "demo.mkv",
            connectionId = "c1",
        )
        assertEquals("/", resolveWebDavSearchNavigatePath(mountedBase, rootFileHit))

        // Regression: folder with same name as mount prefix (/dav/dav/movie.mkv) must NOT be double-stripped
        val singleMountBase = "https://nas.example:8443/dav"
        val sameNameFolderHit = WebDavSearchResult(
            file = MediaEntry("movie.mkv", "/dav/dav/movie.mkv", isDirectory = false),
            fullPath = "/dav/dav/movie.mkv",
            relativePath = "dav/movie.mkv",
            connectionId = "c1",
        )
        val singleStrippedParent = resolveWebDavSearchNavigatePath(singleMountBase, sameNameFolderHit)
        assertEquals("/dav/", singleStrippedParent)
        assertEquals(
            listOf(
                BrowserCrumb("/", "NAS"),
                BrowserCrumb("/dav/", "dav"),
            ),
            webDavPathToCrumbs("NAS", singleStrippedParent),
        )
    }

    @Test
    fun `SMB 条目过滤仅视频并目录优先按自然数字顺序排列`() {
        fun sortVideosAndDirs(raw: List<MediaEntry>): List<MediaEntry> =
            NaturalMediaNameComparator.sortEntriesDirectoriesFirst(
                raw.filter { it.isDirectory || isVideoFile(it.name) },
            )

        val nonVideoOnly = listOf(
            MediaEntry("readme.txt", "/readme.txt", isDirectory = false),
            MediaEntry("cover.jpg", "/cover.jpg", isDirectory = false),
            MediaEntry("ep01.ass", "/ep01.ass", isDirectory = false),
        )
        assertTrue(sortVideosAndDirs(nonVideoOnly).isEmpty())

        val mixed = listOf(
            MediaEntry("b.mkv", "/b.mkv", isDirectory = false),
            MediaEntry("SubB", "/SubB", isDirectory = true),
            MediaEntry("notes.txt", "/notes.txt", isDirectory = false),
            MediaEntry("a.mp4", "/a.mp4", isDirectory = false),
            MediaEntry("subA", "/subA", isDirectory = true),
        )
        assertEquals(
            listOf("subA", "SubB", "a.mp4", "b.mkv"),
            sortVideosAndDirs(mixed).map { it.name },
        )
        assertEquals("/Anime/Season 1/", joinSmbPath("/Anime/", "Season 1"))

        val natural = listOf(
            MediaEntry("10.第十季", "/10", isDirectory = true),
            MediaEntry("2.第二季", "/2", isDirectory = true),
            MediaEntry("1.第一季", "/1", isDirectory = true),
            MediaEntry("Episode 10.mkv", "/ep10.mkv", isDirectory = false),
            MediaEntry("Episode 2.mkv", "/ep2.mkv", isDirectory = false),
            MediaEntry("Episode 1.mkv", "/ep1.mkv", isDirectory = false),
        )
        assertEquals(
            listOf("1.第一季", "2.第二季", "10.第十季", "Episode 1.mkv", "Episode 2.mkv", "Episode 10.mkv"),
            sortVideosAndDirs(natural).map { it.name },
        )
    }
}
