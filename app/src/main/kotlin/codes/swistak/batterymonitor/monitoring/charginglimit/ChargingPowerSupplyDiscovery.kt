/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.monitoring.charginglimit

import codes.swistak.batterymonitor.advancedstats.oem.OemDevice
import codes.swistak.batterymonitor.advancedstats.oem.providers.GoogleBmsCharging
import codes.swistak.batterymonitor.advancedstats.oem.providers.hasPixelBattery
import codes.swistak.batterymonitor.privileged.PrivilegedAccess
import java.io.File
import java.util.concurrent.TimeoutException

internal const val CHARGING_SUPPLY_ROOT = "/sys/class/power_supply"
private const val MAX_NODES = 200
private const val MAX_SUPPLIES = 32
private const val OUTPUT_LIMIT = 240 * 1024
private const val START = "__BM_SUPPLIES_START__"
private const val EXIT = "__BM_SUPPLIES_EXIT__:"
private const val END = "__BM_SUPPLIES_END__"
private const val MAX_EXIT_CODE = 255

internal class ChargingPowerSupplyDiscovery(
    private val sony: Boolean,
    private val device: OemDevice,
    private val status: MutableMap<String, String>,
) {
    private val properties = chargingReportProperties(sony)

    private val googlePaths = if (device.hasPixelBattery()) {
        (GoogleBmsCharging.markers + GoogleBmsCharging.fields).mapTo(mutableSetOf()) { "battery/$it" }
    } else emptySet()
    private val shellGoogleEntries = mutableSetOf<String>()
    var googleReads: List<String> = emptyList()
        private set
    var googleBackend: PrivilegedAccess.Backend? = null
        private set

    private fun selectGoogle(entries: Set<String>, backend: PrivilegedAccess.Backend?) {
        if (entries.isEmpty() || !GoogleBmsCharging.recognized(device, entries)) return
        googleBackend = backend
        googleReads = GoogleBmsCharging.fields.intersect(entries).map { "battery/$it" }
    }

    private val privilegedPaths = linkedSetOf<String>()
    private var rejected = 0
    private var capped = false

    fun select(localRoot: File, command: ((String) -> PrivilegedAccess.CommandResult?)?): List<String> {
        val supplies = try {
            localRoot.list()
        } catch (_: SecurityException) {
            null
        }
        val localCapped = (supplies?.size ?: 0) > MAX_SUPPLIES
        status["power_supply/local_discovery"] = when {
            supplies == null -> "UNREADABLE [APP_FILE]"
            localCapped -> "CAPPED [APP_FILE]"
            else -> "OK [APP_FILE]"
        }
        val local = localPaths(localRoot, supplies.orEmpty().sorted().take(MAX_SUPPLIES))
        status["power_supply/privileged_discovery"] = if (command == null) {
            "NOT_REQUESTED"
        } else {
            discover(command)
        }

        val discovered = local + privilegedPaths
        val selected = discovered.sorted().take(MAX_NODES)
        googleReads = googleReads.take(MAX_NODES - selected.size)
        val selectionCapped = discovered.size > MAX_NODES
        status["power_supply/local_discovered"] = local.size.toString()
        status["power_supply/privileged_discovered"] = privilegedPaths.size.toString()
        status["power_supply/discovered"] = discovered.size.toString()
        status["power_supply/rejected"] = rejected.toString()
        status["power_supply/selected"] = selected.size.toString()
        status["power_supply/discovery_capped"] = capped.toString()
        status["power_supply/selection_capped"] = selectionCapped.toString()
        status["power_supply/capped"] = (localCapped || capped || selectionCapped).toString()
        status["power_supply/selection"] = "selected=${selected.size}, capped=$selectionCapped"
        return selected
    }

    private fun localPaths(root: File, supplies: List<String>): Set<String> = buildSet {
        if ("battery" in supplies && googlePaths.isNotEmpty()) {
            val entries = googlePaths.filter { File(root, it).isFile }.mapTo(mutableSetOf()) { it.substringAfter('/') }
            selectGoogle(entries, null)
        }
        for (supply in supplies) {
            for (property in properties) {
                val path = "$supply/$property"
                if (isReviewedChargingReportNode(path, sony, device) && File(root, path).isFile) add(path)
            }
        }
    }

    private fun discover(command: (String) -> PrivilegedAccess.CommandResult?): String {
        val result = try {
            if (Thread.currentThread().isInterrupted) null else command(findCommand())
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: TimeoutException) {
            status["power_supply/privileged_failure"] = "TIMEOUT"
            null
        }
        val backend = result?.backend?.name ?: "PRIVILEGED_SHELL"
        val outcome = when {
            Thread.currentThread().isInterrupted -> failure("INTERRUPTED")
            result == null -> failure(status["power_supply/privileged_failure"] ?: "COMMAND_FAILED")
            else -> parse(result.output)
        }
        if (outcome == "OK" && result != null) selectGoogle(shellGoogleEntries, result.backend)
        return "$outcome [$backend]"
    }

    private fun findCommand(): String {
        val names = (properties.map { "-name '$it'" } + googlePaths.map { "-path '$CHARGING_SUPPLY_ROOT/$it'" })
            .joinToString(" -o ")
        return $$"""
            printf '$$START\n'
            {
                find -L $$CHARGING_SUPPLY_ROOT -mindepth 2 -maxdepth 2 -type f \( $$names \) 2>/dev/null
                printf '\n$$EXIT%s\n' "$?"
            } | head -c $$OUTPUT_LIMIT
            printf '\n$$END'
        """.trimIndent()
    }

    private fun parse(output: String): String {
        if (!output.startsWith("$START\n") || !output.endsWith("\n$END")) return failure("INCOMPLETE_OUTPUT")
        val body = output.removePrefix("$START\n").removeSuffix("\n$END")
        val exit = body.substringAfterLast("\n$EXIT", "").takeIf { it.endsWith('\n') }
            ?.dropLast(1)?.toIntOrNull()?.takeIf { it in 0..MAX_EXIT_CODE }
        val truncated = exit == null && body.toByteArray().size >= OUTPUT_LIMIT
        status["power_supply/truncated"] = truncated.toString()
        if (exit != null) status["power_supply/privileged_exit_code"] = exit.toString()

        when {
            exit != null -> acceptLines(body.substringBeforeLast("\n$EXIT"))
            truncated -> acceptLines(body.substringBeforeLast('\n', ""))
        }
        return when {
            truncated -> failure("TRUNCATED")
            exit == null -> failure("INCOMPLETE_OUTPUT")
            exit != 0 -> failure("NONZERO_EXIT")
            else -> "OK"
        }
    }

    private fun acceptLines(text: String) {
        val prefix = "$CHARGING_SUPPLY_ROOT/"
        text.splitToSequence('\n').filter { it.isNotEmpty() }.forEach { path ->
            val relative = path.removePrefix(prefix)
            when {
                relative != path && relative in googlePaths -> shellGoogleEntries.add(
                    relative.substringAfter('/'),
                )

                relative == path || !isReviewedChargingReportNode(relative, sony, device) -> rejected++

                relative in privilegedPaths -> Unit

                privilegedPaths.size < MAX_NODES -> privilegedPaths.add(relative)

                else -> capped = true
            }
        }
    }

    private fun failure(reason: String): String {
        status["power_supply/privileged_failure"] = reason
        return if (privilegedPaths.isEmpty()) "FAILED" else "PARTIAL"
    }
}
