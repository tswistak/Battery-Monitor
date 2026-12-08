/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import codes.swistak.batterymonitor.testsupport.ComposeTestActivity
import codes.swistak.batterymonitor.testsupport.awaitCondition
import codes.swistak.batterymonitor.testsupport.composeNodes
import codes.swistak.batterymonitor.testsupport.contrast
import codes.swistak.batterymonitor.testsupport.monochromaticDarkColorScheme
import codes.swistak.batterymonitor.testsupport.runOnMain
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class BatteryCellHeroContrastInstrumentedTest {
    @Test
    fun fill_and_markings_are_visible_on_both_sides_of_the_fill_boundary() {
        ActivityScenario.launch(ComposeTestActivity::class.java).use { scenario ->
            val showTarget = mutableStateOf(false)
            lateinit var decor: View
            scenario.onActivity { activity ->
                decor = activity.window.decorView
                activity.setContent {
                    CompositionLocalProvider(
                        LocalDensity provides Density(PIXELS_PER_DP.toFloat()),
                        LocalLayoutDirection provides LayoutDirection.Ltr,
                    ) {
                        MaterialTheme(colorScheme = monochromaticDarkColorScheme) {
                            BatteryCellHero(
                                title = "Battery",
                                level = 50,
                                status = "",
                                detail = "",
                                spokenSummary = if (showTarget.value) TARGET else CHARGING,
                                onLevelClick = {},
                                modifier = Modifier.width(320.dp),
                                targetPercent = if (showTarget.value) 50 else null,
                                charging = !showTarget.value,
                            )
                        }
                    }
                }
            }

            withCellImage(decor, CHARGING) { image ->
                val empty = image.colorAt(30, 18)
                val filled = image.colorAt(30, 102)
                val separation = contrast(filled, empty)
                assertTrue("Fill against empty cell had $separation:1 contrast", separation >= 3f)
                image.assertFeature("Upper tick", Rect(5f, 29f, 12f, 31f), empty)
                image.assertFeature("Lower tick", Rect(5f, 89f, 12f, 91f), filled)
                image.assertFeature("Upper bolt", Rect(20f, 47f, 40f, 58f), empty)
                image.assertFeature("Lower bolt", Rect(20f, 62f, 40f, 73f), filled)
            }

            runOnMain { showTarget.value = true }
            withCellImage(decor, TARGET) { image ->
                val empty = image.colorAt(30, 18)
                val filled = image.colorAt(30, 102)
                image.assertFeature("Target line above fill", Rect(22f, 58.5f, 38f, 60f), empty)
                image.assertFeature("Target line over fill", Rect(22f, 60f, 38f, 61.5f), filled)
                image.assertFeature("Target ring above fill", Rect(54f, 56f, 55.5f, 57f), empty)
                image.assertFeature("Target ring over fill", Rect(54f, 63f, 55.5f, 64f), filled)
            }
        }
    }

    private fun withCellImage(decor: View, summary: String, inspect: (Bitmap) -> Unit) {
        fun cardBounds(): Rect? = composeNodes(decor).singleOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(summary)
        }?.boundsInWindow?.takeIf { it.width > 0f }

        awaitCondition({ "$summary did not render" }) { runOnMain { cardBounds() != null } }
        runOnMain {
            val card = checkNotNull(cardBounds())
            val image = Bitmap.createBitmap(
                60 * PIXELS_PER_DP,
                120 * PIXELS_PER_DP,
                Bitmap.Config.ARGB_8888,
            )
            try {
                // Crop to the non-expanded cell interior, excluding the terminal, border and inset.
                val canvas = Canvas(image)
                canvas.translate(
                    90f * PIXELS_PER_DP - card.right,
                    56f * PIXELS_PER_DP - card.center.y.roundToInt(),
                )
                decor.draw(canvas)
                inspect(image)
            } finally {
                image.recycle()
            }
        }
    }

    private fun Bitmap.colorAt(xDp: Int, yDp: Int): Color = Color(getPixel(xDp * PIXELS_PER_DP, yDp * PIXELS_PER_DP))

    private fun Bitmap.assertFeature(name: String, boundsDp: Rect, background: Color) {
        var best = 1f
        for (y in (boundsDp.top * PIXELS_PER_DP).toInt() until (boundsDp.bottom * PIXELS_PER_DP).toInt()) {
            for (x in (boundsDp.left * PIXELS_PER_DP).toInt() until (boundsDp.right * PIXELS_PER_DP).toInt()) {
                best = maxOf(best, contrast(Color(getPixel(x, y)), background))
            }
        }
        assertTrue("$name had $best:1 contrast", best >= 3f)
    }

    private companion object {
        const val PIXELS_PER_DP = 2
        const val CHARGING = "Battery charging at half capacity"
        const val TARGET = "Battery at the charging target"
    }
}
