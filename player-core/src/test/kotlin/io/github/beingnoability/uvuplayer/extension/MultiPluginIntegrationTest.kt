package io.github.beingnoability.uvuplayer.extension

import android.content.Context
import android.view.KeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.beingnoability.uvuplayer.core.io.MediaByteSource
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSession
import io.github.beingnoability.uvuplayer.core.io.PlaybackByteSessionFactory
import io.github.beingnoability.uvuplayer.core.media.MediaSourceKind
import io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider
import io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistryStore
import io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest
import io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget
import io.github.beingnoability.uvuplayer.core.security.redactSensitiveText
import io.github.beingnoability.uvuplayer.ui.player.ControlBarActionSlotItem
import io.github.beingnoability.uvuplayer.ui.player.HostPlayerModalKind
import io.github.beingnoability.uvuplayer.ui.player.PlayerOverlayState
import io.github.beingnoability.uvuplayer.ui.player.executeTopOverlayClose
import io.github.beingnoability.uvuplayer.ui.player.partitionControlBarActions
import io.github.beingnoability.uvuplayer.ui.player.partitionTvExtensionActions
import io.github.beingnoability.uvuplayer.ui.player.resolveSelectedPortraitCompanionExtId
import io.github.beingnoability.uvuplayer.ui.settings.resolveTvExtensionCategoryLabel
import io.ktor.client.request.get
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phase 3 多插件并发集成测试：
 * 覆盖 2 个 `PlayerExtension` + 1 个自定义 `MediaSourceProvider`（ServiceLoader 风格发现）、
 * 按键与弹窗关闭故障隔离、竖屏伴生 Tab 切换、TV 优先级与 OVERFLOW 溢出、动态设置侧栏标题、
 * 插件默认 HTTPS 强制策略与 sk-/AIza/X-API-Key 脱敏。
 */
class MultiPluginIntegrationTest {

    private class CustomCloudMediaSourceProvider : MediaSourceProvider {
        override val providerId: String = "CUSTOM_CLOUD"
        override val displayName: String = "自定义云盘"
        override val defaultSourceKind: MediaSourceKind = MediaSourceKind.EXTERNAL
        override fun matchesLocator(mediaKey: String?, contentUri: String?): Boolean =
            mediaKey?.startsWith("cloud:") == true

        override fun resolveExtensionSourceKind(target: PreparedPlaybackTarget): ExtensionSourceKind =
            ExtensionSourceKind.CUSTOM

        override suspend fun preparePlayback(
            context: Context,
            request: PlaybackPrepareRequest,
        ): PreparedPlaybackTarget {
            val payload = "CUSTOM-MEDIA-BYTES".toByteArray()
            val factory = PlaybackByteSessionFactory {
                object : PlaybackByteSession {
                    override var isClosedOrAborted: Boolean = false
                        private set
                    override fun openMainByteSource(): MediaByteSource = object : MediaByteSource {
                        override val length: Long = payload.size.toLong()
                        override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
                            if (offset >= payload.size) return -1
                            val n = minOf(count, (payload.size - offset).toInt())
                            System.arraycopy(payload, offset.toInt(), buffer, dstOffset, n)
                            return n
                        }
                        override fun close() {}
                    }
                    override fun close() { isClosedOrAborted = true }
                }
            }
            return PreparedPlaybackTarget(
                url = request.url,
                recordUrl = request.url,
                mediaKey = request.mediaKey ?: "cloud:1",
                providerId = providerId,
                sourceKind = MediaSourceKind.EXTERNAL,
                logicalPath = "Cloud/Anime/Ep01.mkv",
                byteSessionFactory = factory,
            )
        }
    }

    private fun fakeContext(): Context = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    @Test
    fun `ServiceLoader discovery registers custom MediaSourceProvider with fault isolation and byteSessionFactory`() = runBlocking {
        val store = MediaSourceRegistryStore(defaultProvidersFactory = { emptyList() })
        val customProvider = CustomCloudMediaSourceProvider()
        val flakyIterator = object : Iterator<MediaSourceProvider> {
            private var step = 0
            override fun hasNext(): Boolean = step < 3
            override fun next(): MediaSourceProvider {
                step++
                return when (step) {
                    1 -> throw RuntimeException("broken third-party provider ctor")
                    2 -> customProvider
                    else -> throw java.util.ServiceConfigurationError("bad service entry")
                }
            }
        }
        val errors = mutableListOf<Throwable>()
        val discovered = store.discoverFromIterator(flakyIterator) { errors += it }
        assertEquals(listOf("CUSTOM_CLOUD"), discovered.map { it.providerId })
        assertEquals(2, errors.size)

        val found = store.findByMediaLocator("cloud:item-42", null)
        assertNotNull(found)
        assertEquals("CUSTOM_CLOUD", found.providerId)

        val target = found.preparePlayback(
            fakeContext(),
            PlaybackPrepareRequest(url = "cloud://item/42", providerId = "CUSTOM_CLOUD", mediaKey = "cloud:item-42"),
        )
        assertEquals(ExtensionSourceKind.CUSTOM, found.resolveExtensionSourceKind(target))
        assertEquals("Cloud/Anime/Ep01.mkv", found.resolveLogicalPath(target))
        val byteSrc = found.openByteSource(fakeContext(), target)
        assertNotNull(byteSrc)
        val buf = ByteArray(18)
        val n = byteSrc.use { it.readAt(0L, buf, 0, buf.size) }
        assertEquals(18, n)
        assertEquals("CUSTOM-MEDIA-BYTES", buf.decodeToString())
    }

    @Test
    fun `two concurrent extensions isolate crashes in modal close, resolve TV priority overflow, portrait tabs and sidebar title`() {
        val crashingCtrl = object : ExtensionSessionController {
            @Composable override fun VideoOverlayContent(modifier: Modifier) {}
            override val hasPortraitCompanion: StateFlow<Boolean> = MutableStateFlow(true)
            override val isPortraitCompanionCollapsed: StateFlow<Boolean> = MutableStateFlow(true)
            @Composable override fun PortraitCompanionContent(modifier: Modifier) {}
            override val hasSideDrawer: StateFlow<Boolean> = MutableStateFlow(false)
            @Composable override fun SideDrawerContent(isTv: Boolean, onClose: () -> Unit, modifier: Modifier) {}
            override val hasActiveModal: StateFlow<Boolean> = MutableStateFlow(true)
            override fun requestCloseModal(): Boolean = error("plugin A boom")
            override fun onKeyEvent(keyCode: Int): Boolean = error("plugin A key boom")
            @Composable override fun OverlayDialogsContent() {}
            override fun release() {}
        }
        var closedB = false
        val healthyCtrl = object : ExtensionSessionController {
            @Composable override fun VideoOverlayContent(modifier: Modifier) {}
            override val hasPortraitCompanion: StateFlow<Boolean> = MutableStateFlow(true)
            override val isPortraitCompanionCollapsed: StateFlow<Boolean> = MutableStateFlow(false)
            @Composable override fun PortraitCompanionContent(modifier: Modifier) {}
            override val hasSideDrawer: StateFlow<Boolean> = MutableStateFlow(false)
            @Composable override fun SideDrawerContent(isTv: Boolean, onClose: () -> Unit, modifier: Modifier) {}
            override val hasActiveModal: StateFlow<Boolean> = MutableStateFlow(true)
            override fun requestCloseModal(): Boolean {
                closedB = true
                return true
            }
            override fun onKeyEvent(keyCode: Int): Boolean = keyCode == KeyEvent.KEYCODE_D
            @Composable override fun OverlayDialogsContent() {}
            override fun release() {}
        }

        val controllers = linkedMapOf("ext.a" to crashingCtrl, "ext.b" to healthyCtrl)
        // Fault isolation: plugin A throwing must NOT crash host or block plugin B from closing its modal
        val handled = executeTopOverlayClose(
            overlayState = PlayerOverlayState(hostModal = HostPlayerModalKind.NONE, hasExtensionModal = true),
            controllers = controllers,
            onCloseSideDrawer = {},
            onCloseInfoPanel = {},
            onCloseSettings = {},
            onCloseEpisodeQueue = {},
            onCloseSiblingSubs = {},
            onClosePlaybackError = {},
        )
        assertTrue(handled)
        assertTrue(closedB)

        // Portrait companion multi-plugin tab switching works even when ext.a is collapsed
        val extIds = listOf("ext.a", "ext.b")
        assertEquals("ext.a", resolveSelectedPortraitCompanionExtId(null, extIds))
        assertEquals("ext.b", resolveSelectedPortraitCompanionExtId("ext.b", extIds))

        // TV & Phone action priority + OVERFLOW placement partitioning
        val mixedActions = listOf(
            ControlBarActionSlotItem(
                "ext.a",
                ExtensionControlAction(
                    actionId = "low_primary",
                    label = "低优主操作",
                    icon = ExtensionActionIcon.Extension,
                    priority = 10,
                    placement = ExtensionActionPlacement.PRIMARY,
                    onClick = {},
                ),
            ),
            ControlBarActionSlotItem(
                "ext.b",
                ExtensionControlAction(
                    actionId = "forced_overflow",
                    label = "强制更多",
                    icon = ExtensionActionIcon.Tune,
                    priority = 100,
                    placement = ExtensionActionPlacement.OVERFLOW,
                    onClick = {},
                ),
            ),
            ControlBarActionSlotItem(
                "ext.b",
                ExtensionControlAction(
                    actionId = "high_primary",
                    label = "高优主操作",
                    icon = ExtensionActionIcon.Danmaku,
                    priority = 50,
                    placement = ExtensionActionPlacement.PRIMARY,
                    onClick = {},
                ),
            ),
            ControlBarActionSlotItem(
                "ext.a",
                ExtensionControlAction(
                    actionId = "mid_primary",
                    label = "中优主操作",
                    icon = ExtensionActionIcon.Comment,
                    priority = 30,
                    placement = ExtensionActionPlacement.PRIMARY,
                    onClick = {},
                ),
            ),
        )
        val tvPart = partitionTvExtensionActions(mixedActions, maxDirectCapsules = 2)
        assertEquals(listOf("high_primary", "mid_primary"), tvPart.visibleActions.map { it.action.actionId })
        assertEquals(listOf("low_primary", "forced_overflow"), tvPart.overflowActions.map { it.action.actionId })

        val phonePart = partitionControlBarActions(mixedActions, maxSlots = 3)
        // Because forced_overflow forces the overflow button to consume 1 slot, only 2 primary slots remain direct
        assertEquals(listOf("high_primary", "mid_primary"), phonePart.visibleActions.map { it.action.actionId })
        assertEquals(listOf("low_primary", "forced_overflow"), phonePart.overflowActions.map { it.action.actionId })

        // TV Settings sidebar dynamic extension tab title: 1 plugin -> shortDisplayName, >=2 -> "扩展插件"
        fun stubExt(id: String, short: String): PlayerExtension = object : PlayerExtension {
            override val id: String = id
            override val displayName: String = "Full $short"
            override val shortDisplayName: String = short
            override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController = healthyCtrl
            @Composable override fun SettingsSectionContent(isTv: Boolean, showMessage: (String) -> Unit) {}
        }
        val dummyContext = android.content.ContextWrapper(null)
        assertEquals("弹幕与评论", resolveTvExtensionCategoryLabel(dummyContext, listOf(stubExt("a", "弹幕与评论"))))
        assertEquals("Extensions", resolveTvExtensionCategoryLabel(dummyContext, listOf(stubExt("a", "弹幕与评论"), stubExt("b", "追番同步"))))
    }

    @Test
    fun `ExtensionHttpTlsRuntime blocks public cleartext HTTP by default and SensitiveTextRedactor scrubs API keys`() = runBlocking {
        // Non-loopback cleartext HTTP must be blocked immediately by the plugin interceptor (before DNS/socket)
        val client = ExtensionHttpTlsRuntime.createStrictClient(followRedirects = false)
        assertFailsWith<IOException> {
            client.get("http://example.invalid/api/v2/test")
        }

        // Tightened redaction covers OpenAI sk-, Google AIza, X-API-Key, and Digest headers
        val raw = "Error X-API-Key: supersecret123, key=sk-projAbCdEfGh1234567890, g=AIzaSyA1234567890abcdefghijkLMNOP, Authorization: Digest username=\"u\""
        val redacted = redactSensitiveText(raw)
        assertFalse(redacted.contains("supersecret123"))
        assertFalse(redacted.contains("sk-projAbCdEfGh1234567890"))
        assertFalse(redacted.contains("AIzaSyA1234567890abcdefghijkLMNOP"))
        assertTrue(redacted.contains("<redacted>"))
        assertTrue(redacted.contains("<redacted-key>"))
    }
}
