package io.github.beingnoability.uvuplayer.ui.player

import io.github.beingnoability.uvuplayer.core.player.PlaybackStatus
import io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon
import io.github.beingnoability.uvuplayer.extension.ExtensionControlAction
import io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession
import io.github.beingnoability.uvuplayer.extension.ExtensionPortraitCompanionHint
import io.github.beingnoability.uvuplayer.extension.ExtensionSessionController
import io.github.beingnoability.uvuplayer.extension.PlayerExtension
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
    fun `shouldEnablePlayerPredictiveBack disables predictive back when modal open, locked, returning to portrait, or on TV`() {
        assertTrue(shouldEnablePlayerPredictiveBack(isTv = false, hasAnyModal = false, isScreenLocked = false))
        assertFalse(shouldEnablePlayerPredictiveBack(isTv = false, hasAnyModal = false, isScreenLocked = true))
        assertFalse(shouldEnablePlayerPredictiveBack(isTv = false, hasAnyModal = false, isScreenLocked = false, willReturnToPortrait = true))
        assertFalse(shouldEnablePlayerPredictiveBack(isTv = false, hasAnyModal = true))
        assertFalse(shouldEnablePlayerPredictiveBack(isTv = true, hasAnyModal = false))
        assertFalse(shouldEnablePlayerPredictiveBack(isTv = true, hasAnyModal = true))
    }

    @Test
    fun `shouldAutoEnterLandscapeForWideVideo never triggers when portrait companion exists and triggers once otherwise`() {
        // Pure edition / comments disabled + wide video in portrait -> auto landscape
        assertTrue(
            shouldAutoEnterLandscapeForWideVideo(
                AutoLandscapeDecisionInput(
                    isTv = false,
                    isInPipMode = false,
                    autoLandscapeForWideVideo = true,
                    anyPortraitCompanion = false,
                    userManuallyToggledOrientation = false,
                    isPortraitOrientation = true,
                    videoWidth = 1920,
                    videoHeight = 1080,
                    alreadyAppliedForEpisode = false,
                ),
            ),
        )
        // Comments enabled (regardless of collapsed/expanded state) -> stays in portrait
        assertFalse(
            shouldAutoEnterLandscapeForWideVideo(
                AutoLandscapeDecisionInput(
                    isTv = false,
                    isInPipMode = false,
                    autoLandscapeForWideVideo = true,
                    anyPortraitCompanion = true,
                    userManuallyToggledOrientation = false,
                    isPortraitOrientation = true,
                    videoWidth = 1920,
                    videoHeight = 1080,
                    alreadyAppliedForEpisode = false,
                ),
            ),
        )
        // Vertical video or already applied or manually toggled -> stays in portrait
        assertFalse(
            shouldAutoEnterLandscapeForWideVideo(
                AutoLandscapeDecisionInput(
                    isTv = false,
                    isInPipMode = false,
                    autoLandscapeForWideVideo = true,
                    anyPortraitCompanion = false,
                    userManuallyToggledOrientation = false,
                    isPortraitOrientation = true,
                    videoWidth = 1080,
                    videoHeight = 1920,
                    alreadyAppliedForEpisode = false,
                ),
            ),
        )
        assertFalse(
            shouldAutoEnterLandscapeForWideVideo(
                AutoLandscapeDecisionInput(
                    isTv = false,
                    isInPipMode = false,
                    autoLandscapeForWideVideo = true,
                    anyPortraitCompanion = false,
                    userManuallyToggledOrientation = false,
                    isPortraitOrientation = true,
                    videoWidth = 1920,
                    videoHeight = 1080,
                    alreadyAppliedForEpisode = true,
                ),
            ),
        )
        assertFalse(
            shouldAutoEnterLandscapeForWideVideo(
                AutoLandscapeDecisionInput(
                    isTv = false,
                    isInPipMode = false,
                    autoLandscapeForWideVideo = true,
                    anyPortraitCompanion = false,
                    userManuallyToggledOrientation = true,
                    isPortraitOrientation = true,
                    videoWidth = 1920,
                    videoHeight = 1080,
                    alreadyAppliedForEpisode = false,
                ),
            ),
        )
    }

    @Test
    fun `shouldBackReturnToPortrait returns to portrait in landscape with companion or manual fullscreen and exits directly otherwise`() {
        // Landscape with portrait companion (expanded or collapsed) -> returns to portrait
        assertTrue(
            shouldBackReturnToPortrait(
                isTv = false,
                isInPipMode = false,
                isPortraitOrientation = false,
                anyPortraitCompanion = true,
                portraitFullscreenRequested = true,
                landscapeEntrySource = LandscapeEntrySource.USER_FULLSCREEN,
            ),
        )
        // Landscape with portrait companion via sensor rotation -> returns to portrait
        assertTrue(
            shouldBackReturnToPortrait(
                isTv = false,
                isInPipMode = false,
                isPortraitOrientation = false,
                anyPortraitCompanion = true,
                portraitFullscreenRequested = false,
                landscapeEntrySource = LandscapeEntrySource.NONE,
            ),
        )
        // Already in portrait -> exits video directly
        assertFalse(
            shouldBackReturnToPortrait(
                isTv = false,
                isInPipMode = false,
                isPortraitOrientation = true,
                anyPortraitCompanion = true,
                portraitFullscreenRequested = false,
                landscapeEntrySource = LandscapeEntrySource.NONE,
            ),
        )
        // Pure edition / comments disabled + auto-entered landscape -> single Back exits directly
        assertFalse(
            shouldBackReturnToPortrait(
                isTv = false,
                isInPipMode = false,
                isPortraitOrientation = false,
                anyPortraitCompanion = false,
                portraitFullscreenRequested = true,
                landscapeEntrySource = LandscapeEntrySource.AUTO_WIDE,
            ),
        )
        // Pure edition / comments disabled + user tapped fullscreen from portrait -> Back returns to portrait
        assertTrue(
            shouldBackReturnToPortrait(
                isTv = false,
                isInPipMode = false,
                isPortraitOrientation = false,
                anyPortraitCompanion = false,
                portraitFullscreenRequested = true,
                landscapeEntrySource = LandscapeEntrySource.USER_FULLSCREEN,
            ),
        )
        // TV & PiP -> always exit directly
        assertFalse(
            shouldBackReturnToPortrait(
                isTv = true,
                isInPipMode = false,
                isPortraitOrientation = false,
                anyPortraitCompanion = true,
                portraitFullscreenRequested = true,
                landscapeEntrySource = LandscapeEntrySource.USER_FULLSCREEN,
            ),
        )
        assertFalse(
            shouldBackReturnToPortrait(
                isTv = false,
                isInPipMode = true,
                isPortraitOrientation = false,
                anyPortraitCompanion = true,
                portraitFullscreenRequested = true,
                landscapeEntrySource = LandscapeEntrySource.USER_FULLSCREEN,
            ),
        )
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
        assertEquals("Media file not found; it may have been moved or deleted", title1)
        val (title2, _) = friendlyError("failed to open: ENOENT")
        assertEquals("Media file not found; it may have been moved or deleted", title2)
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
        val standardIcons = listOf(
            ExtensionActionIcon.Subtitles,
            ExtensionActionIcon.Danmaku,
            ExtensionActionIcon.Tune,
            ExtensionActionIcon.Comment,
            ExtensionActionIcon.Extension,
        )
        val actions = (1..4).map { idx ->
            ControlBarActionSlotItem(
                extensionId = "ext-$idx",
                action = ExtensionControlAction(
                    actionId = "act-$idx",
                    label = "动作$idx",
                    icon = standardIcons[(idx - 1) % standardIcons.size],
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

    @Test
    fun `resolvePreAttachPortraitCompanionState honors extension hint and episode-switch preserved collapse`() {
        fun stubExt(extId: String, hint: ExtensionPortraitCompanionHint): PlayerExtension = object : PlayerExtension {
            override val id: String = extId
            override val displayName: String = extId
            override fun initialPortraitCompanionHint(isTvDevice: Boolean): ExtensionPortraitCompanionHint =
                if (isTvDevice) ExtensionPortraitCompanionHint.NONE else hint
            override fun createSession(session: ExtensionPlayerSession): ExtensionSessionController = error("unused")
            @androidx.compose.runtime.Composable
            override fun SettingsSectionContent(isTv: Boolean, showMessage: (String) -> Unit) = Unit
        }
        val exts = listOf(
            stubExt("uvu.ext.danmaku", ExtensionPortraitCompanionHint.NONE),
            stubExt("uvu.ext.comment", ExtensionPortraitCompanionHint.EXPANDED),
            stubExt("uvu.ext.wiki", ExtensionPortraitCompanionHint.COLLAPSED),
        )

        val tvState = resolvePreAttachPortraitCompanionState(exts, isTv = true)
        assertTrue(tvState.extIds.isEmpty())
        assertTrue(tvState.collapsedByExtId.isEmpty())

        val phoneDefault = resolvePreAttachPortraitCompanionState(exts, isTv = false)
        assertEquals(listOf("uvu.ext.comment", "uvu.ext.wiki"), phoneDefault.extIds)
        assertEquals(false, phoneDefault.collapsedByExtId["uvu.ext.comment"])
        assertEquals(true, phoneDefault.collapsedByExtId["uvu.ext.wiki"])

        // Episode switch preserves user's manual collapse/expand choice while controllers re-attach
        val preserved = resolvePreAttachPortraitCompanionState(
            extensions = exts,
            isTv = false,
            preservedCollapsedByExtId = mapOf("uvu.ext.comment" to true, "uvu.ext.wiki" to false),
        )
        assertEquals(true, preserved.collapsedByExtId["uvu.ext.comment"])
        assertEquals(false, preserved.collapsedByExtId["uvu.ext.wiki"])
    }

    @Test
    fun `portrait initial layout settlement gates wide and vertical phone launches and skips TV, PiP, audio-only, and errors`() {
        val base = PortraitLayoutSettlementInput(
            isTv = false,
            isInPipMode = false,
            isPortraitOrientation = true,
            fullscreenRequested = false,
            effectiveError = null,
            settledForLaunch = false,
            hasPotentialPortraitCompanion = true,
            autoLandscapeForWideVideo = true,
            extensionsReady = true,
            launchSessionGeneration = 1L,
            videoWidth = 0,
            videoHeight = 0,
            playbackStatus = PlaybackStatus.LOADING,
            hasVideoTrack = false,
            hasAudioTrack = false,
            durationMs = 0L,
        )

        // Active gate on phone portrait before video dimensions arrive; LOADING does NOT falsely settle as audio-only
        assertTrue(shouldGatePortraitInitialLayout(base))
        assertFalse(isPortraitLayoutReadyToSettle(base))
        assertFalse(isPortraitLayoutReadyToSettle(base.copy(launchSessionGeneration = 0L, videoWidth = 1920, videoHeight = 1080)))
        // During onNewIntent prepareEpisode IO window (isPreparing = true), stale PLAYING/dimensions must NOT prematurely settle
        assertFalse(
            isPortraitLayoutReadyToSettle(
                base.copy(
                    isPreparing = true,
                    playbackStatus = PlaybackStatus.PLAYING,
                    durationMs = 120_000L,
                    videoWidth = 1920,
                    videoHeight = 1080,
                ),
            ),
        )

        // Cold-start dead process: wait for extensionsReady before settling or auto-rotating
        assertFalse(isPortraitLayoutReadyToSettle(base.copy(extensionsReady = false, videoWidth = 1920, videoHeight = 1080)))
        assertFalse(
            shouldAutoEnterLandscapeForWideVideo(
                AutoLandscapeDecisionInput(
                    isTv = false,
                    isInPipMode = false,
                    autoLandscapeForWideVideo = true,
                    anyPortraitCompanion = false,
                    userManuallyToggledOrientation = false,
                    isPortraitOrientation = true,
                    videoWidth = 1920,
                    videoHeight = 1080,
                    alreadyAppliedForEpisode = false,
                    extensionsReady = false,
                ),
            ),
        )

        // Once extensionsReady && video dimensions arrive (landscape or portrait), settle immediately
        assertTrue(isPortraitLayoutReadyToSettle(base.copy(videoWidth = 1920, videoHeight = 1080)))
        assertTrue(isPortraitLayoutReadyToSettle(base.copy(videoWidth = 1080, videoHeight = 1920)))

        // Audio-only file settles immediately once READY/PLAYING with no video track
        assertTrue(
            isPortraitLayoutReadyToSettle(
                base.copy(
                    playbackStatus = PlaybackStatus.READY,
                    hasVideoTrack = false,
                    hasAudioTrack = true,
                ),
            ),
        )
        assertFalse(
            isPortraitLayoutReadyToSettle(
                base.copy(
                    playbackStatus = PlaybackStatus.READY,
                    hasVideoTrack = true,
                    hasAudioTrack = true,
                ),
            ),
        )

        // Error immediately drops gate (0 frames)
        assertFalse(shouldGatePortraitInitialLayout(base.copy(effectiveError = "Network error")))
        assertTrue(isPortraitLayoutReadyToSettle(base.copy(effectiveError = "Network error")))

        // TV, PiP, landscape launch, settled episode switch, and Pure without autoLandscape skip gate with 0 delay
        assertFalse(shouldGatePortraitInitialLayout(base.copy(isTv = true)))
        assertFalse(shouldGatePortraitInitialLayout(base.copy(isInPipMode = true)))
        assertFalse(shouldGatePortraitInitialLayout(base.copy(isPortraitOrientation = false)))
        assertFalse(shouldGatePortraitInitialLayout(base.copy(settledForLaunch = true)))
        assertFalse(
            shouldGatePortraitInitialLayout(
                base.copy(
                    hasPotentialPortraitCompanion = false,
                    autoLandscapeForWideVideo = false,
                    extensionsReady = true,
                ),
            ),
        )
        // Pure build WITH autoLandscapeForWideVideo still gates until orientation settles
        assertTrue(
            shouldGatePortraitInitialLayout(
                base.copy(
                    hasPotentialPortraitCompanion = false,
                    autoLandscapeForWideVideo = true,
                    extensionsReady = true,
                ),
            ),
        )
    }
}
