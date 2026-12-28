package io.github.beingnoability.uvuplayer.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvFocusAndFormLogicTest {

    private val allThreeTabs = listOf(HomeTab.MEDIA_SOURCE, HomeTab.RECENT, HomeTab.SETTINGS)
    private val tabsWithoutRecent = listOf(HomeTab.MEDIA_SOURCE, HomeTab.SETTINGS)

    @Test
    fun `resolveTvFocusedTabCommit commits visible tab when different from selected`() {
        assertEquals(
            HomeTab.RECENT,
            resolveTvFocusedTabCommit(HomeTab.RECENT, HomeTab.MEDIA_SOURCE, allThreeTabs),
        )
        assertEquals(
            HomeTab.SETTINGS,
            resolveTvFocusedTabCommit(HomeTab.SETTINGS, HomeTab.MEDIA_SOURCE, allThreeTabs),
        )
        assertEquals(
            HomeTab.MEDIA_SOURCE,
            resolveTvFocusedTabCommit(HomeTab.MEDIA_SOURCE, HomeTab.SETTINGS, tabsWithoutRecent),
        )
    }

    @Test
    fun `resolveTvFocusedTabCommit returns null for same tab null focus or empty tabs`() {
        assertNull(resolveTvFocusedTabCommit(HomeTab.MEDIA_SOURCE, HomeTab.MEDIA_SOURCE, allThreeTabs))
        assertNull(resolveTvFocusedTabCommit(HomeTab.RECENT, HomeTab.RECENT, allThreeTabs))
        assertNull(resolveTvFocusedTabCommit(HomeTab.SETTINGS, HomeTab.SETTINGS, allThreeTabs))
        assertNull(resolveTvFocusedTabCommit(null, HomeTab.MEDIA_SOURCE, allThreeTabs))
        assertNull(resolveTvFocusedTabCommit(HomeTab.MEDIA_SOURCE, HomeTab.SETTINGS, emptyList()))
    }

    @Test
    fun `resolveTvFocusedTabCommit filters hidden RECENT tab safely and falls back when selected is hidden`() {
        assertNull(
            resolveTvFocusedTabCommit(HomeTab.RECENT, HomeTab.MEDIA_SOURCE, tabsWithoutRecent),
        )
        assertNull(
            resolveTvFocusedTabCommit(HomeTab.RECENT, HomeTab.SETTINGS, tabsWithoutRecent),
        )
        assertEquals(
            HomeTab.MEDIA_SOURCE,
            resolveTvFocusedTabCommit(HomeTab.RECENT, HomeTab.RECENT, tabsWithoutRecent),
        )
        assertEquals(
            HomeTab.MEDIA_SOURCE,
            resolveTvRailTargetTab(HomeTab.RECENT, tabsWithoutRecent),
        )
        assertEquals(
            HomeTab.SETTINGS,
            resolveTvRailTargetTab(HomeTab.SETTINGS, tabsWithoutRecent),
        )
        assertNull(resolveTvRailTargetTab(HomeTab.MEDIA_SOURCE, emptyList()))
    }

    @Test
    fun `shouldTriggerTvRightContentEntry enforces matching visible selected tab`() {
        assertTrue(shouldTriggerTvRightContentEntry(HomeTab.MEDIA_SOURCE, HomeTab.MEDIA_SOURCE, allThreeTabs))
        assertTrue(shouldTriggerTvRightContentEntry(HomeTab.SETTINGS, HomeTab.SETTINGS, tabsWithoutRecent))
        assertFalse(shouldTriggerTvRightContentEntry(HomeTab.RECENT, HomeTab.SETTINGS, allThreeTabs))
        assertFalse(shouldTriggerTvRightContentEntry(HomeTab.RECENT, HomeTab.RECENT, tabsWithoutRecent))
        assertFalse(shouldTriggerTvRightContentEntry(HomeTab.MEDIA_SOURCE, HomeTab.MEDIA_SOURCE, emptyList()))
        assertEquals(90L, TV_RAIL_FOCUS_DEBOUNCE_MS)
    }

    @Test
    fun `fast traversal across middle tab only commits final settled tab after debounce`() = runBlocking {
        var selectedTab = HomeTab.MEDIA_SOURCE
        val committed = mutableListOf<HomeTab>()
        val debounceGates = mutableListOf<CompletableDeferred<Unit>>()

        val coordinator = TvRailFocusCoordinator(
            scope = this,
            delayDebounce = {
                val gate = CompletableDeferred<Unit>()
                debounceGates += gate
                gate.await()
            },
            waitTwoFrames = {},
            readSelectedTab = { selectedTab },
            readVisibleTabs = { allThreeTabs },
            onSelectTab = {
                selectedTab = it
                committed += it
            },
            onRequestContentFocus = {},
        )

        coordinator.onRailItemFocused(HomeTab.RECENT)
        yield()
        assertEquals(1, debounceGates.size)
        assertEquals(emptyList(), committed)

        coordinator.onRailItemFocused(HomeTab.SETTINGS)
        yield()
        assertEquals(2, debounceGates.size)
        assertEquals(emptyList(), committed)

        debounceGates[0].complete(Unit)
        yield()
        assertEquals(emptyList(), committed)

        debounceGates[1].complete(Unit)
        yield()
        assertEquals(listOf(HomeTab.SETTINGS), committed)
        assertEquals(HomeTab.SETTINGS, selectedTab)

        coordinator.cancelAll()
    }

    @Test
    fun `immediate RIGHT or OK commit cancels debounce and enters content after two frames`() = runBlocking {
        var selectedTab = HomeTab.MEDIA_SOURCE
        val committed = mutableListOf<HomeTab>()
        val debounceGates = mutableListOf<CompletableDeferred<Unit>>()
        val frameGates = mutableListOf<CompletableDeferred<Unit>>()
        var contentFocusCount = 0

        val coordinator = TvRailFocusCoordinator(
            scope = this,
            delayDebounce = {
                val gate = CompletableDeferred<Unit>()
                debounceGates += gate
                gate.await()
            },
            waitTwoFrames = {
                val gate = CompletableDeferred<Unit>()
                frameGates += gate
                gate.await()
            },
            readSelectedTab = { selectedTab },
            readVisibleTabs = { allThreeTabs },
            onSelectTab = {
                selectedTab = it
                committed += it
            },
            onRequestContentFocus = { contentFocusCount++ },
        )

        coordinator.onRailItemFocused(HomeTab.RECENT)
        yield()
        assertEquals(emptyList(), committed)

        coordinator.commitAndEnterContent(HomeTab.RECENT)
        assertEquals(listOf(HomeTab.RECENT), committed)
        assertEquals(HomeTab.RECENT, selectedTab)

        yield()
        assertEquals(1, frameGates.size)
        assertEquals(0, contentFocusCount)

        debounceGates[0].complete(Unit)
        yield()
        assertEquals(listOf(HomeTab.RECENT), committed)

        frameGates[0].complete(Unit)
        yield()
        assertEquals(1, contentFocusCount)

        coordinator.cancelAll()
    }

    @Test
    fun `stale right-content entry is cancelled on fast switch or rail movement`() = runBlocking {
        var selectedTab = HomeTab.MEDIA_SOURCE
        val frameGates = mutableListOf<CompletableDeferred<Unit>>()
        var contentFocusCount = 0

        val coordinator = TvRailFocusCoordinator(
            scope = this,
            delayDebounce = {},
            waitTwoFrames = {
                val gate = CompletableDeferred<Unit>()
                frameGates += gate
                gate.await()
            },
            readSelectedTab = { selectedTab },
            readVisibleTabs = { allThreeTabs },
            onSelectTab = { selectedTab = it },
            onRequestContentFocus = { contentFocusCount++ },
        )

        coordinator.commitAndEnterContent(HomeTab.RECENT)
        yield()
        assertEquals(HomeTab.RECENT, selectedTab)
        assertEquals(1, frameGates.size)

        coordinator.commitAndEnterContent(HomeTab.SETTINGS)
        yield()
        assertEquals(HomeTab.SETTINGS, selectedTab)
        assertEquals(2, frameGates.size)

        frameGates[0].complete(Unit)
        yield()
        assertEquals(0, contentFocusCount)

        frameGates[1].complete(Unit)
        yield()
        assertEquals(1, contentFocusCount)

        coordinator.commitAndEnterContent(HomeTab.MEDIA_SOURCE)
        yield()
        assertEquals(3, frameGates.size)

        coordinator.onRailItemFocused(HomeTab.RECENT)
        frameGates[2].complete(Unit)
        yield()
        assertEquals(1, contentFocusCount)

        coordinator.cancelAll()
    }

    @Test
    fun `leaving rail cancels pending debounce to avoid overriding programmatic tab switch`() = runBlocking {
        var selectedTab = HomeTab.MEDIA_SOURCE
        val committed = mutableListOf<HomeTab>()
        val debounceGates = mutableListOf<CompletableDeferred<Unit>>()

        val coordinator = TvRailFocusCoordinator(
            scope = this,
            delayDebounce = {
                val gate = CompletableDeferred<Unit>()
                debounceGates += gate
                gate.await()
            },
            waitTwoFrames = {},
            readSelectedTab = { selectedTab },
            readVisibleTabs = { allThreeTabs },
            onSelectTab = {
                selectedTab = it
                committed += it
            },
            onRequestContentFocus = {},
        )

        coordinator.onRailItemFocused(HomeTab.RECENT)
        yield()
        assertEquals(1, debounceGates.size)

        coordinator.onRailHasFocusChanged(false)
        selectedTab = HomeTab.SETTINGS
        debounceGates[0].complete(Unit)
        yield()

        assertEquals(emptyList(), committed)
        assertEquals(HomeTab.SETTINGS, selectedTab)

        coordinator.cancelAll()
    }
}
