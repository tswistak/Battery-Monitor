/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
    GNU General Public License for more details.
*/
package codes.swistak.batterymonitor.monitoring

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.Log
import android.view.View

/** Draws the notification's top/bottom/chip lines centered on the AOD. */
class AodTextView(context: Context) : View(context) {
    var topLine: String = ""
    var bottomLine: String = ""
    var chipText: String = ""
    var textColor: Int = Color.WHITE
    var textSizeSp: Float = DEFAULT_TEXT_SIZE_SP

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        Log.d(
            "BatteryManagerAOD",
            "onDraw w=${width} h=${height} top='$topLine' bottom='$bottomLine' chip='$chipText' " +
                "color=${Integer.toHexString(textColor)} size=$textSizeSp"
        )

        val density = resources.displayMetrics.scaledDensity
        val cx = width / HALF
        val cy = height / HALF
        val gap = LINE_GAP_DP * density

        paint.color = textColor
        paint.textSize = textSizeSp * density
        val fmTitle = paint.fontMetrics
        val lineHeight = fmTitle.descent - fmTitle.ascent

        // Vertical stack: top line, bottom line, chip - centered as a group.
        var y = cy - (lineHeight * STACK_OFFSET_LINES)
        y += lineHeight + gap
        y += lineHeight * BOTTOM_TEXT_SCALE + gap

        if (topLine.isNotEmpty()) {
            canvas.drawText(topLine, cx, y, paint)
            y += lineHeight + gap
        }

        paint.textSize = textSizeSp * BOTTOM_TEXT_SCALE * density
        paint.alpha = BOTTOM_TEXT_ALPHA
        if (bottomLine.isNotEmpty()) {
            canvas.drawText(bottomLine, cx, y, paint)
            y += lineHeight * BOTTOM_TEXT_SCALE + gap
        }

        paint.alpha = CHIP_TEXT_ALPHA
        paint.textSize = textSizeSp * CHIP_TEXT_SCALE * density
        if (chipText.isNotEmpty()) {
            canvas.drawText(chipText, cx, y, paint)
        }
        paint.alpha = FULL_ALPHA
    }

    private companion object {
        const val HALF = 2f
        const val STACK_OFFSET_LINES = 1.5f
        const val LINE_GAP_DP = 8f
        const val BOTTOM_TEXT_SCALE = 0.6f
        const val CHIP_TEXT_SCALE = 0.5f
        const val BOTTOM_TEXT_ALPHA = 220
        const val CHIP_TEXT_ALPHA = 170
        const val FULL_ALPHA = 255
        const val DEFAULT_TEXT_SIZE_SP = 32f
    }
}
