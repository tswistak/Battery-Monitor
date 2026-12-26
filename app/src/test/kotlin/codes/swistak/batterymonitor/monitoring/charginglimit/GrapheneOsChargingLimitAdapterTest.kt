package codes.swistak.batterymonitor.monitoring.charginglimit

import android.app.Application
import android.content.ContentResolver
import android.os.BatteryManager.BATTERY_STATUS_CHARGING
import android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class GrapheneOsChargingLimitAdapterTest {
    private val pixel = DeviceProfile("Google", "Pixel 9 Pro XL", "komodo", 37, hasGrapheneOsSystemPackage = true)
    private val context = BatteryContext()
    private val denied = ReadResult.Failed(ReadFailureReason.ACCESS_DENIED, ReadSource.CONTENT_RESOLVER)
    private val unavailable = ChargingLimitState.Unavailable(
        ChargingLimitUnavailableReason.READ_FAILED,
        "grapheneos",
        "ACCESS_DENIED",
    )
    private val hardwareLimit = ChargingLimitState.Fixed(
        80,
        evidence = ChargingLimitEvidence(ChargingLimitEvidenceKind.HARDWARE_STATE, setOf(ReadSource.SYSTEM_API)),
    )

    @Test
    fun `Pixel 9 Pro XL reports long life at eighty while plugged in and not charging`() {
        context.broadcast(plugged = true, chargingStatus = 4, level = 80, status = BATTERY_STATUS_NOT_CHARGING)
        val state = detect()
        assertEquals(hardwareLimit, state)
        assertEquals(ResolvedTarget(80, TargetSource.DEVICE), resolveDetectedChargingTarget(state))
        assertEquals(1, context.reads)

        context.broadcast(plugged = true, chargingStatus = 1, level = 80, status = BATTERY_STATUS_CHARGING)
        assertEquals(unavailable, detect())
    }

    @Test
    fun `long life also works below the limit while actively charging`() {
        context.broadcast(plugged = true, chargingStatus = 4, level = 45, status = BATTERY_STATUS_CHARGING)
        assertEquals(hardwareLimit, detect())
        assertEquals(hardwareLimit, detect(ReadResult.Failed(ReadFailureReason.COMMAND_FAILED)))
    }

    @Test
    fun `missing unknown normal adaptive and unplugged signals preserve the setting failure`() {
        assertEquals(unavailable, detect())
        for (code in listOf(0, 99, 1, 5)) {
            context.broadcast(plugged = true, chargingStatus = code)
            assertEquals("charging_status=$code", unavailable, detect())
        }
        context.broadcast(plugged = false, chargingStatus = 4)
        assertEquals(unavailable, detect())
        assertEquals(
            unavailable.copy(detail = "COMMAND_FAILED"),
            detect(ReadResult.Failed(ReadFailureReason.COMMAND_FAILED, ReadSource.PRIVILEGED_SHELL)),
        )
    }

    @Test
    fun `non Google devices and emulators skip hardware reads`() {
        context.broadcast(plugged = true, chargingStatus = 4)
        assertEquals(unavailable, detect(profile = pixel.copy(manufacturer = "Other")))
        assertEquals(unavailable, detect(profile = pixel.copy(model = "sdk_gphone16k_arm64", device = "emu64a")))
        assertEquals(0, context.reads)
    }

    @Test
    fun `only failed setting reads can consult the battery`() {
        context.broadcast(plugged = true, chargingStatus = 4)
        val source = ReadSource.CONTENT_RESOLVER
        val config = ChargingLimitEvidence(ChargingLimitEvidenceKind.CONFIG_SETTING, setOf(source))
        val disabled = ChargingLimitState.NoFixedLimit(NoFixedLimitKind.DISABLED, config)
        assertEquals(ChargingLimitState.Fixed(80, evidence = config), detect(ReadResult.Value("1", source)))
        assertEquals(disabled, detect(ReadResult.Value("0", source)))
        assertEquals(disabled, detect(ReadResult.Absent(source)))
        assertEquals(
            ChargingLimitState.Unavailable(ChargingLimitUnavailableReason.UNKNOWN_VALUE, "grapheneos", "2"),
            detect(ReadResult.Value("2", source)),
        )
        assertEquals(0, context.reads)
    }

    @Test
    @Config(shadows = [RestrictedGlobalSettings::class])
    fun `provider refreshes hardware after cache expiry and immediately switches on access changes`() {
        var clock = 0L
        var privileged = false
        val commands = mutableListOf<String>()
        val provider = DeviceChargingLimitProvider(
            context,
            privilegedAccessEnabled = { privileged },
            privilegedCommand = { command ->
                commands += command
                "0"
            },
            profile = pixel,
            elapsedRealtime = { clock },
        )
        context.broadcast(plugged = false, chargingStatus = 1)
        assertEquals(unavailable, provider.readState())
        context.broadcast(plugged = true, chargingStatus = 4)
        clock += CHARGING_LIMIT_CACHE_MS
        assertEquals(hardwareLimit, provider.readState())
        context.broadcast(plugged = true, chargingStatus = 1)
        clock += CHARGING_LIMIT_CACHE_MS
        assertEquals(unavailable, provider.readState())
        context.broadcast(plugged = false, chargingStatus = 4)
        clock += CHARGING_LIMIT_CACHE_MS
        assertEquals(unavailable, provider.readState())

        context.broadcast(plugged = true, chargingStatus = 4)
        clock += CHARGING_LIMIT_CACHE_MS
        assertEquals(hardwareLimit, provider.readState())
        val reads = context.reads
        privileged = true
        val config = ChargingLimitEvidence(ChargingLimitEvidenceKind.CONFIG_SETTING, setOf(ReadSource.PRIVILEGED_SHELL))
        val disabled = ChargingLimitState.NoFixedLimit(NoFixedLimitKind.DISABLED, config)
        assertEquals(disabled, provider.readState())
        assertEquals(disabled, provider.readState())
        assertEquals(reads, context.reads)
        privileged = false
        assertEquals(hardwareLimit, provider.readState())
        assertEquals(listOf("settings get global battery_charge_limit"), commands)
    }

    private fun detect(setting: ReadResult<String> = denied, profile: DeviceProfile = pixel) = ChargingLimitDetector(
        profile,
        settings = { namespace, key ->
            check(namespace == SettingNamespace.GLOBAL && key == "battery_charge_limit")
            setting
        },
        battery = AndroidBatteryChargingStateReader(context),
        powerSupply = { ReadResult.Absent(ReadSource.APP_FILE) },
        adapters = DEFAULT_CHARGING_LIMIT_ADAPTERS,
    ).readState()

    @Implements(Settings.Global::class)
    object RestrictedGlobalSettings {
        @JvmStatic
        @Implementation
        @Suppress("UNUSED_PARAMETER") // Match the Settings.Global.getString signature.
        fun getString(resolver: ContentResolver, name: String): String? {
            if (name == "battery_charge_limit") throw SecurityException()
            return null
        }
    }
}
