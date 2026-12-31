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

import android.os.Handler
import android.view.View

/*
 * Simple burn-in protection,
 * just pixel-shifting
 *
 * i hope this will be enough
 */
class OverlayBurnInProtection(
    private val target: View,
    private val handler: Handler,
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val offsets: Array<Pair<Int, Int>> = DEFAULT_OFFSETS,
) {
    private var index = 0
    private var running = false

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            index = (index + 1) % offsets.size
            apply()
            handler.postDelayed(this, intervalMs)
        }
    }

    fun start() {
        if (running) return
        running = true
        index = 0
        apply()
        handler.postDelayed(tick, intervalMs)
    }

    fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacks(tick)
    }

    private fun apply() {
        val (dx, dy) = offsets[index]
        target.translationX = dx.toFloat()
        target.translationY = dy.toFloat()
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 5 * 60 * 1000L

        val DEFAULT_OFFSETS: Array<Pair<Int, Int>> = arrayOf(
            Pair(0, 0),
            Pair(8, 0),
            Pair(8, 8),
            Pair(0, 8),
            Pair(-8, 8),
            Pair(-8, 0),
            Pair(-8, -8),
            Pair(0, -8),
        )
    }
}
