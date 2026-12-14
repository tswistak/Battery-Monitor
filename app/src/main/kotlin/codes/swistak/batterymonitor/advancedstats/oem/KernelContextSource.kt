/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.
*/
package codes.swistak.batterymonitor.advancedstats.oem

internal object KernelContextSource : OemDataSource {
    override val id = "diagnostics.kernel"
    private const val WAKE = "/sys/class/wakeup"
    private const val SUSPEND = "/sys/power/suspend_stats"
    private val wakeId = Regex("""wakeup[0-9]{1,6}""")
    private val wake = listOf(
        "name", "active_count", "event_count", "wakeup_count", "expire_count",
        "active_time_ms", "total_time_ms", "max_time_ms", "last_change_ms",
    )
    private val suspendFields = listOf(
        "success", "fail", "failed_freeze", "failed_prepare", "failed_suspend",
        "failed_suspend_late", "failed_suspend_noirq", "failed_resume", "failed_resume_early",
        "failed_resume_noirq", "last_failed_dev", "last_failed_errno", "last_failed_step",
    )
    private val knownNames = setOf(
        "alarmtimer", "PowerManagerService.WakeLocks", "PowerManagerService.Display",
        "eventpoll", "rtc0", "rtc1", "battery", "charger", "usb", "wlan", "unknown",
    )
    private val steps = setOf(
        "freeze", "prepare", "suspend", "suspend_late", "suspend_noirq",
        "resume", "resume_early", "resume_noirq", "unknown",
    )

    override fun matches(device: OemDevice) = true

    override fun collect(access: OemReadAccess): List<OemRaw> {
        val fields = access.entries(SUSPEND).toSet()
        val sources = access.entries(WAKE).filter(wakeId::matches).distinct()
            .sortedBy { it.removePrefix("wakeup").toInt() }.take(4)
        val paths = suspendFields.filter { it in fields }.map { "$SUSPEND/$it" } +
            sources.flatMap { name -> wake.map { "$WAKE/$name/$it" } }
        return access.files(paths).map(::sanitizeContext)
    }

    private fun sanitizeContext(raw: OemRaw): OemRaw {
        val field = raw.path.substringAfterLast('/')
        if (raw.availability != OemAvailability.SUCCESS) return raw.copy(value = null)
        val value = raw.value?.trim().orEmpty()
        return when (field) {
            "name", "last_failed_dev" -> if (value in knownNames) raw else raw.copy(
                value = null,
                sensitivity = OemSensitivity.IDENTIFIER,
                availability = OemAvailability.EXCLUDED,
            )

            else -> checkedValue(raw, field, value)
        }
    }

    private fun checkedValue(raw: OemRaw, field: String, value: String): OemRaw {
        val valid = when (field) {
            "last_failed_step" -> value in steps
            "last_failed_errno" -> value.toIntOrNull()?.let { it in -4095..0 } == true
            else -> value.toLongOrNull()?.let { it >= 0 } == true
        }
        return if (valid) raw else raw.copy(value = null, availability = OemAvailability.MALFORMED)
    }

    override fun interpret(raw: List<OemRaw>) = emptyList<OemMeasurement>()
}
