package codes.swistak.batterymonitor.analysis

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import codes.swistak.batterymonitor.R

internal const val PROFILE_UID_RANGE = 100_000

internal val localProfile: Int get() = Process.myUid() / PROFILE_UID_RANGE

internal fun appLabel(context: Context, packageName: String, userId: Int): String {
    if (userId != localProfile) return context.getString(R.string.analysis_profile, packageName, userId)
    return try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        packageName
    } catch (_: SecurityException) {
        packageName
    }
}

internal data class UsageRow(
    val uid: Int?,
    val userId: Int,
    val packages: List<String>,
    val intervals: List<AppInterval>,
    val duration: Long?,
    val deviceDrain: Double?,
    val power: UidPower?,
) {
    val foregroundPackage: String? = intervals.map { it.packageName }.distinct().singleOrNull()
    val key: String get() = uid?.toString() ?: "$userId:${packages.single()}"
}

internal data class NamedUsage(val row: UsageRow, val name: String)

internal fun resolveApps(context: Context, intervals: List<AppInterval>, energy: EnergyReport?, screen: ScreenReport) =
    usageRows(intervals, energy?.uids.orEmpty(), foregroundDrain(intervals, screen.segments)) { uid ->
        if (uid / PROFILE_UID_RANGE != localProfile) emptyList()
        else try {
            context.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        }
    }.map { row ->
        val label = row.packages.firstOrNull()?.let { appLabel(context, it, row.userId) }
        val remaining = row.packages.size - 1
        val title = when {
            label == null -> "UID ${row.uid}"
            remaining > 0 -> "$label +$remaining · UID ${row.uid}"
            else -> label
        }
        NamedUsage(row, title)
    }

// Count only unambiguous portions of the device drain. Concurrent windows can both
// accumulate screen time, but the same loss must never be assigned to both.
internal fun foregroundDrain(intervals: List<AppInterval>, segments: List<ScreenSegment>): Map<AppInterval, Double> {
    if (intervals.isEmpty() || segments.isEmpty()) return emptyMap()
    val discharge = segments.filter { it.on && !it.plugged && it.measured }
    val events = intervals.flatMap { listOf(it.start to it, it.end to it) }.sortedBy { it.first }
    val active = mutableSetOf<AppInterval>()
    val estimates = mutableMapOf<AppInterval, Double>()
    var index = 0
    var previous = events.first().first
    for ((time, app) in events) {
        if (time > previous && active.size == 1) {
            val only = active.first()
            while (index < discharge.size && discharge[index].end <= previous) index++
            var i = index
            while (i < discharge.size && discharge[i].start < time) {
                val segment = discharge[i++]
                val overlap = minOf(time, segment.end) - maxOf(previous, segment.start)
                if (overlap > 0) {
                    estimates[only] = estimates.getOrDefault(only, 0.0) +
                        segment.drain * overlap / (segment.end - segment.start)
                }
            }
        }
        if (time == app.start) active.add(app) else active.remove(app)
        previous = time
    }
    return estimates
}

internal fun usageRows(
    intervals: List<AppInterval>,
    power: Map<Int, UidPower>,
    drain: Map<AppInterval, Double> = emptyMap(),
    packagesForUid: (Int) -> List<String>,
): List<UsageRow> {
    val groups = intervals.groupBy { it.uid?.toString() ?: "${it.userId}:${it.packageName}" }
    val keys = groups.keys + power.keys.map(Int::toString)
    return keys.mapNotNull { key ->
        val uid = key.toIntOrNull()
        val periods = groups[key].orEmpty().sortedBy { it.start }
        val value = uid?.let(power::get)
        if (periods.isEmpty() && (value == null || value.totalMah <= 0)) return@mapNotNull null
        val active = periods.map { it.packageName }
        val associated = if (value != null) packagesForUid(uid) else emptyList()
        val names = (active + associated).distinct()
        val profile = periods.firstOrNull()?.userId ?: (requireNotNull(uid) / PROFILE_UID_RANGE)
        var end = 0L
        val duration = periods.sumOf {
            val elapsed = (it.end - maxOf(it.start, end)).coerceAtLeast(0)
            end = maxOf(end, it.end)
            elapsed
        }
        UsageRow(
            uid,
            profile,
            names,
            periods,
            duration.takeIf { periods.isNotEmpty() },
            periods.asSequence().mapNotNull(drain::get).reduceOrNull(Double::plus),
            value,
        )
    }
}
