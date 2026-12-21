package io.github.beingnoability.uvuplayer.ui.player

import android.view.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import io.github.beingnoability.uvuplayer.domain.StartupHome
import io.github.beingnoability.uvuplayer.ui.HomeTab
import io.github.beingnoability.uvuplayer.ui.resolveStartupHomeTab
import io.github.beingnoability.uvuplayer.ui.theme.TextFieldDpadAction
import io.github.beingnoability.uvuplayer.ui.theme.resolveSliderDpadStep
import io.github.beingnoability.uvuplayer.ui.theme.resolveTextFieldDpadAction
import kotlin.test.Test
import kotlin.test.assertEquals

class TvPlayerRemoteAndPresentationTest {

    @Test
    fun `TV 设备始终保持全屏不切竖屏详情分栏`() {
        assertEquals(
            PlayerPresentation.FULLSCREEN,
            resolvePlayerPresentation(
                hasPortraitCompanion = true,
                fullscreenRequested = false,
                isPortraitOrientation = true,
                isTv = true,
            ),
        )
        assertEquals(
            PlayerPresentation.PORTRAIT_COMPANION,
            resolvePlayerPresentation(
                hasPortraitCompanion = true,
                fullscreenRequested = false,
                isPortraitOrientation = true,
                isTv = false,
            ),
        )
    }

    @Test
    fun `HUD 隐藏时方向左右键加速快进快退 显示时让位焦点导航`() {
        val singleLeft = resolveTvRemoteKeyDown(
            keyCode = KeyEvent.KEYCODE_DPAD_LEFT,
            repeatCount = 0,
            hudVisible = false,
            hasModalOrDrawer = false,
        )
        assertEquals(TvRemoteKeyCommand.SEEK_DELTA, singleLeft.command)
        assertEquals(-10_000L, singleLeft.seekDeltaMs)

        val heldRight = resolveTvRemoteKeyDown(
            keyCode = KeyEvent.KEYCODE_DPAD_RIGHT,
            repeatCount = 6,
            hudVisible = false,
            hasModalOrDrawer = false,
        )
        assertEquals(TvRemoteKeyCommand.SEEK_DELTA, heldRight.command)
        assertEquals(30_000L, heldRight.seekDeltaMs)

        val navRight = resolveTvRemoteKeyDown(
            keyCode = KeyEvent.KEYCODE_DPAD_RIGHT,
            repeatCount = 0,
            hudVisible = true,
            hasModalOrDrawer = false,
        )
        assertEquals(TvRemoteKeyCommand.NONE, navRight.command)

        // 专用媒体快退/快进键在无弹窗时恒可用（即使 HUD 已展开）
        val mediaRewindWithHud = resolveTvRemoteKeyDown(
            keyCode = KeyEvent.KEYCODE_MEDIA_REWIND,
            repeatCount = 0,
            hudVisible = true,
            hasModalOrDrawer = false,
        )
        assertEquals(TvRemoteKeyCommand.SEEK_DELTA, mediaRewindWithHud.command)
        assertEquals(-10_000L, mediaRewindWithHud.seekDeltaMs)

        val mediaForwardWithHud = resolveTvRemoteKeyDown(
            keyCode = KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            repeatCount = 2,
            hudVisible = true,
            hasModalOrDrawer = false,
        )
        assertEquals(TvRemoteKeyCommand.SEEK_DELTA, mediaForwardWithHud.command)
        assertEquals(15_000L, mediaForwardWithHud.seekDeltaMs)

        val mediaRewindBlockedByModal = resolveTvRemoteKeyDown(
            keyCode = KeyEvent.KEYCODE_MEDIA_REWIND,
            repeatCount = 0,
            hudVisible = false,
            hasModalOrDrawer = true,
        )
        assertEquals(TvRemoteKeyCommand.NONE, mediaRewindBlockedByModal.command)
    }

    @Test
    fun `TV 可聚焦进度条按键防抖步进 提交 取消与上下焦点移出契约`() {
        assertEquals(
            TvScrubberKeyAction.Step(10_000L),
            resolveTvScrubberKeyAction(Key.DirectionRight, KeyEventType.KeyDown, isScrubbing = false),
        )
        assertEquals(
            TvScrubberKeyAction.Step(-10_000L),
            resolveTvScrubberKeyAction(Key.DirectionLeft, KeyEventType.KeyDown, isScrubbing = true),
        )
        assertEquals(
            TvScrubberKeyAction.Commit,
            resolveTvScrubberKeyAction(Key.DirectionRight, KeyEventType.KeyUp, isScrubbing = true, commitOnKeyUp = true),
        )
        // 单次轻点抬起保持在 300ms 防抖窗口内以便连点累加，不立即提交
        assertEquals(
            TvScrubberKeyAction.None,
            resolveTvScrubberKeyAction(Key.DirectionRight, KeyEventType.KeyUp, isScrubbing = true, commitOnKeyUp = false),
        )
        assertEquals(
            TvScrubberKeyAction.None,
            resolveTvScrubberKeyAction(Key.DirectionLeft, KeyEventType.KeyUp, isScrubbing = true, commitOnKeyUp = false),
        )
        assertEquals(
            TvScrubberKeyAction.Commit,
            resolveTvScrubberKeyAction(Key.DirectionCenter, KeyEventType.KeyDown, isScrubbing = true),
        )
        assertEquals(
            TvScrubberKeyAction.Cancel,
            resolveTvScrubberKeyAction(Key.Back, KeyEventType.KeyDown, isScrubbing = true),
        )
        assertEquals(
            TvScrubberKeyAction.None,
            resolveTvScrubberKeyAction(Key.DirectionDown, KeyEventType.KeyDown, isScrubbing = true),
        )
        assertEquals(
            TvScrubberKeyAction.None,
            resolveTvScrubberKeyAction(Key.DirectionUp, KeyEventType.KeyDown, isScrubbing = false),
        )
    }

    @Test
    fun `菜单键与返回键逐层关闭弹窗抽屉再收起 HUD`() {
        val closeModal = resolveTvRemoteKeyDown(
            keyCode = KeyEvent.KEYCODE_BACK,
            repeatCount = 0,
            hudVisible = true,
            hasModalOrDrawer = true,
        )
        assertEquals(TvRemoteKeyCommand.CLOSE_TOP_OVERLAY, closeModal.command)

        val hideHud = resolveTvRemoteKeyDown(
            keyCode = KeyEvent.KEYCODE_BACK,
            repeatCount = 0,
            hudVisible = true,
            hasModalOrDrawer = false,
        )
        assertEquals(TvRemoteKeyCommand.CLOSE_TOP_OVERLAY, hideHud.command)

        val toggleMenu = resolveTvRemoteKeyDown(
            keyCode = KeyEvent.KEYCODE_MENU,
            repeatCount = 0,
            hudVisible = false,
            hasModalOrDrawer = false,
        )
        assertEquals(TvRemoteKeyCommand.TOGGLE_HUD, toggleMenu.command)
    }

    @Test
    fun `未知遥控按键交由扩展插件决定是否消费`() {
        val extAction = resolveTvRemoteKeyDown(
            keyCode = KeyEvent.KEYCODE_CAPTIONS,
            repeatCount = 0,
            hudVisible = false,
            hasModalOrDrawer = false,
        )
        assertEquals(TvRemoteKeyCommand.FORWARD_TO_EXTENSION, extAction.command)
    }

    @Test
    fun `纯净导航封闭 3-Tab 与启动默认页映射正确`() {
        assertEquals(
            listOf(HomeTab.MEDIA_SOURCE, HomeTab.RECENT, HomeTab.SETTINGS),
            HomeTab.entries,
        )
        assertEquals(HomeTab.MEDIA_SOURCE, resolveStartupHomeTab(StartupHome.MEDIA_SOURCE))
        assertEquals(HomeTab.RECENT, resolveStartupHomeTab(StartupHome.RECENT))
        assertEquals(HomeTab.MEDIA_SOURCE, resolveStartupHomeTab(StartupHome.fromStored("UNKNOWN")))
    }

    @Test
    fun `纯播放器字幕匹配器能从常见命名提取集号`() {
        assertEquals(5, extractSimpleEpisodeToken("Show.S01E05.1080p.ass"))
        assertEquals(12, extractSimpleEpisodeToken("[SubGroup] Anime - 12 [1080p].srt"))
        assertEquals(3, extractSimpleEpisodeToken("第3集.chs.ass"))
    }

    @Test
    fun `单行输入框 D-Pad 上下键优先移出焦点 避免 TV 对话框焦点死锁`() {
        assertEquals(
            TextFieldDpadAction.MOVE_DOWN_OR_NEXT,
            resolveTextFieldDpadAction(Key.DirectionDown, KeyEventType.KeyDown, singleLine = true),
        )
        assertEquals(
            TextFieldDpadAction.MOVE_UP_OR_PREVIOUS,
            resolveTextFieldDpadAction(Key.DirectionUp, KeyEventType.KeyDown, singleLine = true),
        )
        assertEquals(
            TextFieldDpadAction.NONE,
            resolveTextFieldDpadAction(Key.DirectionDown, KeyEventType.KeyUp, singleLine = true),
        )
        assertEquals(
            TextFieldDpadAction.NONE,
            resolveTextFieldDpadAction(Key.DirectionDown, KeyEventType.KeyDown, singleLine = false),
        )
        assertEquals(
            TextFieldDpadAction.NONE,
            resolveTextFieldDpadAction(Key.DirectionDown, KeyEventType.KeyDown, singleLine = true, hasModifiers = true),
        )
        assertEquals(
            TextFieldDpadAction.NONE,
            resolveTextFieldDpadAction(Key.DirectionLeft, KeyEventType.KeyDown, singleLine = true),
        )
        assertEquals(
            TextFieldDpadAction.ACTIVATE_IME,
            resolveTextFieldDpadAction(Key.DirectionCenter, KeyEventType.KeyDown, singleLine = true, tvDeferredEditReady = true),
        )
        assertEquals(
            TextFieldDpadAction.ACTIVATE_IME,
            resolveTextFieldDpadAction(Key.Enter, KeyEventType.KeyDown, singleLine = true, tvDeferredEditReady = true),
        )
    }

    @Test
    fun `弹窗或错误覆盖层激活时遥控方向与确认键不触发快进和暂停`() {
        listOf(
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
        ).forEach { code ->
            val act = resolveTvRemoteKeyDown(
                keyCode = code,
                repeatCount = 0,
                hudVisible = false,
                hasModalOrDrawer = true,
            )
            assertEquals(TvRemoteKeyCommand.NONE, act.command)
        }
    }

    @Test
    fun `Slider D-Pad 左右键按区间步进并正确钳位`() {
        val stepRight = resolveSliderDpadStep(
            key = Key.DirectionRight,
            eventType = KeyEventType.KeyDown,
            currentValue = 0f,
            valueRange = -5f..5f,
        )
        assertEquals(0.5f, stepRight)

        val stepLeftClamped = resolveSliderDpadStep(
            key = Key.DirectionLeft,
            eventType = KeyEventType.KeyDown,
            currentValue = 0.21f,
            valueRange = 0.2f..1f,
        )
        assertEquals(0.2f, stepLeftClamped)

        val stepped = resolveSliderDpadStep(
            key = Key.DirectionRight,
            eventType = KeyEventType.KeyDown,
            currentValue = 16f,
            valueRange = 16f..128f,
            steps = 6,
        )
        assertEquals(32f, stepped)

        assertEquals(
            null,
            resolveSliderDpadStep(
                key = Key.DirectionRight,
                eventType = KeyEventType.KeyUp,
                currentValue = 0f,
                valueRange = 0f..1f,
            ),
        )
    }
}
