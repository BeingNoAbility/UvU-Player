package io.github.beingnoability.uvuplayer.ui.theme

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.text.input.VisualTransformation
import io.github.beingnoability.uvuplayer.platform.computeTvNormalizedDensityDpi
import io.github.beingnoability.uvuplayer.ui.components.UvUFormChoiceOption
import io.github.beingnoability.uvuplayer.ui.components.UvUFormField
import io.github.beingnoability.uvuplayer.ui.components.UvUFormFieldVisibility
import io.github.beingnoability.uvuplayer.ui.components.isVisibleFor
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
}
