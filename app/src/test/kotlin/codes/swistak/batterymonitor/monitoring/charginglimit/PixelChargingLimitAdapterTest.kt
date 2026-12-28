package codes.swistak.batterymonitor.monitoring.charginglimit

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import codes.swistak.batterymonitor.monitoring.charginglimit.PixelChargingLimitAdapter.HardwareSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PixelChargingLimitAdapterTest {
    private val pixel = DeviceProfile("Google", "Pixel 7a", "lynx", 37)
    private val context = BatteryContext()
    private val battery = AndroidBatteryChargingStateReader(context)
    private val denied = ReadResult.Failed(ReadFailureReason.ACCESS_DENIED, ReadSource.CONTENT_RESOLVER)
    private val hardware = ChargingLimitEvidence(
        ChargingLimitEvidenceKind.HARDWARE_STATE,
        setOf(ReadSource.SYSTEM_API),
    )
    private val combined = ChargingLimitEvidence(
        ChargingLimitEvidenceKind.SETTING_AND_HARDWARE,
        setOf(ReadSource.SYSTEM_API, ReadSource.PRIVILEGED_SHELL),
    )

    private data class Sample(val plugged: Boolean, val level: Int, val profile: Int, val signal: HardwareSignal)

    private val unplugged69 = Sample(false, 69, 1, HardwareSignal.IGNORED_UNPLUGGED)
    private val unplugged20 = Sample(false, 20, 1, HardwareSignal.IGNORED_UNPLUGGED)
    private val longLife = Sample(true, 80, 4, HardwareSignal.LONG_LIFE)
    private val adaptive = Sample(true, 80, 5, HardwareSignal.ADAPTIVE)
    private val normal = Sample(true, 80, 1, HardwareSignal.NORMAL)
    private val config = ChargingLimitEvidence(
        ChargingLimitEvidenceKind.CONFIG_SETTING,
        setOf(ReadSource.PRIVILEGED_SHELL),
    )
    private val disabled = ChargingLimitState.NoFixedLimit(NoFixedLimitKind.DISABLED, config)

    // Both settings failed in P2 and P4. The failure category is simulated.
    private val failed = ReadResult.Failed(ReadFailureReason.EXCEPTION, ReadSource.CONTENT_RESOLVER)
    private val unavailable = ChargingLimitState.Unavailable(
        ChargingLimitUnavailableReason.READ_FAILED,
        "pixel",
        failed.reason.name,
    )

    @Test
    fun `P1_1 disabled`() = verify(unplugged69, shell("0"), shell("0"), disabled)

    @Test
    fun `P1_2 fixed`() = verify(unplugged69, shell("1"), shell("0"), ChargingLimitState.Fixed(80, 80, config))

    @Test
    fun `P1_3 adaptive`() =
        verify(unplugged69, shell("0"), shell("1"), ChargingLimitState.NoFixedLimit(NoFixedLimitKind.ADAPTIVE, config))

    @Test
    fun `P2_1 disabled`() = verify(unplugged20, failed, failed, unavailable)

    @Test
    fun `P2_2 fixed`() = verify(unplugged20, failed, failed, unavailable)

    @Test
    fun `P2_3 adaptive`() = verify(unplugged20, failed, failed, unavailable)

    @Test
    fun `P3_1 fixed`() = verify(longLife, shell("1"), shell("0"), ChargingLimitState.Fixed(80, 80, combined))

    @Test
    fun `P3_2 adaptive`() =
        verify(adaptive, shell("0"), shell("1"), ChargingLimitState.NoFixedLimit(NoFixedLimitKind.ADAPTIVE, combined))

    @Test
    fun `P3_3 disabled`() = verify(normal, shell("0"), shell("0"), disabled)

    @Test
    fun `P4_1 fixed`() = verify(longLife, failed, failed, ChargingLimitState.Fixed(80, 80, hardware))

    @Test
    fun `P4_2 adaptive`() =
        verify(adaptive, failed, failed, ChargingLimitState.NoFixedLimit(NoFixedLimitKind.ADAPTIVE, hardware))

    @Test
    fun `P4_3 disabled`() = verify(normal, failed, failed, unavailable)

    private fun verify(
        sample: Sample,
        mode: ReadResult<String>,
        adaptiveSetting: ReadResult<String>,
        expected: ChargingLimitState,
    ) {
        context.broadcast(sample.plugged, sample.profile, sample.level)
        assertEquals(sample.signal, signal())
        assertEquals(expected, detect(mode, adaptiveSetting))
    }

    @Test
    fun `sticky battery API alone supports long life and adaptive only when plugged`() {
        for (code in listOf(4, 5, 1, 0, 99)) {
            context.broadcast(plugged = false, chargingStatus = code)
            assertFalse(signal().considered)
            assertUnavailable(ChargingLimitUnavailableReason.READ_FAILED, detect())

            context.broadcast(plugged = true, chargingStatus = code)
            assertEquals(ReadResult.Value(BatteryChargingSnapshot(true, code), ReadSource.SYSTEM_API), battery.read())
            when (code) {
                4 -> assertEquals(ChargingLimitState.Fixed(80, evidence = hardware), detect())
                5 -> assertEquals(ChargingLimitState.NoFixedLimit(NoFixedLimitKind.ADAPTIVE, hardware), detect())
                else -> assertUnavailable(ChargingLimitUnavailableReason.READ_FAILED, detect())
            }
        }
        assertEquals(HardwareSignal.UNKNOWN, signal())
    }

    @Test
    fun `missing hardware permits settings only detection and conflicts stay unavailable`() {
        assertEquals(HardwareSignal.UNAVAILABLE, signal())
        val fixed = detect(shell("1"), shell("0")) as ChargingLimitState.Fixed
        assertEquals(80, fixed.effectivePercent)
        assertEquals(ChargingLimitEvidenceKind.CONFIG_SETTING, fixed.evidence.kind)

        context.broadcast(plugged = true, chargingStatus = 4)
        assertUnavailable(ChargingLimitUnavailableReason.CONFLICTING_SIGNALS, detect(shell("0"), shell("0")))
        context.broadcast(plugged = true, chargingStatus = 5)
        assertUnavailable(ChargingLimitUnavailableReason.CONFLICTING_SIGNALS, detect(shell("1"), shell("0")))
        context.broadcast(plugged = true, chargingStatus = 1)
        assertUnavailable(ChargingLimitUnavailableReason.READ_FAILED, detect(shell("0"), denied))
    }

    @Test
    @Config(sdk = [26])
    fun `older Android has no charging state evidence even when plugged`() {
        context.broadcast(plugged = true, chargingStatus = 4)
        assertEquals(HardwareSignal.UNAVAILABLE, signal())
        assertUnavailable(ChargingLimitUnavailableReason.READ_FAILED, detect())
    }

    @Test
    fun `owner refresh drops stale hardware on unplug and immediately honors privileged access changes`() {
        var clock = 0L
        var access = false
        var shellAvailable = true
        val commands = mutableListOf<String>()
        val provider = DeviceChargingLimitProvider(
            context,
            privilegedAccessEnabled = { access },
            privilegedCommand = { command ->
                commands += command
                when {
                    !shellAvailable -> null
                    command == "settings get secure charge_optimization_mode" -> "1"
                    command == "settings get secure adaptive_charging_enabled" -> "0"
                    else -> null
                }
            },
            profile = pixel,
            elapsedRealtime = { clock },
        )
        context.broadcast(plugged = true, chargingStatus = 4)
        assertEquals(ChargingLimitState.Fixed(80, evidence = hardware), provider.readState())
        context.broadcast(plugged = false, chargingStatus = 4)
        clock += CHARGING_LIMIT_CACHE_MS
        assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, provider.readState())
        assertTrue(commands.isEmpty())

        access = true
        val configured = provider.readState() as ChargingLimitState.Fixed
        assertEquals(ChargingLimitEvidenceKind.CONFIG_SETTING, configured.evidence.kind)
        assertTrue(commands.isNotEmpty())
        shellAvailable = false
        clock += CHARGING_LIMIT_CACHE_MS
        assertUnavailable(ChargingLimitUnavailableReason.READ_FAILED, provider.readState())
        shellAvailable = true
        clock += CHARGING_LIMIT_CACHE_MS
        assertEquals(ResolvedTarget(80, TargetSource.DEVICE), resolveDetectedChargingTarget(provider.readState()))
        commands.clear()
        access = false
        assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, provider.readState())

        context.broadcast(plugged = true, chargingStatus = 5)
        clock += CHARGING_LIMIT_CACHE_MS
        assertEquals(ChargingLimitState.NoFixedLimit(NoFixedLimitKind.ADAPTIVE, hardware), provider.readState())
        context.broadcast(plugged = true, chargingStatus = 1)
        clock += CHARGING_LIMIT_CACHE_MS
        assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, provider.readState())
        assertTrue(commands.isEmpty())
    }

    private fun signal() = PixelChargingLimitAdapter.hardwareSignal(battery.read())

    private fun shell(value: String) = ReadResult.Value(value, ReadSource.PRIVILEGED_SHELL)

    private fun detect(mode: ReadResult<String> = denied, adaptive: ReadResult<String> = denied) =
        ChargingLimitDetector(
            pixel,
            settings = { namespace, key ->
                check(namespace == SettingNamespace.SECURE)
                when (key) {
                    "charge_optimization_mode" -> mode
                    "adaptive_charging_enabled" -> adaptive
                    else -> error("Unexpected production setting")
                }
            },
            battery = battery,
            powerSupply = { ReadResult.Absent(ReadSource.APP_FILE) },
            adapters = DEFAULT_CHARGING_LIMIT_ADAPTERS,
        ).readState()

    private fun assertUnavailable(reason: ChargingLimitUnavailableReason, state: ChargingLimitState) {
        assertEquals(reason, (state as ChargingLimitState.Unavailable).reason)
    }
}

internal class BatteryContext : ContextWrapper(RuntimeEnvironment.getApplication()) {
    private var sticky: Intent? = null
    var reads = 0
        private set

    override fun getApplicationContext(): Context = this

    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
        check(receiver == null && filter.hasAction(Intent.ACTION_BATTERY_CHANGED))
        reads++
        return sticky
    }

    fun broadcast(
        plugged: Boolean,
        chargingStatus: Int,
        level: Int = 80,
        status: Int = if (plugged) {
            BatteryManager.BATTERY_STATUS_CHARGING
        } else {
            BatteryManager.BATTERY_STATUS_DISCHARGING
        },
    ) {
        sticky = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_LEVEL, level)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_PLUGGED, if (plugged) BatteryManager.BATTERY_PLUGGED_AC else 0)
            putExtra(BatteryManager.EXTRA_STATUS, status)
            putExtra(BatteryManager.EXTRA_CHARGING_STATUS, chargingStatus)
        }
    }
}
