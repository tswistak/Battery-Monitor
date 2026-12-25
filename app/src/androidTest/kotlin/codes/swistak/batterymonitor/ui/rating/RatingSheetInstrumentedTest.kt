/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.rating

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.view.inspector.WindowInspectorCompat
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.testsupport.ComposeTestActivity
import codes.swistak.batterymonitor.testsupport.awaitCondition
import codes.swistak.batterymonitor.testsupport.clickSemantics
import codes.swistak.batterymonitor.testsupport.composeNodes
import codes.swistak.batterymonitor.testsupport.composeWindowNodes
import codes.swistak.batterymonitor.testsupport.runOnMain
import codes.swistak.batterymonitor.ui.theme.BatterySpacing
import codes.swistak.batterymonitor.ui.theme.BatteryTheme
import codes.swistak.batterymonitor.ui.theme.Brightness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.Locale

class RatingSheetInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var activity: ComposeTestActivity
    private var presentations = 0
    private var visits = 0
    private var declines = 0
    private var closes = 0

    @Test
    fun launch_failure_stays_visible_and_rapid_retry_only_opens_once() = withSheet(failFirst = true) {
        runOnMain { label(R.string.rating_action).clickSemantics() }
        awaitCondition({ "The error must appear inside the sheet" }) {
            runOnMain {
                val error = focusedNodes().text(activity.getString(R.string.rating_open_failed))
                error != null && error.boundsInWindow.height > 0 &&
                    error.config.contains(SemanticsProperties.LiveRegion)
            }
        }
        runOnMain {
            assertEquals(1, visits)
            assertEquals(0, closes)
            val retry = label(R.string.rating_action)
            repeat(2) { retry.clickSemantics() }
            assertEquals(2, visits)
            assertEquals(0, declines)
        }
    }

    @Test
    fun explicit_decline_is_immediate_and_cannot_be_overwritten_while_hiding() = withSheet {
        runOnMain {
            val rate = label(R.string.rating_action)
            label(R.string.rating_dismiss).clickSemantics()
            assertEquals(1, declines)
            rate.clickSemantics()
            assertEquals(0, visits)
        }
    }

    @Test
    fun system_back_closes_only_the_sheet() = passiveDismissal {
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    }

    @Test
    fun activating_the_scrim_is_passive() = passiveDismissal {
        runOnMain {
            focusedNodes().single {
                it.config.contains(SemanticsActions.OnClick) &&
                    it.config.contains(SemanticsProperties.ContentDescription) &&
                    !it.config.contains(SemanticsActions.Dismiss)
            }.clickSemantics()
        }
    }

    @SuppressLint("RestrictedApi")
    @Test
    fun swiping_down_from_the_drag_handle_is_passive() = passiveDismissal {
        val window = runOnMain {
            WindowInspectorCompat.getGlobalWindowViews().single { it.isShown && it.hasWindowFocus() }
        }
        fun handle() = runOnMain {
            focusedNodes().single { it.config.contains(SemanticsActions.Dismiss) }.boundsInWindow.center
        }
        // Material enables dragging once the sheet finishes expanding.
        var start = handle()
        var stableSince = SystemClock.uptimeMillis()
        awaitCondition({ "Waiting for the drag handle to stop moving" }) {
            val current = handle()
            if (start != current) {
                start = current
                stableSince = SystemClock.uptimeMillis()
            }
            SystemClock.uptimeMillis() - stableSince >= 100
        }
        val down = SystemClock.uptimeMillis()
        fun touch(action: Int, fraction: Float) = runOnMain {
            val y = start.y + (window.height - start.y - 1f) * fraction
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, start.x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                window.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
        touch(MotionEvent.ACTION_DOWN, 0f)
        for (step in 1..8) {
            SystemClock.sleep(16)
            touch(MotionEvent.ACTION_MOVE, step / 8f)
        }
        touch(MotionEvent.ACTION_UP, 1f)
    }

    private fun passiveDismissal(action: () -> Unit) {
        withSheet(action = action)
        assertEquals(0, visits)
        assertEquals(0, declines)
    }

    private fun focusedNodes() = composeWindowNodes { it.isShown && it.hasWindowFocus() }

    private fun label(id: Int) = requireNotNull(focusedNodes().text(activity.getString(id)))

    private fun List<SemanticsNode>.text(label: String) = singleOrNull {
        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
    }

    private fun withSheet(failFirst: Boolean = false, action: () -> Unit) {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
            val showing = mutableStateOf(true)
            scenario.onActivity { host ->
                activity = host
                host.setContent {
                    BatteryTheme {
                        if (showing.value) RatingSheet(
                            onPresent = { presentations++ },
                            onDismiss = {
                                closes++
                                showing.value = false
                            },
                            onDecline = { declines++ },
                            onRate = {
                                visits++
                                !failFirst || visits > 1
                            },
                        )
                    }
                }
            }
            awaitCondition({ "Waiting for the rating sheet to own focus" }) {
                runOnMain {
                    presentations > 0 && focusedNodes().text(activity.getString(R.string.rating_action)) != null
                }
            }
            runOnMain {
                assertEquals(0, visits)
                assertEquals(0, declines)
                assertTrue(focusedNodes().any { it.config.contains(SemanticsProperties.PaneTitle) })
            }
            action()
            awaitCondition({ "The original activity should regain focus after dismissal" }) {
                runOnMain { closes > 0 && activity.hasWindowFocus() }
            }
            runOnMain {
                assertEquals(1, presentations)
                assertEquals(1, closes)
            }
        }
    }

    @Test
    fun localized_actions_are_readable_and_reachable_at_large_text_sizes() {
        checkLayout("pl", Brightness.Dark, width = 280, height = 480)
        checkLayout("en", Brightness.Light, width = 640, height = 260)
    }

    private fun checkLayout(language: String, brightness: Brightness, width: Int, height: Int) {
        ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
            scenario.onActivity { activity = it }
            val root = runOnMain { activity.window.decorView }
            awaitCondition({ "Waiting for the test window" }) {
                runOnMain { root.width > 0 && root.height > 0 }
            }
            val configuration = Configuration(activity.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(language))
                fontScale = 2f
            }
            val resources = activity.createConfigurationContext(configuration).resources
            val density = runOnMain {
                Density(minOf(root.width.toFloat() / width, root.height.toFloat() / height), configuration.fontScale)
            }
            scenario.onActivity {
                it.setContent {
                    CompositionLocalProvider(
                        LocalConfiguration provides configuration,
                        LocalResources provides resources,
                        LocalDensity provides density,
                    ) {
                        BatteryTheme(brightness = brightness) {
                            RatingSheetContent(
                                onRate = {},
                                onDecline = {},
                                modifier = Modifier.size(width.dp, height.dp),
                            )
                        }
                    }
                }
            }
            fun node(label: Int) = composeNodes(root).text(resources.getString(label))
            awaitCondition({ "Waiting for localized content" }) {
                runOnMain { node(R.string.rating_title) != null }
            }
            runOnMain {
                assertTrue(requireNotNull(node(R.string.rating_title)).config.contains(SemanticsProperties.Heading))
                assertTrue(node(R.string.rating_description) != null)
                val scroll = composeNodes(root).single { it.config.contains(SemanticsActions.ScrollBy) }
                assertTrue(scroll.config[SemanticsActions.ScrollBy].action?.invoke(0f, 100_000f) == true)
            }
            val minSize = with(density) { BatterySpacing.touch.roundToPx() }
            awaitCondition({ "Both actions must be reachable at large font scale" }) {
                runOnMain {
                    listOf(R.string.rating_action, R.string.rating_dismiss).all { id ->
                        val bounds = requireNotNull(node(id)).boundsInRoot
                        bounds.height >= minSize && bounds.width >= minSize
                    }
                }
            }
            runOnMain {
                val rate = requireNotNull(node(R.string.rating_action)).buttonBounds()
                val decline = requireNotNull(node(R.string.rating_dismiss)).buttonBounds()
                assertTrue(rate.bottom <= decline.top)
            }
        }
    }

    private fun SemanticsNode.buttonBounds(): Rect {
        assertEquals(Role.Button, config.getOrNull(SemanticsProperties.Role))
        assertTrue(config.contains(SemanticsActions.OnClick))
        return boundsInRoot
    }
}
