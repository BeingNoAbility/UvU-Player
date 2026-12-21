package io.github.beingnoability.uvuplayer.ui.posterwall

import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentAuthor
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiCommentProviderContract
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeCommentThread
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiEpisodeRef
import io.github.beingnoability.uvuplayer.bangumi.comment.BangumiRichText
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
    @Test
    fun `评论自动加载只在已布局且接近列表末尾时触发`() {
        assertFalse(shouldAutoLoadComments(lastVisibleIndex = -1, totalItemsCount = 2))
        assertFalse(shouldAutoLoadComments(lastVisibleIndex = 15, totalItemsCount = 20))
        assertTrue(shouldAutoLoadComments(lastVisibleIndex = 16, totalItemsCount = 20))
    }

    @Test
    fun `相对时间三天内相对显示超过三天显示实际日期`() {
        val now = System.currentTimeMillis() / 1000
        assertEquals("时间未知", relativeBangumiTime(0))
        assertEquals("刚刚", relativeBangumiTime(now))
        assertEquals("刚刚", relativeBangumiTime(now + 3_600))
        assertEquals("5 分钟前", relativeBangumiTime(now - 5 * 60))
        assertEquals("2 小时前", relativeBangumiTime(now - 2 * 3_600))
        assertEquals("2 天前", relativeBangumiTime(now - 2 * 86_400))
        assertEquals("2 天前", relativeBangumiTime(now - 3 * 86_400 + 60))
        val old = now - 4 * 86_400
        assertEquals(formatLogDate(old * 1000), relativeBangumiTime(old))
    }

    @Test
    fun `快速切集会取消旧请求且只发布新集评论`() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val provider = object : BangumiCommentProviderContract {
            override suspend fun resolveEpisodes(subjectId: Long, refresh: Boolean) = listOf(
                BangumiEpisodeRef(1, 0, 1.0, 1.0, "第一集", 1),
                BangumiEpisodeRef(2, 0, 2.0, 2.0, "第二集", 1),
            )

            override suspend fun getEpisodeComments(episodeId: Long, refresh: Boolean): List<BangumiEpisodeCommentThread> =
                if (episodeId == 1L) {
                    firstStarted.complete(Unit)
                    awaitCancellation()
                } else {
                    listOf(thread(episodeId))
                }

            override suspend fun clear() = Unit
        }
        val state = BangumiCommentUiState(provider, this)
        state.configure(
            key = 1,
            subject = 10,
            episodes = listOf(
                LocalCommentEpisode(101, 1, "第一集"),
                LocalCommentEpisode(102, 2, "第二集"),
            ),
            active = true,
        )

        firstStarted.await()
        state.selectEpisode(102)

        withTimeout(2_000) {
            while (state.episodeComments.singleOrNull()?.id != 2L) delay(10)
        }
        assertEquals(102, state.selectedLocalEpisodeId)
        assertEquals(2, state.episodeComments.single().id)
    }

    @Test
    fun `单集评论首次只展示二十条并按批展开`() = runBlocking {
        val provider = object : BangumiCommentProviderContract {
            override suspend fun resolveEpisodes(subjectId: Long, refresh: Boolean) = listOf(
                BangumiEpisodeRef(1, 0, 1.0, 1.0, "第一集", 45),
            )

            override suspend fun getEpisodeComments(episodeId: Long, refresh: Boolean) =
                (1L..45L).map(::thread)

            override suspend fun clear() = Unit
        }
        val state = BangumiCommentUiState(provider, this)
        state.configure(
            key = 1,
            subject = 10,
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
        val plain = thread(1).copy(
            content = BangumiRichText(listOf(io.github.beingnoability.uvuplayer.bangumi.comment.BangumiRichTextNode.Text("短评论"))),
        )
        assertFalse(commentThreadHasInteractiveChildren(plain))

        val spoiler = thread(2).copy(
            content = BangumiRichText(
                listOf(
                    io.github.beingnoability.uvuplayer.bangumi.comment.BangumiRichTextNode.Styled(
                        style = io.github.beingnoability.uvuplayer.bangumi.comment.BangumiTextStyle.SPOILER,
                        children = listOf(io.github.beingnoability.uvuplayer.bangumi.comment.BangumiRichTextNode.Text("剧透")),
                    ),
                ),
            ),
        )
        assertTrue(commentThreadHasInteractiveChildren(spoiler))

        val longText = thread(3).copy(
            content = BangumiRichText(
                listOf(io.github.beingnoability.uvuplayer.bangumi.comment.BangumiRichTextNode.Text("A".repeat(250))),
            ),
        )
        assertTrue(commentThreadHasInteractiveChildren(longText))
    }

    private fun thread(id: Long) = BangumiEpisodeCommentThread(
        id = id,
        author = BangumiCommentAuthor(id, "user", "用户"),
        createdAtSeconds = 1,
        content = BangumiRichText(emptyList()),
        replies = emptyList(),
        reactionCount = 0,
    )
}
