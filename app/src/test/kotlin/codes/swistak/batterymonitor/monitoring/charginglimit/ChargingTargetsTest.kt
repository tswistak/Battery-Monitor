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
package codes.swistak.batterymonitor.monitoring.charginglimit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargingTargetsTest {
    @Test
    fun `direct setting value avoids privileged access`() {
        var calls = 0
        val direct = value("1")

        val result = readSettingWithPrivilegedFallback(
            direct,
            true,
            SettingNamespace.GLOBAL,
            "protect_battery",
        ) {
            calls++
            "0"
        }

        assertEquals(direct, result)
        assertEquals(0, calls)
    }

    @Test
    fun `privileged reader distinguishes absent key from failed command`() {
        val absent = readSettingWithPrivilegedFallback(
            absent(),
            true,
            SettingNamespace.GLOBAL,
            "protect_battery",
        ) { "null" }
        val failed = readSettingWithPrivilegedFallback(
            absent(),
            true,
            SettingNamespace.GLOBAL,
            "protect_battery",
        ) { null }

        assertEquals(ReadResult.Absent(ReadSource.PRIVILEGED_SHELL), absent)
        assertEquals(
            ReadResult.Failed(
                ReadFailureReason.COMMAND_FAILED,
                ReadSource.PRIVILEGED_SHELL,
            ),
            failed,
        )
    }

    @Test
    fun `disabled privileged access preserves direct read result`() {
        var calls = 0
        val direct = absent()

        val result = readSettingWithPrivilegedFallback(
            direct,
            false,
            SettingNamespace.SECURE,
            "charge_optimization_mode",
        ) {
            calls++
            "1"
        }

        assertEquals(direct, result)
        assertEquals(0, calls)
    }

    @Test
    fun `Lineage privileged query output distinguishes value absence and invalid output`() {
        val value = parsePrivilegedSettingOutput(
            "Row: 0 value=80",
            SettingNamespace.LINEAGE_SYSTEM,
        )
        val absent = parsePrivilegedSettingOutput(
            "No result found.",
            SettingNamespace.LINEAGE_SYSTEM,
        )
        val invalid = parsePrivilegedSettingOutput(
            "unexpected",
            SettingNamespace.LINEAGE_SYSTEM,
        )

        assertEquals(ReadResult.Value("80", ReadSource.PRIVILEGED_SHELL), value)
        assertEquals(ReadResult.Absent(ReadSource.PRIVILEGED_SHELL), absent)
        assertEquals(
            ReadResult.Failed(
                ReadFailureReason.INVALID_OUTPUT,
                ReadSource.PRIVILEGED_SHELL,
            ),
            invalid,
        )
    }

    @Test
    fun `Lineage detects fixed limit and scheduled modes independently of version`() {
        val fixed = detect(
            lineageProfile(33),
            LineageOsChargingLimitAdapter,
            settings = lineageSettings(enabled = "1", mode = "3", limit = "80"),
        )
        val scheduled = detect(
            lineageProfile(99),
            LineageOsChargingLimitAdapter,
            settings = lineageSettings(enabled = "1", mode = "2", limit = "80"),
        )

        assertFixed(80, fixed)
        assertNoFixedLimit(NoFixedLimitKind.SCHEDULED, scheduled)
    }

    @Test
    fun `Lineage disabled mode does not report a fixed limit`() {
        val disabled = detect(
            lineageProfile(33),
            LineageOsChargingLimitAdapter,
            settings = lineageSettings(enabled = "0", mode = "3", limit = "80"),
        )
        assertNoFixedLimit(NoFixedLimitKind.DISABLED, disabled)
    }

    @Test
    fun `without a trusted Lineage provider the detector falls back to the OEM adapter`() {
        val settings = SettingReader { namespace, key ->
            check(namespace != SettingNamespace.LINEAGE_SYSTEM)
            when (key) {
                "protect_battery" -> value("1")
                "battery_protection_threshold" -> value("85")
                else -> absent()
            }
        }
        assertFixed(
            85,
            ChargingLimitDetector(
                samsungProfile(),
                settings,
                noBattery(),
                noPowerSupply(),
                DEFAULT_CHARGING_LIMIT_ADAPTERS,
            ).readState(),
        )
    }

    @Test
    fun `out of range Lineage setting does not become a fixed target`() {
        assertUnavailable(
            ChargingLimitUnavailableReason.INVALID_PERCENT,
            detect(
                lineageProfile(35),
                LineageOsChargingLimitAdapter,
                settings = lineageSettings("1", "3", "101"),
            ),
        )
    }

    @Test
    fun `Graphene detection precedes Pixel and supports future Android versions`() {
        val profile = DeviceProfile(
            "Google",
            "Future Pixel",
            "future",
            99,
            hasGrapheneOsSystemPackage = true,
        )

        val state = ChargingLimitDetector(
            profile,
            settings(SettingNamespace.GLOBAL, "battery_charge_limit", value("1")),
            noBattery(),
            noPowerSupply(),
            listOf(GrapheneOsChargingLimitAdapter, PixelChargingLimitAdapter),
        ).readState()

        assertFixed(80, state)
        assertEquals(GrapheneOsChargingLimitAdapter, DEFAULT_CHARGING_LIMIT_ADAPTERS.first())
    }

    @Test
    fun `Graphene absent setting means its default disabled state`() {
        val profile = DeviceProfile(
            "Google",
            "Pixel",
            "pixel",
            35,
            hasGrapheneOsSystemPackage = true,
        )
        assertNoFixedLimit(
            NoFixedLimitKind.DISABLED,
            detect(profile, GrapheneOsChargingLimitAdapter),
        )
    }

    @Test
    fun `Pixel adapter supports future devices but excludes Google emulators`() {
        assertTrue(
            PixelChargingLimitAdapter.supports(
                DeviceProfile("Google", "Pixel 6", "oriole", 31),
            ),
        )
        assertTrue(
            PixelChargingLimitAdapter.supports(
                DeviceProfile("Google", "Future Pixel", "future", 99),
            ),
        )
        assertFalse(
            PixelChargingLimitAdapter.supports(
                DeviceProfile("Google", "sdk_gphone16k_arm64", "emu64a", 35),
            ),
        )
        assertFalse(PixelChargingLimitAdapter.supports(genericProfile()))
    }

    @Test
    fun `Pixel plugged long life state is fixed eighty with hardware evidence`() {
        val state = detect(
            pixelProfile(),
            PixelChargingLimitAdapter,
            battery = battery(plugged = true),
        )

        assertFixed(80, state)
        assertEquals(
            ChargingLimitEvidenceKind.HARDWARE_STATE,
            (state as ChargingLimitState.Fixed).evidence.kind,
        )
    }

    @Test
    fun `Pixel ignores stale long life state while unplugged`() {
        val state = detect(
            pixelProfile(),
            PixelChargingLimitAdapter,
            battery = battery(plugged = false),
        )

        assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, state)
    }

    @Test
    fun `Pixel setting detects fixed and adaptive modes`() {
        val fixed = detect(
            pixelProfile(),
            PixelChargingLimitAdapter,
            settings = settings(SettingNamespace.SECURE, "charge_optimization_mode", value("1")),
        )
        val adaptive = detect(
            pixelProfile(),
            PixelChargingLimitAdapter,
            settings = settings(
                SettingNamespace.SECURE,
                "charge_optimization_mode",
                value("0"),
                SettingNamespace.SECURE,
                "adaptive_charging_enabled",
                value("1"),
            ),
        )

        assertFixed(80, fixed)
        assertNoFixedLimit(NoFixedLimitKind.ADAPTIVE, adaptive)
    }

    @Test
    fun `Samsung uses a valid live threshold independently of One UI version`() {
        val state = detect(
            samsungProfile(),
            SamsungChargingLimitAdapter,
            settings = settings(
                SettingNamespace.GLOBAL,
                "protect_battery",
                value("1"),
                SettingNamespace.GLOBAL,
                "battery_protection_threshold",
                value("75"),
            ),
        )

        assertFixed(75, state)
    }

    @Test
    fun `Samsung configured eighty percent limit survives plug and unplug transitions`() {
        for (plugged in listOf(false, true, false)) {
            val state = detect(
                samsungProfile(),
                SamsungChargingLimitAdapter,
                settings = settings(
                    SettingNamespace.GLOBAL,
                    "protect_battery",
                    value("1"),
                    SettingNamespace.GLOBAL,
                    "battery_protection_threshold",
                    value("80"),
                ),
                battery = battery(plugged),
            )
            assertEquals(
                ResolvedTarget(80, TargetSource.DEVICE),
                resolveDetectedChargingTarget(state),
            )
        }
    }

    @Test
    fun `Samsung does not guess when the live threshold is absent or fails`() {
        val absent = detect(
            samsungProfile(),
            SamsungChargingLimitAdapter,
            settings = settings(
                SettingNamespace.GLOBAL,
                "protect_battery",
                value("1"),
                SettingNamespace.GLOBAL,
                "battery_protection_threshold",
                absent(ReadSource.PRIVILEGED_SHELL),
            ),
        )
        val failed = detect(
            samsungProfile(),
            SamsungChargingLimitAdapter,
            settings = settings(
                SettingNamespace.GLOBAL,
                "protect_battery",
                value("1"),
                SettingNamespace.GLOBAL,
                "battery_protection_threshold",
                failed(),
            ),
        )

        assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, absent)
        assertUnavailable(ChargingLimitUnavailableReason.READ_FAILED, failed)
    }

    @Test
    fun `Samsung mode three is no fixed limit rather than disabled`() {
        val state = detect(
            samsungProfile(),
            SamsungChargingLimitAdapter,
            settings = settings(SettingNamespace.GLOBAL, "protect_battery", value("3")),
        )

        assertNoFixedLimit(NoFixedLimitKind.PAUSE_AT_FULL, state)
    }

    @Test
    fun `Xiaomi detection uses setting signal independently of device and OS version`() {
        val setting = settings(
            SettingNamespace.SECURE,
            "security_pc_secure_protect_mode_key",
            value("2"),
        )
        val current = detect(
            xiaomiProfile("tanzanite", 35),
            XiaomiChargingLimitAdapter,
            settings = setting,
        )
        val future = detect(
            xiaomiProfile("future", 99),
            XiaomiChargingLimitAdapter,
            settings = setting,
        )

        assertFixed(80, current)
        assertFixed(80, future)
    }

    @Test
    fun `Xiaomi absent and failed reads are not treated as adaptive defaults`() {
        val absent = detect(
            xiaomiProfile(),
            XiaomiChargingLimitAdapter,
        )
        val failed = detect(
            xiaomiProfile(),
            XiaomiChargingLimitAdapter,
            settings = settings(
                SettingNamespace.SECURE,
                "security_pc_secure_protect_mode_key",
                failed(),
            ),
        )

        assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, absent)
        assertUnavailable(ChargingLimitUnavailableReason.READ_FAILED, failed)
    }

    @Test
    fun `Oplus needs a verified generation for an implicit limit`() {
        val regular = detect(
            oplusProfile().copy(model = "Nord CE4 Lite", oplusMajor = parseOplusMajor("V15.0.0")),
            OplusChargingLimitAdapter,
            settings = oplusSettings("1", "0"),
        )
        val adaptive = detect(
            oplusProfile(),
            OplusChargingLimitAdapter,
            settings = oplusSettings("0", "1"),
        )
        val conflict = detect(
            oplusProfile(),
            OplusChargingLimitAdapter,
            settings = oplusSettings("1", "1"),
        )
        val future = detect(
            oplusProfile(sdkInt = 37),
            OplusChargingLimitAdapter,
            settings = oplusSettings("1", "0"),
        )

        assertFixed(80, regular)
        assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, future)
        assertNoFixedLimit(NoFixedLimitKind.ADAPTIVE, adaptive)
        assertUnavailable(ChargingLimitUnavailableReason.CONFLICTING_SIGNALS, conflict)
    }

    @Test
    fun `detector rejects invalid adapter percentage instead of clamping`() {
        val invalidAdapter = object : ChargingLimitAdapter {
            override val id = "invalid"
            override fun supports(profile: DeviceProfile) = true
            override fun readState(
                profile: DeviceProfile,
                settings: SettingReader,
                battery: BatteryChargingStateReader,
                powerSupply: PowerSupplyReader,
            ): ChargingLimitState = ChargingLimitState.Fixed(
                150,
                evidence = ChargingLimitEvidence(
                    ChargingLimitEvidenceKind.CONFIG_SETTING,
                    emptySet(),
                ),
            )
        }

        val state = detect(genericProfile(), invalidAdapter)

        assertUnavailable(ChargingLimitUnavailableReason.INVALID_PERCENT, state)
    }

    @Test
    fun `detector rejects suspicious OEM percentage below sixty`() {
        val state = detect(genericProfile(), fixedAdapter("suspicious", 59))
        assertUnavailable(ChargingLimitUnavailableReason.INVALID_PERCENT, state)
    }

    @Test
    fun `standard end threshold only corroborates an existing configured limit`() {
        val state = detect(
            genericProfile(),
            fixedAdapter("configured", 80),
            powerSupply = powerSupply(
                "battery/charge_control_end_threshold" to value("80", ReadSource.APP_FILE),
            ),
        )

        assertFixed(80, state)
        assertEquals(
            ChargingLimitEvidenceKind.SETTING_AND_HARDWARE,
            (state as ChargingLimitState.Fixed).evidence.kind,
        )
    }

    @Test
    fun `Sony only uses lrc maximum while lrc is enabled`() {
        val profile = DeviceProfile("Sony", "Xperia", "xperia", 99)
        val disabled = detect(
            profile,
            SonyChargingLimitAdapter,
            powerSupply = powerSupply("battery/lrc_enable" to value("0", ReadSource.APP_FILE)),
        )
        val fixed = detect(
            profile,
            SonyChargingLimitAdapter,
            powerSupply = powerSupply(
                "battery/lrc_enable" to value("1", ReadSource.APP_FILE),
                "battery/lrc_socmax" to value("90", ReadSource.APP_FILE),
            ),
        )

        assertNoFixedLimit(NoFixedLimitKind.DISABLED, disabled)
        assertFixed(90, fixed)
    }

    @Test
    fun `resolver rejects invalid fixed percentage instead of clamping it`() {
        val state = ChargingLimitState.Fixed(
            150,
            evidence = ChargingLimitEvidence(
                ChargingLimitEvidenceKind.CONFIG_SETTING,
                emptySet(),
            ),
        )

        val target = resolveDetectedChargingTarget(state)

        assertEquals(100, target.percent)
        assertEquals(TargetSource.DEFAULT, target.source)
    }

    @Test
    fun `detector honors adapter order for future custom ROM overrides`() {
        val romAdapter = fixedAdapter("rom", 90)
        val oemAdapter = fixedAdapter("oem", 80)
        val state = ChargingLimitDetector(
            genericProfile(),
            FakeSettingReader(),
            noBattery(),
            noPowerSupply(),
            listOf(romAdapter, oemAdapter),
        ).readState()

        assertFixed(90, state)
    }
}

class OemChargingProfilesTest {
    @Test
    fun `ROM identity uses a single matching property and only authorized fallback`() {
        val profile = samsungProfile()
        val calls = mutableListOf<String>()
        val fallback: (String) -> String? = {
            calls += it
            "80100"
        }
        assertEquals(null, profile.readRomVersion(false, fallback) { null }.oneUiMajor)
        assertEquals(4, profile.readRomVersion(true, fallback) { "40100" }.oneUiMajor)
        assertEquals(null, profile.readRomVersion(true, fallback) { "40100-bad" }.oneUiMajor)
        assertTrue(calls.isEmpty())
        assertEquals(8, profile.readRomVersion(true, fallback) { null }.oneUiMajor)
        assertEquals(listOf("getprop ro.build.version.oneui"), calls)
        assertEquals(genericProfile(), genericProfile().readRomVersion(true, fallback) { error("unrelated") })
    }

    @Test
    fun `Xiaomi mode two requires a compatible implementation and never follows an absent key`() {
        val mode = settings(SettingNamespace.SECURE, "security_pc_secure_protect_mode_key", value("2"))
        val tanzanite = xiaomiProfile("tanzanite").copy(manufacturer = "Redmi").withRomVersion { "3" }
        val marble = xiaomiProfile("marblein").copy(manufacturer = "POCO").withRomVersion { "3" }
        assertFixed(80, detect(tanzanite, XiaomiChargingLimitAdapter, mode))
        assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, detect(tanzanite, XiaomiChargingLimitAdapter))
        for (profile in listOf(marble, xiaomiProfile().withRomVersion { "2" })) {
            assertUnavailable(
                ChargingLimitUnavailableReason.UNKNOWN_VALUE,
                detect(profile, XiaomiChargingLimitAdapter, mode),
            )
        }
    }

    @Test
    fun `Oplus explicit limits require regular protection alone across models and generations`() {
        val realme = DeviceProfile("realme", "RMX5000", "test", 36).withRomVersion { "V16.0.0" }
        val ce5 = DeviceProfile("OnePlus", "CPH2719", "OP613BL1", 36, oplusMajor = 16)
        val future = DeviceProfile("OPPO", "Future", "future", 99).withRomVersion { "V19.0" }
        val unidentified = oplusProfile().withRomVersion { "V15.test" }
        assertEquals(null, unidentified.oplusMajor)
        for (profile in listOf(realme, ce5, future, unidentified)) {
            for (percent in 80..100 step 5) {
                val state = oplusLimit(profile, value(percent.toString()))
                assertFixed(percent, state)
                assertEquals(ResolvedTarget(percent, TargetSource.DEVICE), resolveDetectedChargingTarget(state))
            }
            assertEnabledUnknown(ChargingLimitUnavailableReason.SETTING_ABSENT, oplusLimit(profile, absent()))
            assertEnabledUnknown(ChargingLimitUnavailableReason.READ_FAILED, oplusLimit(profile, failed()))
            for (bad in listOf("82", "+85", "085", "85%", "", "999999999999999")) {
                assertEnabledUnknown(ChargingLimitUnavailableReason.INVALID_PERCENT, oplusLimit(profile, value(bad)))
            }
        }
        assertNoFixedLimit(NoFixedLimitKind.DISABLED, oplusLimit(realme, value("85"), regular = value("0")))
        assertNoFixedLimit(
            NoFixedLimitKind.ADAPTIVE,
            oplusLimit(ce5, value("85"), regular = value("0"), smart = value("1")),
        )
        assertEnabledUnknown(
            ChargingLimitUnavailableReason.CONFLICTING_SIGNALS,
            oplusLimit(future, value("90"), smart = value("1")),
        )
    }

    @Test
    fun `Oplus 15 never defaults over failed invalid or contradictory levels`() {
        val legacy = oplusProfile().withRomVersion { "V15.0.0" }
        assertFixed(80, oplusLimit(legacy, absent()))
        assertFixed(80, oplusLimit(legacy, value("80")))
        assertEnabledUnknown(ChargingLimitUnavailableReason.CONFLICTING_SIGNALS, oplusLimit(legacy, value("85")))
        assertEnabledUnknown(ChargingLimitUnavailableReason.READ_FAILED, oplusLimit(legacy, failed()))
        assertEnabledUnknown(ChargingLimitUnavailableReason.INVALID_PERCENT, oplusLimit(legacy, value("85%")))
    }

    @Test
    fun `Oplus cannot use a level when either switch is missing unreadable or unknown`() {
        val profile = oplusProfile().copy(oplusMajor = 15)
        for ((bad, reason) in listOf(
            absent() to ChargingLimitUnavailableReason.SETTING_ABSENT,
            failed() to ChargingLimitUnavailableReason.READ_FAILED,
            value("2") to ChargingLimitUnavailableReason.UNKNOWN_VALUE,
            value("true") to ChargingLimitUnavailableReason.UNKNOWN_VALUE,
        )) {
            assertEnabledUnknown(reason, oplusLimit(profile, value("80"), smart = bad))
            assertEnabledUnknown(reason, oplusLimit(profile, value("80"), regular = bad, smart = value("1")))
            val state = oplusLimit(profile, value("80"), regular = bad)
            assertUnavailable(reason, state)
            assertFalse((state as ChargingLimitState.Unavailable).protectionEnabled)
        }
        assertUnavailable(
            ChargingLimitUnavailableReason.READ_FAILED,
            oplusLimit(profile, value("80"), regular = absent(), smart = failed()),
        )
    }

    private fun oplusLimit(
        profile: DeviceProfile,
        level: ReadResult<String>,
        regular: ReadResult<String> = value("1"),
        smart: ReadResult<String> = value("0"),
    ) = detect(
        profile,
        OplusChargingLimitAdapter,
        settings(
            SettingNamespace.SYSTEM,
            "regular_charge_protection_switch_state",
            regular,
            SettingNamespace.SYSTEM,
            "smart_charge_protection_switch_state",
            smart,
            SettingNamespace.SYSTEM,
            "regular_charge_protection_open_power_level",
            level,
        ),
    )

    @Test
    fun `One UI defaults require confirmed absence and a matching generation`() {
        fun read(rom: String, mode: String, threshold: ReadResult<String>) = detect(
            samsungProfile().copy(oneUiMajor = parseOneUiMajor(rom)),
            SamsungChargingLimitAdapter,
            settings(
                SettingNamespace.GLOBAL,
                "protect_battery",
                value(mode),
                SettingNamespace.GLOBAL,
                "battery_protection_threshold",
                threshold,
            ),
        )
        for (rom in listOf("40100", "50100")) assertFixed(85, read(rom, "1", absent()))
        for (rom in listOf("60100", "70000", "90000", "100000", "8.0", "80000a")) {
            assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, read(rom, "1", absent()))
        }
        val managed = read("80000", "2", value("90"))
        assertFixed(90, managed)
        assertTrue((managed as ChargingLimitState.Fixed).systemManaged)
        assertFixed(80, read("80000", "1", absent()))
        assertUnavailable(ChargingLimitUnavailableReason.READ_FAILED, read("80000", "1", failed()))
        assertUnavailable(ChargingLimitUnavailableReason.INVALID_PERCENT, read("80000", "1", value("82")))
        assertUnavailable(ChargingLimitUnavailableReason.UNKNOWN_VALUE, read("80000", "1", value("x")))
        assertUnavailable(ChargingLimitUnavailableReason.UNKNOWN_VALUE, read("90000", "4", value("90")))
        assertUnavailable(ChargingLimitUnavailableReason.CONFLICTING_SIGNALS, read("40100", "1", value("90")))
        assertNoFixedLimit(NoFixedLimitKind.DISABLED, read("80000", "0", value("85")))
        assertNoFixedLimit(NoFixedLimitKind.PAUSE_AT_FULL, read("90000", "3", value("90")))
        for (rom in listOf("40100", "50100", "80000", "90000", "100000")) {
            assertEnabledUnknown(ChargingLimitUnavailableReason.READ_FAILED, read(rom, "1", failed()))
        }
        for (rom in listOf("90000", "100000")) {
            assertFixed(95, read(rom, "1", value("95")))
            assertUnavailable(ChargingLimitUnavailableReason.UNKNOWN_VALUE, read(rom, "2", value("95")))
            assertEnabledUnknown(ChargingLimitUnavailableReason.SETTING_ABSENT, read(rom, "1", absent()))
        }
        val implicit = read("80100", "2", absent())
        assertFixed(80, implicit)
        assertTrue((implicit as ChargingLimitState.Fixed).systemManaged)
        assertEnabledUnknown(ChargingLimitUnavailableReason.READ_FAILED, read("80100", "2", failed()))
        assertUnavailable(
            ChargingLimitUnavailableReason.SETTING_ABSENT,
            detect(samsungProfile(), SamsungChargingLimitAdapter),
        )
        assertUnavailable(
            ChargingLimitUnavailableReason.READ_FAILED,
            detect(
                samsungProfile(),
                SamsungChargingLimitAdapter,
                settings(SettingNamespace.GLOBAL, "protect_battery", failed()),
            ),
        )
    }

    @Test
    fun `only the Nothing manufacturer supplies a Nothing feature name`() {
        assertEquals("com.nothing.feature", NothingChargingLimitAdapter.systemFeatureFor("NOTHING"))
        assertEquals(null, NothingChargingLimitAdapter.systemFeatureFor("Lenovo"))
        assertEquals(null, NothingChargingLimitAdapter.systemFeatureFor(""))
    }

    @Test
    fun `Nothing requires the manufacturer and either OS signal without a model or SDK gate`() {
        val asteroids = DeviceProfile("Nothing", "A059P", "Asteroids", 36, hasNothingFeature = true)
        val metroid = DeviceProfile("Nothing", "A024", "Metroid", 37)
        val future = DeviceProfile("NOTHING", "A999", "Future", 99)
        val identified = metroid.readRomVersion(false, { error("No privileged access") }) {
            assertEquals("getprop ro.nothing.version.id", it)
            "5.0\n"
        }
        assertEquals(identified, identified.withRomVersion { error("Already identified") })
        assertEquals(asteroids, asteroids.withRomVersion { error("Feature suffices") })
        for (profile in listOf(asteroids, identified, future.withRomVersion { "10.1" })) {
            assertNoFixedLimit(NoFixedLimitKind.DISABLED, readMode(profile, value("0")))
            val adaptive = readMode(profile, value("1"))
            assertNoFixedLimit(NoFixedLimitKind.ADAPTIVE, adaptive)
            assertEquals(
                ChargingLimitEvidence(ChargingLimitEvidenceKind.CONFIG_SETTING, setOf(ReadSource.CONTENT_RESOLVER)),
                (adaptive as ChargingLimitState.NoFixedLimit).evidence,
            )
            assertEquals(ResolvedTarget(100, TargetSource.DEFAULT), resolveDetectedChargingTarget(adaptive))
            assertFixed(70, readMode(profile, value("2")))
            assertFixed(80, readMode(profile, value("3")))
            assertFixed(90, readMode(profile, value("4")))
            for (mode in listOf("5", "-1", "99", "03", "80", "1.0", " 1", "", "unknown")) {
                assertUnavailable(ChargingLimitUnavailableReason.UNKNOWN_VALUE, readMode(profile, value(mode)))
            }
            assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, readMode(profile, absent()))
            assertUnavailable(ChargingLimitUnavailableReason.READ_FAILED, readMode(profile, failed()))
        }
        for (invalid in listOf(null, "", " ", "unknown", "null", "Permission denied", "5.0\nerror")) {
            val profile = metroid.withRomVersion { invalid }
            assertUnavailable(ChargingLimitUnavailableReason.UNSUPPORTED_DEVICE, readMode(profile, value("3")))
        }
        val cmf = identified.copy(manufacturer = "CMF", hasNothingFeature = true)
        assertUnavailable(ChargingLimitUnavailableReason.UNSUPPORTED_DEVICE, readMode(cmf, value("4")))
    }

    @Test
    fun `Lenovo recognizes the toggle everywhere but only the Tab V7 confirms sixty percent`() {
        val lenovo = DeviceProfile("Lenovo", "Lenovo PB-6505M", "PB-6505M", 28)
        val matchingThreshold = powerSupply("battery/charge_control_end_threshold" to value("60", ReadSource.APP_FILE))
        for (profile in listOf(lenovo, lenovo.copy(sdkInt = 37))) {
            val fixed = readMode(profile, value("1"), matchingThreshold)
            assertFixed(60, fixed)
            assertEquals(
                ChargingLimitEvidenceKind.SETTING_AND_HARDWARE,
                (fixed as ChargingLimitState.Fixed).evidence.kind,
            )
            assertNoFixedLimit(NoFixedLimitKind.DISABLED, readMode(profile, value("0")))
        }
        for (profile in listOf(
            lenovo.copy(device = "other"),
            lenovo.copy(model = "other"),
            DeviceProfile("LENOVO", "Future", "future", 99),
        )) {
            assertEnabledUnknown(ChargingLimitUnavailableReason.UNKNOWN_VALUE, readMode(profile, value("1")))
            assertEnabledUnknown(
                ChargingLimitUnavailableReason.UNKNOWN_VALUE,
                readMode(profile, value("1"), matchingThreshold),
            )
            assertNoFixedLimit(NoFixedLimitKind.DISABLED, readMode(profile, value("0")))
            assertUnavailable(ChargingLimitUnavailableReason.UNKNOWN_VALUE, readMode(profile, value("2")))
            assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, readMode(profile, absent()))
            assertUnavailable(ChargingLimitUnavailableReason.READ_FAILED, readMode(profile, failed()))
        }
    }

    @Test
    fun `trusted custom ROMs still override generalized OEM adapters`() {
        val nothing = DeviceProfile("Nothing", "A024", "Metroid", 37).withRomVersion { "5.0" }
        val lenovo = DeviceProfile("Lenovo", "Future", "future", 99)
        for (profile in listOf(nothing, lenovo)) {
            val mode = if (profile == nothing) "4" else "1"
            val lineage = readMode(profile.copy(hasLineageSettingsProvider = true), value(mode))
            assertUnavailable(ChargingLimitUnavailableReason.SETTING_ABSENT, lineage)
            assertEquals("lineageos", (lineage as ChargingLimitState.Unavailable).adapterId)
            val graphene = readMode(profile.copy(hasGrapheneOsSystemPackage = true), value(mode))
            assertNoFixedLimit(NoFixedLimitKind.DISABLED, graphene)
        }
    }

    @Test
    fun `Xiaomi mode exceptions only affect mode two on the identified ROMs`() {
        fun read(profile: DeviceProfile, mode: String) = detect(
            profile,
            XiaomiChargingLimitAdapter,
            settings(SettingNamespace.SECURE, "security_pc_secure_protect_mode_key", value(mode)),
        )
        for (brand in listOf("Xiaomi", "Redmi", "POCO")) {
            val future = xiaomiProfile("marblein", 99).copy(manufacturer = brand).withRomVersion { "4" }
            assertFixed(80, read(future, "2"))
            for (profile in listOf(future, future.copy(hyperOsMajor = 2), future.copy(hyperOsMajor = 3))) {
                assertNoFixedLimit(NoFixedLimitKind.DISABLED, read(profile, "0"))
                assertNoFixedLimit(NoFixedLimitKind.ADAPTIVE, read(profile, "1"))
                assertUnavailable(ChargingLimitUnavailableReason.UNKNOWN_VALUE, read(profile, "3"))
            }
        }
    }

    private fun readMode(
        profile: DeviceProfile,
        mode: ReadResult<String>,
        powerSupply: PowerSupplyReader = noPowerSupply(),
    ) = ChargingLimitDetector(
        profile,
        settings(
            SettingNamespace.SYSTEM,
            "nt_battery_health",
            mode,
            SettingNamespace.SYSTEM,
            "battery_protected_charge",
            mode,
        ),
        noBattery(),
        powerSupply,
        DEFAULT_CHARGING_LIMIT_ADAPTERS,
    ).readState()

    private fun assertEnabledUnknown(reason: ChargingLimitUnavailableReason, state: ChargingLimitState) {
        assertUnavailable(reason, state)
        assertTrue((state as ChargingLimitState.Unavailable).protectionEnabled)
        assertEquals(ResolvedTarget(100, TargetSource.DEFAULT), resolveDetectedChargingTarget(state))
    }
}

private fun detect(
    profile: DeviceProfile,
    adapter: ChargingLimitAdapter,
    settings: SettingReader = FakeSettingReader(),
    battery: BatteryChargingStateReader = noBattery(),
    powerSupply: PowerSupplyReader = noPowerSupply(),
): ChargingLimitState = ChargingLimitDetector(
    profile,
    settings,
    battery,
    powerSupply,
    listOf(adapter),
).readState()

private fun pixelProfile(): DeviceProfile = DeviceProfile(
    manufacturer = "Google",
    model = "Pixel 8",
    device = "shiba",
    sdkInt = 35,
)

private fun lineageProfile(sdk: Int): DeviceProfile = DeviceProfile(
    manufacturer = "OnePlus",
    model = "ONE A2003",
    device = "OnePlus2",
    sdkInt = sdk,
    hasLineageSettingsProvider = true,
)

private fun samsungProfile(): DeviceProfile = DeviceProfile(
    manufacturer = "Samsung",
    model = "Galaxy",
    device = "galaxy",
    sdkInt = 35,
)

private fun xiaomiProfile(device: String = "xiaomi", sdkInt: Int = 35): DeviceProfile = DeviceProfile(
    manufacturer = "Xiaomi",
    model = "Xiaomi",
    device = device,
    sdkInt = sdkInt,
)

private fun oplusProfile(sdkInt: Int = 35): DeviceProfile = DeviceProfile(
    manufacturer = "OnePlus",
    model = "OnePlus",
    device = "oneplus",
    sdkInt = sdkInt,
)

private fun genericProfile(): DeviceProfile = DeviceProfile(
    manufacturer = "Example",
    model = "Example",
    device = "example",
    sdkInt = 35,
)

private fun settings(vararg entries: Any): SettingReader {
    val values = mutableMapOf<Pair<SettingNamespace, String>, ReadResult<String>>()
    var index = 0
    while (index < entries.size) {
        val namespace = entries[index] as SettingNamespace
        val key = entries[index + 1] as String

        @Suppress("UNCHECKED_CAST")
        val result = entries[index + 2] as ReadResult<String>
        values[namespace to key] = result
        index += 3
    }
    return FakeSettingReader(values)
}

private fun oplusSettings(regular: String, smart: String): SettingReader = settings(
    SettingNamespace.SYSTEM,
    "regular_charge_protection_switch_state",
    value(regular),
    SettingNamespace.SYSTEM,
    "smart_charge_protection_switch_state",
    value(smart),
)

private fun lineageSettings(enabled: String, mode: String, limit: String): SettingReader = settings(
    SettingNamespace.LINEAGE_SYSTEM,
    "charging_control_enabled",
    value(enabled),
    SettingNamespace.LINEAGE_SYSTEM,
    "charging_control_mode",
    value(mode),
    SettingNamespace.LINEAGE_SYSTEM,
    "charging_control_charging_limit",
    value(limit),
)

private fun battery(plugged: Boolean): BatteryChargingStateReader = BatteryChargingStateReader {
    ReadResult.Value(
        BatteryChargingSnapshot(plugged, chargingState = 4),
        ReadSource.SYSTEM_API,
    )
}

private fun noBattery(): BatteryChargingStateReader = BatteryChargingStateReader {
    ReadResult.Failed(ReadFailureReason.NO_DATA, ReadSource.SYSTEM_API)
}

private fun noPowerSupply(): PowerSupplyReader = PowerSupplyReader {
    ReadResult.Absent(ReadSource.APP_FILE)
}

private fun powerSupply(vararg entries: Pair<String, ReadResult<String>>): PowerSupplyReader {
    val values = entries.toMap()
    return PowerSupplyReader { path -> values[path] ?: ReadResult.Absent(ReadSource.APP_FILE) }
}

private fun fixedAdapter(id: String, percent: Int): ChargingLimitAdapter = object : ChargingLimitAdapter {
    override val id = id
    override fun supports(profile: DeviceProfile) = true
    override fun readState(
        profile: DeviceProfile,
        settings: SettingReader,
        battery: BatteryChargingStateReader,
        powerSupply: PowerSupplyReader,
    ): ChargingLimitState = ChargingLimitState.Fixed(
        percent,
        evidence = ChargingLimitEvidence(
            ChargingLimitEvidenceKind.CONFIG_SETTING,
            emptySet(),
        ),
    )
}

private fun value(value: String, source: ReadSource = ReadSource.CONTENT_RESOLVER): ReadResult.Value<String> =
    ReadResult.Value(value, source)

private fun absent(source: ReadSource = ReadSource.CONTENT_RESOLVER): ReadResult.Absent = ReadResult.Absent(source)

private fun failed(): ReadResult.Failed = ReadResult.Failed(
    ReadFailureReason.COMMAND_FAILED,
    ReadSource.PRIVILEGED_SHELL,
)

private fun assertFixed(percent: Int, state: ChargingLimitState) {
    assertTrue("Expected Fixed but was $state", state is ChargingLimitState.Fixed)
    assertEquals(percent, (state as ChargingLimitState.Fixed).effectivePercent)
}

private fun assertNoFixedLimit(kind: NoFixedLimitKind, state: ChargingLimitState) {
    assertTrue("Expected NoFixedLimit but was $state", state is ChargingLimitState.NoFixedLimit)
    assertEquals(kind, (state as ChargingLimitState.NoFixedLimit).kind)
}

private fun assertUnavailable(reason: ChargingLimitUnavailableReason, state: ChargingLimitState) {
    assertTrue("Expected Unavailable but was $state", state is ChargingLimitState.Unavailable)
    assertEquals(reason, (state as ChargingLimitState.Unavailable).reason)
}

private class FakeSettingReader(
    private val values: Map<Pair<SettingNamespace, String>, ReadResult<String>> = emptyMap(),
) : SettingReader {
    override fun read(namespace: SettingNamespace, key: String): ReadResult<String> =
        values[namespace to key] ?: ReadResult.Absent(ReadSource.CONTENT_RESOLVER)
}
