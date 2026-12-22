package io.github.beingnoability.uvuplayer.ui.posterwall

import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionRequest
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionResult
import io.github.beingnoability.uvuplayer.comment.contract.CommentAttributionSource
import io.github.beingnoability.uvuplayer.comment.contract.CommentAuthor
import io.github.beingnoability.uvuplayer.comment.contract.CommentEpisodeRef
import io.github.beingnoability.uvuplayer.comment.contract.CommentRichText
import io.github.beingnoability.uvuplayer.comment.contract.CommentRichTextNode
import io.github.beingnoability.uvuplayer.comment.contract.CommentSourceBackend
import io.github.beingnoability.uvuplayer.comment.contract.CommentSubjectCandidate
import io.github.beingnoability.uvuplayer.comment.contract.CommentTextStyle
import io.github.beingnoability.uvuplayer.comment.contract.CommentThread
import io.github.beingnoability.uvuplayer.util.formatLogDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BangumiCommentUiStateTest {

    private fun fakeBackend(
        episodes: suspend (String, Boolean) -> List<CommentEpisodeRef>,
        comments: suspend (String, Boolean) -> List<CommentThread>,
    ): CommentSourceBackend = object : CommentSourceBackend {
        override val providerId: String = "test.comments"
        override val displayName: String = "TestComments"

        override suspend fun resolveAttribution(request: CommentAttributionRequest): CommentAttributionResult =
            CommentAttributionResult(
                providerId = providerId,
                subjectId = null,
                episodeId = null,
                episodeSort = null,
                episodeTitle = null,
                subjectTitle = null,
                source = CommentAttributionSource.CATALOG_SEARCH,
                conflict = false,
                candidates = emptyList(),
            )

        override suspend fun searchSubjects(keyword: String, limit: Int): List<CommentSubjectCandidate> = emptyList()
        override suspend fun resolveEpisodes(subjectId: String, refresh: Boolean): List<CommentEpisodeRef> = episodes(subjectId, refresh)
        override suspend fun getEpisodeComments(episodeId: String, refresh: Boolean): List<CommentThread> = comments(episodeId, refresh)
        override suspend fun saveManualEpisodeSelection(cacheKey: String, subjectId: String, subjectTitle: String, episode: CommentEpisodeRef) = Unit
        override suspend fun saveExplicitEmpty(cacheKey: String, folderCacheKey: String?) = Unit
        override suspend fun clearManualOverride(cacheKey: String) = Unit
        override suspend fun clearMemoryCache() = Unit
    }

    @Test
    fun `评论自动加载只在已布局且接近列表末尾时触发`() {
        assertFalse(shouldAutoLoadComments(lastVisibleIndex = -1, totalItemsCount = 2))
        assertFalse(shouldAutoLoadComments(lastVisibleIndex = 15, totalItemsCount = 20))
        assertTrue(shouldAutoLoadComments(lastVisibleIndex = 16, totalItemsCount = 20))
    }

    @Test
    fun `相对时间三天内相对显示超过三天显示实际日期`() {
        val now = System.currentTimeMillis() / 1000
        assertEquals("Unknown time", relativeCommentTime(0))
        assertEquals("Just now", relativeCommentTime(now))
        assertEquals("Just now", relativeCommentTime(now + 3_600))
        assertEquals("5m ago", relativeCommentTime(now - 5 * 60))
        assertEquals("2h ago", relativeCommentTime(now - 2 * 3_600))
        assertEquals("2d ago", relativeCommentTime(now - 2 * 86_400))
        assertEquals("2d ago", relativeCommentTime(now - 3 * 86_400 + 60))
        val old = now - 4 * 86_400
        assertEquals(formatLogDate(old * 1000), relativeCommentTime(old))
    }

    @Test
    fun `快速切集会取消旧请求且只发布新集评论`() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val backend = fakeBackend(
            episodes = { _, _ ->
                listOf(
                    CommentEpisodeRef("ep-1", isSpecial = false, sort = 1.0, episodeNumber = 1.0, title = "第一集", commentCount = 1),
                    CommentEpisodeRef("ep-2", isSpecial = false, sort = 2.0, episodeNumber = 2.0, title = "第二集", commentCount = 1),
                )
            },
            comments = { episodeId, _ ->
                if (episodeId == "ep-1") {
                    firstStarted.complete(Unit)
                    awaitCancellation()
                } else {
                    listOf(thread("2"))
                }
            },
        )
        val state = CommentUiState(backend, this)
        state.configure(
            key = 1,
            subject = "subj-10",
            episodes = listOf(
                LocalCommentEpisode(101, 1, "第一集"),
                LocalCommentEpisode(102, 2, "第二集"),
            ),
            active = true,
        )

        firstStarted.await()
        state.selectEpisode(102)

        withTimeout(2_000) {
            while (state.episodeComments.singleOrNull()?.id != "2") delay(10)
        }
        assertEquals(102, state.selectedLocalEpisodeId)
        assertEquals("2", state.episodeComments.single().id)
    }

    @Test
    fun `单集评论首次只展示二十条并按批展开`() = runBlocking {
        val backend = fakeBackend(
            episodes = { _, _ ->
                listOf(CommentEpisodeRef("ep-1", isSpecial = false, sort = 1.0, episodeNumber = 1.0, title = "第一集", commentCount = 45))
            },
            comments = { _, _ -> (1..45).map { thread(it.toString()) } },
        )
        val state = CommentUiState(backend, this)
        state.configure(
            key = 1,
            subject = "subj-10",
            episodes = listOf(LocalCommentEpisode(101, 1, "第一集")),
            active = true,
        )

        withTimeout(2_000) {
            while (state.episodeComments.size != 45) delay(10)
        }

        assertEquals(EPISODE_COMMENT_BATCH_SIZE, state.visibleEpisodeComments.size)
        assertTrue(state.episodeHasMore)
        state.showMoreEpisodeComments()
        assertEquals(40, state.visibleEpisodeComments.size)
        state.showMoreEpisodeComments()
        assertEquals(45, state.visibleEpisodeComments.size)
        assertFalse(state.episodeHasMore)
    }

    @Test
    fun `纯文本评论无交互子按钮而剧透或长文评论有交互子按钮`() {
        val plain = thread("1").copy(
            content = CommentRichText(listOf(CommentRichTextNode.Text("短评论"))),
        )
        assertFalse(commentThreadHasInteractiveChildren(plain))

        val spoiler = thread("2").copy(
            content = CommentRichText(
                listOf(
                    CommentRichTextNode.Styled(
                        style = CommentTextStyle.SPOILER,
                        children = listOf(CommentRichTextNode.Text("剧透")),
                    ),
                ),
            ),
        )
        assertTrue(commentThreadHasInteractiveChildren(spoiler))

        val longText = thread("3").copy(
            content = CommentRichText(
                listOf(CommentRichTextNode.Text("A".repeat(250))),
            ),
        )
        assertTrue(commentThreadHasInteractiveChildren(longText))
    }

    @Test
    fun `全量排序先于分页生效且切排序重置可见批数`() = runBlocking {
        val threads = (1L..35L).map { id ->
            thread(id.toString()).copy(
                createdAtSeconds = 1_700_000_000L + id * 10L,
                reactionCount = if (id == 32L) 99 else if (id == 28L) 50 else 0,
            )
        }
        val backend = fakeBackend(
            episodes = { _, _ ->
                listOf(
                    CommentEpisodeRef("ep-1", isSpecial = false, sort = 1.0, episodeNumber = 1.0, title = "第一集", commentCount = 35),
                    CommentEpisodeRef("ep-sp", isSpecial = true, sort = 1.0, episodeNumber = 1.0, title = "SP1", commentCount = 3),
                )
            },
            comments = { episodeId, _ ->
                if (episodeId == "ep-1") threads else listOf(thread("902"))
            },
        )
        val state = CommentUiState(backend, this)
        state.configure(
            key = 1,
            subject = "subj-10",
            episodes = listOf(LocalCommentEpisode(1, 1, null)),
            active = true,
            preferredEpisodeId = 1,
        )
        withTimeout(2_000) {
            while (state.episodeComments.size != 35) delay(10)
        }

        // 先展开全部 35 条，再切换最热排序 -> 必须全量排序后重截为 20 条，且第 32 号评论排在第一位
        state.showMoreEpisodeComments()
        assertEquals(35, state.visibleEpisodeComments.size)
        state.updateSortMode(CommentSortMode.HOT)
        assertEquals(EPISODE_COMMENT_BATCH_SIZE, state.visibleEpisodeComments.size)
        assertEquals("32", state.visibleEpisodeComments.first().id)
        assertEquals("28", state.visibleEpisodeComments[1].id)

        // 切最新排序 -> 第 35 号评论排第一
        state.updateSortMode(CommentSortMode.LATEST)
        assertEquals("35", state.visibleEpisodeComments.first().id)

        // 面板内选集纠偏（含 SP）加载对应分集评论，且同配置重新 configure 不丢集
        val spRef = CommentEpisodeRef("ep-sp", isSpecial = true, sort = 1.0, episodeNumber = 1.0, title = "SP1", commentCount = 3)
        state.selectRemoteEpisode(spRef)
        withTimeout(2_000) {
            while (state.episodeComments.singleOrNull()?.id != "902") delay(10)
        }
        state.configure(
            key = 1,
            subject = "subj-10",
            episodes = listOf(LocalCommentEpisode(1, 1, null, remoteEpisodeId = "ep-sp")),
            active = true,
            preferredEpisodeId = 1,
        )
        assertEquals("902", state.episodeComments.single().id)
    }

    private fun thread(id: String) = CommentThread(
        id = id,
        author = CommentAuthor(id, "user", "用户"),
        createdAtSeconds = 1,
        content = CommentRichText(emptyList()),
        replies = emptyList(),
        reactionCount = 0,
    )
}
