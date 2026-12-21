package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon
import io.github.beingnoability.uvuplayer.extension.ExtensionControlAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerStage24PresentationAndBackTest {

    @Test
    fun `PlayerOverlayState and resolveTopOverlayCloseAction enforce layered priority and orthogonal InfoPanel`() {
        val clean = PlayerOverlayState()
        assertFalse(clean.hasAnyModal)
        assertFalse(clean.hasNonInfoModal)
        assertFalse(clean.infoPanelOnlyOpen)
        assertEquals(TopOverlayCloseAction.NONE, resolveTopOverlayCloseAction(clean))

        // SideDrawer + ExtensionModal (e.g., ManualBangumiSubjectDialog) closes dialog first, keeping drawer open
        val stackedDialogOverDrawer = PlayerOverlayState(
            hostModal = HostPlayerModalKind.SIDE_DRAWER,
            activeSideDrawerExtId = "uvu.plugin.anime",
            hasExtensionModal = true,
        )
        assertTrue(stackedDialogOverDrawer.hasAnyModal)
        assertTrue(stackedDialogOverDrawer.hasNonInfoModal)
        assertEquals(TopOverlayCloseAction.CLOSE_EXTENSION_MODAL, resolveTopOverlayCloseAction(stackedDialogOverDrawer))

        val drawerOnly = stackedDialogOverDrawer.copy(hasExtensionModal = false)
        assertEquals(TopOverlayCloseAction.CLOSE_SIDE_DRAWER, resolveTopOverlayCloseAction(drawerOnly))

        // InfoPanel only vs InfoPanel pinned alongside Settings
        val infoOnly = PlayerOverlayState(showInfoPanel = true)
        assertTrue(infoOnly.hasAnyModal)
        assertFalse(infoOnly.hasNonInfoModal)
        assertTrue(infoOnly.infoPanelOnlyOpen)
        assertEquals(TopOverlayCloseAction.CLOSE_INFO_PANEL, resolveTopOverlayCloseAction(infoOnly))

        val infoAndSettings = PlayerOverlayState(
            hostModal = HostPlayerModalKind.SETTINGS,
            showInfoPanel = true,
        )
        assertTrue(infoAndSettings.hasAnyModal)
        assertTrue(infoAndSettings.hasNonInfoModal)
        assertFalse(infoAndSettings.infoPanelOnlyOpen)
        assertEquals(TopOverlayCloseAction.CLOSE_INFO_PANEL, resolveTopOverlayCloseAction(infoAndSettings))
        assertEquals(
            TopOverlayCloseAction.CLOSE_SETTINGS,
            resolveTopOverlayCloseAction(infoAndSettings.copy(showInfoPanel = false)),
        )

        // Episode queue, sibling subs, and playback error close order
        assertEquals(
            TopOverlayCloseAction.CLOSE_EPISODE_QUEUE,
            resolveTopOverlayCloseAction(PlayerOverlayState(hostModal = HostPlayerModalKind.EPISODE_QUEUE)),
        )
        assertEquals(
            TopOverlayCloseAction.CLOSE_SIBLING_SUBS,
            resolveTopOverlayCloseAction(PlayerOverlayState(hostModal = HostPlayerModalKind.SIBLING_SUBS)),
        )
        assertEquals(
            TopOverlayCloseAction.CLOSE_MORE_ACTIONS,
            resolveTopOverlayCloseAction(PlayerOverlayState(hostModal = HostPlayerModalKind.MORE_ACTIONS)),
        )
        assertEquals(
            TopOverlayCloseAction.CLOSE_PLAYBACK_ERROR,
            resolveTopOverlayCloseAction(PlayerOverlayState(hasPlaybackError = true)),
        )
    }

    @Test
    fun `shouldEnablePlayerPredictiveBack disables predictive back when modal open, locked, or on TV`() {
        assertTrue(shouldEnablePlayerPredictiveBack(isTv = false, hasAnyModal = false, isScreenLocked = false))
        assertFalse(shouldEnablePlayerPredictiveBack(isTv = false, hasAnyModal = false, isScreenLocked = true))
        assertFalse(shouldEnablePlayerPredictiveBack(isTv = false, hasAnyModal = true))
        assertFalse(shouldEnablePlayerPredictiveBack(isTv = true, hasAnyModal = false))
        assertFalse(shouldEnablePlayerPredictiveBack(isTv = true, hasAnyModal = true))
    }

    @Test
    fun `resolveDoubleTapZone partitions player width into left rewind, center toggle, right forward`() {
        assertEquals(DoubleTapZone.LEFT_REWIND, resolveDoubleTapZone(tapX = 100f, width = 1000f))
        assertEquals(DoubleTapZone.LEFT_REWIND, resolveDoubleTapZone(tapX = 299f, width = 1000f))
        assertEquals(DoubleTapZone.CENTER_PLAY_PAUSE, resolveDoubleTapZone(tapX = 300f, width = 1000f))
        assertEquals(DoubleTapZone.CENTER_PLAY_PAUSE, resolveDoubleTapZone(tapX = 500f, width = 1000f))
        assertEquals(DoubleTapZone.CENTER_PLAY_PAUSE, resolveDoubleTapZone(tapX = 700f, width = 1000f))
        assertEquals(DoubleTapZone.RIGHT_FORWARD, resolveDoubleTapZone(tapX = 701f, width = 1000f))
        assertEquals(DoubleTapZone.RIGHT_FORWARD, resolveDoubleTapZone(tapX = 950f, width = 1000f))
        assertEquals(DoubleTapZone.CENTER_PLAY_PAUSE, resolveDoubleTapZone(tapX = 0f, width = 0f))
    }

    @Test
    fun `friendlyError surfaces missing file message before generic loading failed`() {
        val (title1, _) = friendlyError("loading failed: No such file or directory")
        assertEquals("找不到媒体文件，可能已被移动或删除", title1)
        val (title2, _) = friendlyError("failed to open: ENOENT")
        assertEquals("找不到媒体文件，可能已被移动或删除", title2)
    }

    @Test
    fun `control bar slot computation protects title width in narrow portrait and expands on wide screens`() {
        // 360dp narrow portrait with 260dp reserved (Back + Title + Native buttons) -> 100dp remaining -> max 2 slots
        val narrowSlots = computeControlBarMaxExtensionSlots(
            availableWidthDp = 360f,
            reservedWidthDp = 260f,
            maxCap = 4,
            slotWidthDp = 48f,
        )
        assertEquals(2, narrowSlots)

        // 192dp narrow squeeze still guarantees at least 1 slot for overflow menu
        val squeezedSlots = computeControlBarMaxExtensionSlots(
            availableWidthDp = 280f,
            reservedWidthDp = 260f,
            maxCap = 4,
            slotWidthDp = 48f,
        )
        assertEquals(1, squeezedSlots)

        // Wide landscape/TV caps at maxCap=4
        val wideSlots = computeControlBarMaxExtensionSlots(
            availableWidthDp = 960f,
            reservedWidthDp = 300f,
            maxCap = 4,
            slotWidthDp = 48f,
        )
        assertEquals(4, wideSlots)
    }

    @Test
    fun `partitionControlBarActions overflows cleanly into 更多 menu when exceeding maxSlots`() {
        val actions = (1..4).map { idx ->
            ControlBarActionSlotItem(
                extensionId = "ext-$idx",
                action = ExtensionControlAction(
                    actionId = "act-$idx",
                    label = "动作$idx",
                    icon = ExtensionActionIcon.entries[(idx - 1) % ExtensionActionIcon.entries.size],
                    onClick = {},
                ),
            )
        }

        val narrowPartition = partitionControlBarActions(actions, maxSlots = 2)
        // maxSlots = 2 -> 1 direct icon + 1 overflow button containing remaining 3
        assertEquals(listOf("act-1"), narrowPartition.visibleActions.map { it.action.actionId })
        assertEquals(listOf("act-2", "act-3", "act-4"), narrowPartition.overflowActions.map { it.action.actionId })

        val oneSlotPartition = partitionControlBarActions(actions, maxSlots = 1)
        assertEquals(emptyList(), oneSlotPartition.visibleActions)
        assertEquals(4, oneSlotPartition.overflowActions.size)

        val exactFit = partitionControlBarActions(actions, maxSlots = 4)
        assertEquals(4, exactFit.visibleActions.size)
        assertTrue(exactFit.overflowActions.isEmpty())
    }

    @Test
    fun `resolveSelectedPortraitCompanionExtId keeps valid selection and falls back on removal`() {
        assertNull(resolveSelectedPortraitCompanionExtId("a", emptyList()))
        assertEquals("b", resolveSelectedPortraitCompanionExtId("b", listOf("a", "b")))
        assertEquals("a", resolveSelectedPortraitCompanionExtId("removed", listOf("a", "b")))
        assertEquals("a", resolveSelectedPortraitCompanionExtId(null, listOf("a", "b")))
    }

    @Test
    fun `shouldHandlePlayerSurfaceTap ignores taps already consumed by HUD IconButtons or Sliders`() {
        assertTrue(shouldHandlePlayerSurfaceTap(consumedByChild = false, dragged = false, longPressFired = false))
        assertFalse(shouldHandlePlayerSurfaceTap(consumedByChild = true, dragged = false, longPressFired = false))
        assertFalse(shouldHandlePlayerSurfaceTap(consumedByChild = false, dragged = true, longPressFired = false))
        assertFalse(shouldHandlePlayerSurfaceTap(consumedByChild = false, dragged = false, longPressFired = true))
    }
}
