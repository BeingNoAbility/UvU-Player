package io.github.beingnoability.uvuplayer.ui.theme

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.text.input.VisualTransformation
import io.github.beingnoability.uvuplayer.platform.computeTvNormalizedDensityDpi
import io.github.beingnoability.uvuplayer.ui.components.FormConnectionTestState
import io.github.beingnoability.uvuplayer.ui.components.UvUFormChoiceOption
import io.github.beingnoability.uvuplayer.ui.components.UvUFormField
import io.github.beingnoability.uvuplayer.ui.components.UvUFormFieldVisibility
import io.github.beingnoability.uvuplayer.ui.components.UvUFormTestResult
import io.github.beingnoability.uvuplayer.ui.components.isVisibleFor
import io.github.beingnoability.uvuplayer.ui.components.shouldCancelFormTestOnDraftChange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvFocusAndFormLogicTest {

    @Test
    fun `resolveTextFieldDpadAction handles singleLine vertical focus escape on KeyDown`() {
        assertEquals(
            TextFieldDpadAction.MOVE_DOWN_OR_NEXT,
            resolveTextFieldDpadAction(
                key = Key.DirectionDown,
                eventType = KeyEventType.KeyDown,
                singleLine = true,
            ),
        )
        assertEquals(
            TextFieldDpadAction.MOVE_UP_OR_PREVIOUS,
            resolveTextFieldDpadAction(
                key = Key.DirectionUp,
                eventType = KeyEventType.KeyDown,
                singleLine = true,
            ),
        )
        assertEquals(
            TextFieldDpadAction.NONE,
            resolveTextFieldDpadAction(
                key = Key.DirectionLeft,
                eventType = KeyEventType.KeyDown,
                singleLine = true,
            ),
        )
        assertEquals(
            TextFieldDpadAction.NONE,
            resolveTextFieldDpadAction(
                key = Key.DirectionRight,
                eventType = KeyEventType.KeyDown,
                singleLine = true,
            ),
        )
    }

    @Test
    fun `resolveTextFieldDpadAction blocks non-KeyDown events, modifiers, and multiline vertical escape`() {
        val nonDownTypes = listOf(KeyEventType.KeyUp, KeyEventType.Unknown)
        val keys = listOf(Key.DirectionDown, Key.DirectionUp, Key.DirectionCenter, Key.Enter, Key.NumPadEnter)

        nonDownTypes.forEach { eventType ->
            keys.forEach { key ->
                assertEquals(
                    TextFieldDpadAction.NONE,
                    resolveTextFieldDpadAction(
                        key = key,
                        eventType = eventType,
                        singleLine = true,
                        hasModifiers = false,
                        tvDeferredEditReady = true,
                    ),
                )
            }
        }

        keys.forEach { key ->
            assertEquals(
                TextFieldDpadAction.NONE,
                resolveTextFieldDpadAction(
                    key = key,
                    eventType = KeyEventType.KeyDown,
                    singleLine = true,
                    hasModifiers = true,
                    tvDeferredEditReady = true,
                ),
            )
        }

        assertEquals(
            TextFieldDpadAction.NONE,
            resolveTextFieldDpadAction(
                key = Key.DirectionDown,
                eventType = KeyEventType.KeyDown,
                singleLine = false,
            ),
        )
        assertEquals(
            TextFieldDpadAction.NONE,
            resolveTextFieldDpadAction(
                key = Key.DirectionUp,
                eventType = KeyEventType.KeyDown,
                singleLine = false,
            ),
        )
    }

    @Test
    fun `resolveTextFieldDpadAction activates IME only when tvDeferredEditReady is true`() {
        val activationKeys = listOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)
        activationKeys.forEach { key ->
            assertEquals(
                TextFieldDpadAction.ACTIVATE_IME,
                resolveTextFieldDpadAction(
                    key = key,
                    eventType = KeyEventType.KeyDown,
                    singleLine = true,
                    tvDeferredEditReady = true,
                ),
            )
            assertEquals(
                TextFieldDpadAction.ACTIVATE_IME,
                resolveTextFieldDpadAction(
                    key = key,
                    eventType = KeyEventType.KeyDown,
                    singleLine = false,
                    tvDeferredEditReady = true,
                ),
            )
            assertEquals(
                TextFieldDpadAction.NONE,
                resolveTextFieldDpadAction(
                    key = key,
                    eventType = KeyEventType.KeyDown,
                    singleLine = true,
                    tvDeferredEditReady = false,
                ),
            )
        }
        assertEquals(
            TextFieldDpadAction.NONE,
            resolveTextFieldDpadAction(
                key = Key.Spacebar,
                eventType = KeyEventType.KeyDown,
                singleLine = true,
                tvDeferredEditReady = true,
            ),
        )
    }

    @Test
    fun `resolveSliderDpadStep steps continuously and discretely with clamping`() {
        val leftContinuous = assertNotNull(
            resolveSliderDpadStep(
                key = Key.DirectionLeft,
                eventType = KeyEventType.KeyDown,
                currentValue = 50f,
                valueRange = 0f..100f,
                steps = 0,
            ),
        )
        assertEquals(45f, leftContinuous, 1e-4f)

        val rightContinuous = assertNotNull(
            resolveSliderDpadStep(
                key = Key.DirectionRight,
                eventType = KeyEventType.KeyDown,
                currentValue = 50f,
                valueRange = 0f..100f,
                steps = 0,
            ),
        )
        assertEquals(55f, rightContinuous, 1e-4f)

        val discreteRight = assertNotNull(
            resolveSliderDpadStep(
                key = Key.DirectionRight,
                eventType = KeyEventType.KeyDown,
                currentValue = 25f,
                valueRange = 0f..100f,
                steps = 3,
            ),
        )
        assertEquals(50f, discreteRight, 1e-4f)

        val clampedMin = assertNotNull(
            resolveSliderDpadStep(
                key = Key.DirectionLeft,
                eventType = KeyEventType.KeyDown,
                currentValue = 2f,
                valueRange = 0f..100f,
                steps = 0,
            ),
        )
        assertEquals(0f, clampedMin, 1e-4f)

        val clampedMax = assertNotNull(
            resolveSliderDpadStep(
                key = Key.DirectionRight,
                eventType = KeyEventType.KeyDown,
                currentValue = 98f,
                valueRange = 0f..100f,
                steps = 0,
            ),
        )
        assertEquals(100f, clampedMax, 1e-4f)
    }

    @Test
    fun `resolveSliderDpadStep returns null for non-horizontal keys, modifiers, KeyUp, and invalid ranges`() {
        assertNull(
            resolveSliderDpadStep(
                key = Key.DirectionUp,
                eventType = KeyEventType.KeyDown,
                currentValue = 50f,
                valueRange = 0f..100f,
            ),
        )
        assertNull(
            resolveSliderDpadStep(
                key = Key.DirectionDown,
                eventType = KeyEventType.KeyDown,
                currentValue = 50f,
                valueRange = 0f..100f,
            ),
        )
        assertNull(
            resolveSliderDpadStep(
                key = Key.DirectionCenter,
                eventType = KeyEventType.KeyDown,
                currentValue = 50f,
                valueRange = 0f..100f,
            ),
        )
        assertNull(
            resolveSliderDpadStep(
                key = Key.DirectionRight,
                eventType = KeyEventType.KeyUp,
                currentValue = 50f,
                valueRange = 0f..100f,
            ),
        )
        assertNull(
            resolveSliderDpadStep(
                key = Key.DirectionRight,
                eventType = KeyEventType.KeyDown,
                currentValue = 50f,
                valueRange = 0f..100f,
                hasModifiers = true,
            ),
        )
        assertNull(
            resolveSliderDpadStep(
                key = Key.DirectionRight,
                eventType = KeyEventType.KeyDown,
                currentValue = 5f,
                valueRange = 5f..5f,
            ),
        )
    }

    @Test
    fun `TvTextFieldConfig exposes safe default configuration`() {
        val config = TvTextFieldConfig()
        assertTrue(config.enabled)
        assertFalse(config.readOnly)
        assertFalse(config.isError)
        assertEquals(VisualTransformation.None, config.visualTransformation)
        assertEquals(KeyboardOptions.Default, config.keyboardOptions)
        assertEquals(KeyboardActions.Default, config.keyboardActions)
        assertTrue(config.singleLine)
        assertNull(config.downFocusRequester)
    }

    @Test
    fun `UvUFormField isVisibleFor evaluates unconditional, explicit values, defaults, and blank values`() {
        val unconditional = UvUFormField.Toggle(key = "enabled", label = "Enabled")
        assertTrue(unconditional.isVisibleFor(emptyMap(), emptyMap()))

        val conditionalText = UvUFormField.Text(
            key = "custom_host",
            label = "Host",
            visibleWhen = UvUFormFieldVisibility(fieldKey = "mode", expectedValues = setOf("custom", "proxy")),
        )
        assertTrue(
            conditionalText.isVisibleFor(
                values = mapOf("mode" to "custom"),
                defaults = mapOf("mode" to "auto"),
            ),
        )
        assertTrue(
            conditionalText.isVisibleFor(
                values = mapOf("mode" to "proxy"),
                defaults = emptyMap(),
            ),
        )
        assertFalse(
            conditionalText.isVisibleFor(
                values = mapOf("mode" to "auto"),
                defaults = mapOf("mode" to "custom"),
            ),
        )
        assertTrue(
            conditionalText.isVisibleFor(
                values = emptyMap(),
                defaults = mapOf("mode" to "custom"),
            ),
        )
        assertFalse(
            conditionalText.isVisibleFor(
                values = emptyMap(),
                defaults = mapOf("mode" to "auto"),
            ),
        )
        assertFalse(
            conditionalText.isVisibleFor(
                values = emptyMap(),
                defaults = emptyMap(),
            ),
        )
        assertFalse(
            conditionalText.isVisibleFor(
                values = mapOf("mode" to ""),
                defaults = mapOf("mode" to "custom"),
            ),
        )
        assertFalse(
            conditionalText.isVisibleFor(
                values = mapOf("mode" to "   "),
                defaults = mapOf("mode" to "custom"),
            ),
        )

        val emptyAllowed = UvUFormField.SingleChoice(
            key = "fallback",
            label = "Fallback",
            options = listOf(UvUFormChoiceOption("a", "A")),
            defaultValue = "a",
            visibleWhen = UvUFormFieldVisibility(fieldKey = "override", expectedValues = setOf("")),
        )
        assertTrue(emptyAllowed.isVisibleFor(emptyMap(), emptyMap()))
        assertTrue(emptyAllowed.isVisibleFor(mapOf("override" to ""), mapOf("override" to "non_empty")))
        assertFalse(emptyAllowed.isVisibleFor(mapOf("override" to "set"), emptyMap()))
    }

    @Test
    fun `computeTvNormalizedDensityDpi scales 720p, 1080p, 4K and handles unusual DPI boundaries`() {
        // 720p (1280px): target = round(1280 * 160 / 960) = 213
        assertEquals(213, computeTvNormalizedDensityDpi(currentDensityDpi = 160, widthPx = 1280))
        assertEquals(240, computeTvNormalizedDensityDpi(currentDensityDpi = 240, widthPx = 1280))

        // 1080p (1920px): target = 320
        assertEquals(320, computeTvNormalizedDensityDpi(currentDensityDpi = 240, widthPx = 1920))
        assertEquals(320, computeTvNormalizedDensityDpi(currentDensityDpi = 320, widthPx = 1920))
        assertEquals(420, computeTvNormalizedDensityDpi(currentDensityDpi = 420, widthPx = 1920))

        // 4K (3840px): target = 640
        assertEquals(640, computeTvNormalizedDensityDpi(currentDensityDpi = 320, widthPx = 3840))
        assertEquals(640, computeTvNormalizedDensityDpi(currentDensityDpi = 480, widthPx = 3840))
        assertEquals(640, computeTvNormalizedDensityDpi(currentDensityDpi = 640, widthPx = 3840))
        assertEquals(720, computeTvNormalizedDensityDpi(currentDensityDpi = 720, widthPx = 3840))

        // Unusual resolutions & invalid/zero boundaries
        assertEquals(228, computeTvNormalizedDensityDpi(currentDensityDpi = 160, widthPx = 1366))
        assertEquals(427, computeTvNormalizedDensityDpi(currentDensityDpi = 320, widthPx = 2560))
        assertEquals(240, computeTvNormalizedDensityDpi(currentDensityDpi = 240, widthPx = 0))
        assertEquals(240, computeTvNormalizedDensityDpi(currentDensityDpi = 240, widthPx = -1920))
        assertEquals(0, computeTvNormalizedDensityDpi(currentDensityDpi = 0, widthPx = 1920))
        assertEquals(-160, computeTvNormalizedDensityDpi(currentDensityDpi = -160, widthPx = 1920))
    }

    @Test
    fun `shouldCancelFormTestOnDraftChange skips initial load and triggers only on post-load draft edits`() {
        val initial = mapOf("url" to "https://a.example") to mapOf("token" to "s1")
        val editedValue = mapOf("url" to "https://b.example") to mapOf("token" to "s1")
        val editedSecret = mapOf("url" to "https://a.example") to mapOf("token" to "s2")

        assertFalse(shouldCancelFormTestOnDraftChange(loaded = false, previousDraftSnapshot = null, currentDraftSnapshot = initial))
        assertFalse(shouldCancelFormTestOnDraftChange(loaded = false, previousDraftSnapshot = initial, currentDraftSnapshot = editedValue))
        assertFalse(shouldCancelFormTestOnDraftChange(loaded = true, previousDraftSnapshot = null, currentDraftSnapshot = initial))
        assertFalse(shouldCancelFormTestOnDraftChange(loaded = true, previousDraftSnapshot = initial, currentDraftSnapshot = initial))
        assertTrue(shouldCancelFormTestOnDraftChange(loaded = true, previousDraftSnapshot = initial, currentDraftSnapshot = editedValue))
        assertTrue(shouldCancelFormTestOnDraftChange(loaded = true, previousDraftSnapshot = initial, currentDraftSnapshot = editedSecret))
    }

    @Test
    fun `FormConnectionTestState cancels in-flight test on draft edit and never publishes stale result`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val state = FormConnectionTestState()
            val started = CompletableDeferred<Unit>()
            val allowReturn = CompletableDeferred<Unit>()
            val cancelledSignal = CompletableDeferred<Unit>()

            state.start(
                scope = scope,
                callback = { _, _ ->
                    started.complete(Unit)
                    try {
                        allowReturn.await()
                        UvUFormTestResult.Success("STALE_OK")
                    } finally {
                        cancelledSignal.complete(Unit)
                    }
                },
                values = mapOf("url" to "https://old.example"),
                secrets = emptyMap(),
            )
            started.await()
            assertTrue(state.inProgress)
            assertNull(state.result)

            // User edits draft while test is in flight -> cancels job, resets inProgress and result immediately
            state.cancelAndClear()
            assertFalse(state.inProgress)
            assertNull(state.result)

            allowReturn.complete(Unit)
            cancelledSignal.await()
            state.cancelAndAwaitSettled()
            assertFalse(state.inProgress)
            assertNull(state.result)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `FormConnectionTestState cancelAndAwaitSettled waits for in-flight finally cleanup before save`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val state = FormConnectionTestState()
            val events = Collections.synchronizedList(mutableListOf<String>())
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()

            state.start(
                scope = scope,
                callback = { _, _ ->
                    started.complete(Unit)
                    try {
                        gate.await()
                        UvUFormTestResult.Success("OK")
                    } finally {
                        withContext(NonCancellable) {
                            delay(40L)
                            events.add("evict_finished")
                        }
                    }
                },
                values = mapOf("url" to "https://selfsigned.local"),
                secrets = emptyMap(),
            )
            started.await()

            // Clicking Save cancels in-flight test and joins until finally { evictInsecureOrigin } finishes
            state.cancelAndAwaitSettled()
            events.add("save_started")

            assertEquals(listOf("evict_finished", "save_started"), events.toList())
            assertFalse(state.inProgress)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `FormConnectionTestState edit then immediate save still awaits cancelling test finally before save`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val state = FormConnectionTestState()
            val events = Collections.synchronizedList(mutableListOf<String>())
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()

            state.start(
                scope = scope,
                callback = { _, _ ->
                    started.complete(Unit)
                    try {
                        gate.await()
                        UvUFormTestResult.Success("OK")
                    } finally {
                        withContext(NonCancellable) {
                            delay(40L)
                            events.add("evict_finished")
                        }
                    }
                },
                values = mapOf("url" to "https://selfsigned.local"),
                secrets = emptyMap(),
            )
            started.await()

            // User edits field (cancelling test) and immediately clicks Save before finally completes
            state.cancelAndClear()
            assertFalse(state.inProgress)
            assertNull(state.result)

            state.cancelAndAwaitSettled()
            events.add("save_started")

            assertEquals(listOf("evict_finished", "save_started"), events.toList())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `TvConfirmKeySymmetryGuard blocks cross-focus long-press repeat KeyDown and release KeyUp`() {
        val guard = TvConfirmKeySymmetryGuard()
        guard.onFocusChanged(true)

        // Newly focused dialog item never received repeatCount==0 KeyDown:
        // held-over repeat KeyDowns and trailing KeyUp must ALL be consumed so onClick never misfires.
        for (key in listOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.Spacebar)) {
            assertEquals(
                TvConfirmKeyDecision.CONSUME,
                guard.onPreviewKey(key, KeyEventType.KeyDown, repeatCount = 1, downTime = 1000L, hasModifiers = false),
            )
            assertEquals(
                TvConfirmKeyDecision.CONSUME,
                guard.onPreviewKey(key, KeyEventType.KeyDown, repeatCount = 2, downTime = 1000L, hasModifiers = false),
            )
            assertEquals(
                TvConfirmKeyDecision.CONSUME,
                guard.onPreviewKey(key, KeyEventType.KeyUp, repeatCount = 0, downTime = 1000L, hasModifiers = false),
            )
        }

        // Immediate subsequent intentional click (repeatCount==0 KeyDown -> matching downTime KeyUp) passes cleanly.
        assertEquals(
            TvConfirmKeyDecision.PASS,
            guard.onPreviewKey(Key.DirectionCenter, KeyEventType.KeyDown, repeatCount = 0, downTime = 2000L, hasModifiers = false),
        )
        assertEquals(
            TvConfirmKeyDecision.PASS,
            guard.onPreviewKey(Key.DirectionCenter, KeyEventType.KeyUp, repeatCount = 0, downTime = 2000L, hasModifiers = false),
        )
        // Duplicate trailing KeyUp after completing click is still consumed.
        assertEquals(
            TvConfirmKeyDecision.CONSUME,
            guard.onPreviewKey(Key.DirectionCenter, KeyEventType.KeyUp, repeatCount = 0, downTime = 2000L, hasModifiers = false),
        )
    }

    @Test
    fun `TvConfirmKeySymmetryGuard passes same-node long-press repeats and rejects mismatched downTime or focus loss`() {
        val guard = TvConfirmKeySymmetryGuard()
        guard.onFocusChanged(true)

        // Same node holding DirectionCenter to trigger combinedClickable long-press: same-downTime repeats pass.
        assertEquals(
            TvConfirmKeyDecision.PASS,
            guard.onPreviewKey(Key.DirectionCenter, KeyEventType.KeyDown, repeatCount = 0, downTime = 3000L, hasModifiers = false),
        )
        assertEquals(
            TvConfirmKeyDecision.PASS,
            guard.onPreviewKey(Key.DirectionCenter, KeyEventType.KeyDown, repeatCount = 1, downTime = 3000L, hasModifiers = false),
        )

        // Even if a separate AlertDialog window leaves this background node focused (no onFocusChanged(false)),
        // a different physical press (downTime != 3000L) leaking a repeat or KeyUp must STILL be consumed.
        assertEquals(
            TvConfirmKeyDecision.CONSUME,
            guard.onPreviewKey(Key.DirectionCenter, KeyEventType.KeyDown, repeatCount = 1, downTime = 4500L, hasModifiers = false),
        )
        assertEquals(
            TvConfirmKeyDecision.CONSUME,
            guard.onPreviewKey(Key.DirectionCenter, KeyEventType.KeyUp, repeatCount = 0, downTime = 4500L, hasModifiers = false),
        )

        // Focus moves away -> guard disarms; any stray KeyUp (even same downTime) is blocked.
        guard.onFocusChanged(false)
        assertEquals(
            TvConfirmKeyDecision.CONSUME,
            guard.onPreviewKey(Key.DirectionCenter, KeyEventType.KeyUp, repeatCount = 0, downTime = 3000L, hasModifiers = false),
        )

        // Non-confirm keys (D-Pad arrows, Menu, Back) and modified keys always pass through untouched.
        for (nonConfirm in listOf(Key.DirectionDown, Key.DirectionLeft, Key.Menu, Key.Back)) {
            assertEquals(
                TvConfirmKeyDecision.PASS,
                guard.onPreviewKey(nonConfirm, KeyEventType.KeyDown, repeatCount = 2, downTime = 5000L, hasModifiers = false),
            )
            assertEquals(
                TvConfirmKeyDecision.PASS,
                guard.onPreviewKey(nonConfirm, KeyEventType.KeyUp, repeatCount = 0, downTime = 5000L, hasModifiers = false),
            )
        }
        assertEquals(
            TvConfirmKeyDecision.PASS,
            guard.onPreviewKey(Key.Enter, KeyEventType.KeyUp, repeatCount = 0, downTime = 5000L, hasModifiers = true),
        )
    }
}
