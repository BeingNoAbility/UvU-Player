package io.github.beingnoability.uvuplayer.app

import android.content.Intent
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerLaunchLocatorTest {

    @Test
    fun `本地外部 WebDAV 和 SMB 合法定位可通过校验`() {
        assertTrue(isPlayerLaunchLocatorValid("content://video/1", "local:content://video/1", MediaSourceKind.LOCAL))
        assertTrue(isPlayerLaunchLocatorValid("https://example.invalid/dav/ep01.mkv", "webdav:conn1:/ep01.mkv", MediaSourceKind.WEBDAV))
        assertTrue(isPlayerLaunchLocatorValid("smbfd://Y29ubjE/L3ZpZGVvLm1rdg", "smb:conn1:/video.mkv", MediaSourceKind.SMB))
        assertTrue(isPlayerLaunchLocatorValid("https://example.invalid/video.mp4", null, MediaSourceKind.EXTERNAL))
    }

    @Test
    fun `空 URL 或残缺协议定位必须拒绝`() {
        assertFalse(isPlayerLaunchLocatorValid(null, null, MediaSourceKind.LOCAL))
        assertFalse(isPlayerLaunchLocatorValid(" ", null, MediaSourceKind.EXTERNAL))
        assertFalse(isPlayerLaunchLocatorValid("https://example.invalid/dav/ep01.mkv", null, MediaSourceKind.WEBDAV))
        assertFalse(isPlayerLaunchLocatorValid("https://example.invalid/not-smb", "smb:c1:/v.mkv", MediaSourceKind.SMB))
    }

    @Test
    fun `onNewIntent 携带不同队列令牌时应释放旧令牌`() {
        assertFalse(resolveQueueTokenCleanupOnNewIntent(null, "token-1"))
        assertFalse(resolveQueueTokenCleanupOnNewIntent("token-1", "token-1"))
        assertTrue(resolveQueueTokenCleanupOnNewIntent("token-1", "token-2"))
        assertTrue(resolveQueueTokenCleanupOnNewIntent("token-1", null))
    }

    @Test
    fun `未知 providerId 不能伪装为外部源且 provider_id 优先于 source_kind`() {
        assertFalse(
            isPlayerLaunchLocatorValid(
                rawUrl = "https://example.invalid/item/1",
                mediaKey = "emby:srv1:item1",
                sourceKind = MediaSourceKind.EXTERNAL,
                providerId = "EMBY_UNINSTALLED",
            ),
        )
        assertEquals(
            "EMBY",
            PlayerActivity.parseProviderId(
                rawProviderId = "EMBY",
                rawKind = MediaSourceKind.EXTERNAL.name,
                mediaKey = "emby:1",
                contentUri = null,
            ),
        )
        assertEquals(
            "SMB",
            PlayerActivity.parseProviderId(
                rawProviderId = null,
                rawKind = null,
                mediaKey = "smb:conn1:/video.mkv",
                contentUri = null,
            ),
        )
    }

    @Test
    fun `播放器启动标志必须同时携带 CLEAR_TOP 与 SINGLE_TOP 防跨源叠加任务栈`() {
        assertTrue((PLAYER_LAUNCH_INTENT_FLAGS and Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0)
        assertTrue((PLAYER_LAUNCH_INTENT_FLAGS and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0)
    }
}
