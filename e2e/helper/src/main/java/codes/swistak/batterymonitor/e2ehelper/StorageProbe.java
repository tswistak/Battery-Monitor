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

    You should have received a copy of the GNU General Public License
    along with this program. If not, see <https://www.gnu.org/licenses/>.
*/
package codes.swistak.batterymonitor.e2ehelper;

import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Parcel;
import android.os.Process;
import android.os.SystemClock;
import android.util.Base64;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

public final class StorageProbe extends Probe {
    private static final String APP = "codes.swistak.batterymonitor";
    private static final String SETTINGS = APP + "_preferences";
    private static final String PREFIX = "historical-1.7.3-";

    @Override
    protected void execute(String phase) throws Exception {
        Context context = getTargetContext();
        require(
                APP.equals(context.getPackageName()),
                "Storage probe target is not the released application ID");
        waitForIdleSync();
        // Never substitute fixture code for the historical seed, release actions or verification.
        boolean release =
                (context.getApplicationInfo().flags
                                & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)
                        == 0;
        if (release) {
            switch (phase) {
                case "seedBackupData",
                        "seedComponentHistory",
                        "appendComponentHistory",
                        "settingsDefaults",
                        "seedPortableSettings",
                        "stopMonitoring",
                        "seedEmptyHistory",
                        "seedSentinelData",
                        "startMonitoringForAlarm" ->
                        context = new FixtureContext(context, getContext());
            }
        }
        switch (phase) {
            case "startForWidgetBinding":
                require(isPreCompliance(context), "Expected the published 2.2.1 baseline");
                writeDesired(context, true);
                startService(context);
                return;
            case "seedRunning":
                seed(context, true);
                break;
            case "seedStopped":
                seed(context, false);
                break;
            case "exportFixtures":
                exportFixtures(context);
                break;
            case "capture":
                capture(context);
                break;
            case "verifyRunning":
            case "verifyStopped":
                verify(context, "verifyRunning".equals(phase));
                if (release) verifySavedOrder(context);
                break;
            case "seedBackupData":
                seedBackupData(context);
                if (arguments.containsKey("componentHistoryTime")) seedComponentHistory(context);
                break;
            case "seedComponentHistory":
            case "appendComponentHistory":
                seedComponentHistory(context);
                break;
            case "readComponentHistory":
                result.putString(
                        "componentHistoryJson", componentHistorySnapshot(context).toString());
                return;
            case "fireExportAlarm":
                fireExportAlarm(context);
                return;
            case "settingsDefaults":
                result.putString("defaultsJson", settingsDefaults(context).toString());
                return;
            case "seedPortableSettings":
                seedPortableSettings(context);
                return;
            case "stopMonitoring":
                stopCurrentMonitoring(context);
                return;
            case "seedEmptyHistory":
                replaceCurrentLogs(context, false, true);
                return;
            case "seedSentinelData":
                seedSentinelData(context);
                break;
            case "readState":
                break;
            case "startMonitoringForAlarm":
                startMonitoringForAlarm(context);
                break;
            case "installAlarmFailure":
                alarmFailure(context, true);
                break;
            case "dropAlarmFailure":
                alarmFailure(context, false);
                break;
            default:
                throw new IllegalArgumentException("Unknown storage phase: " + phase);
        }
        result.putString("stateJson", snapshot(getTargetContext()).toString());
    }

    private void requireHistorical(Context context) throws Exception {
        String actual = context.getPackageManager().getPackageInfo(APP, 0).versionName;
        require(
                "1.7.3".equals(actual),
                "Historical fixture producer must be actual 1.7.3; was " + actual);
    }

    @SuppressWarnings("deprecation")
    private boolean isPreCompliance(Context context) throws Exception {
        // The current E2E build can share the 2.2.1 version name but has a higher code.
        return context.getPackageManager().getPackageInfo(APP, 0).versionCode == 2002001;
    }

    private void seed(Context context, boolean running) throws Exception {
        boolean beforeCompliance = isPreCompliance(context);
        if (beforeCompliance) {
            stopCurrentMonitoring(context);
        } else {
            requireHistorical(context);
            stopService(context);
        }
        SharedPreferences.Editor settings = context.getSharedPreferences(SETTINGS, 0).edit();
        if (beforeCompliance) {
            settings.putString("temperature_unit", "fahrenheit");
        } else {
            settings.putBoolean("convert_to_fahrenheit", true)
                    .remove("temperature_unit")
                    .putInt("_applied_settings_migration_version", 3);
        }
        require(
                settings.putBoolean("enable_logging", true)
                        .putString("max_log_age", "-1")
                        .putString("autostart", running ? "always" : "auto")
                        .putString("icon_content", "temperature")
                        .putBoolean("show_icon_unit", true)
                        .commit(),
                "Historical settings commit failed");
        if (beforeCompliance) {
            writeDesired(context, running);
        } else {
            require(
                    context.getSharedPreferences("sp_store_main", 0)
                            .edit()
                            .putBoolean("first_run", false)
                            .putBoolean("serviceDesired", running)
                            .putBoolean("service_desired_migrated_to_sp_main", true)
                            .commit(),
                    "Main state commit failed");
            require(
                    context.getSharedPreferences("sp_store", 0)
                            .edit()
                            .putBoolean("serviceDesired", running)
                            .commit(),
                    "Service state commit failed");
        }
        Object alarms = construct(context, "alarms.AlarmDatabase");
        try {
            Object enabled =
                    type(context, "alarms.AlarmRecord")
                            .getConstructor(boolean.class, String.class, String.class)
                            .newInstance(true, "charge_rises", "83");
            Object disabled =
                    type(context, "alarms.AlarmRecord")
                            .getConstructor(boolean.class, String.class, String.class)
                            .newInstance(false, "charge_drops", "17");
            List<?> records = Arrays.asList(enabled, disabled);
            Object saved;
            if (beforeCompliance) {
                // 2.2.1 retained only the full restore API after shrinking.
                Class<?> ids = type(context, "alarms.AlarmRestoreChannelIds");
                Map<?, ?> empty = Collections.emptyMap();
                saved =
                        invoke(
                                alarms,
                                "replaceAllAlarms",
                                new Class<?>[] {
                                    List.class,
                                    Map.class,
                                    Map.class,
                                    ids,
                                    type(context, "alarms.AlarmSnapshot")
                                },
                                records,
                                empty,
                                empty,
                                ids.getConstructor(Map.class, Map.class).newInstance(empty, empty),
                                null);
            } else {
                saved = invoke(alarms, "replaceAllAlarms", List.class, records);
            }
            require(Boolean.TRUE.equals(saved), "Historical alarm persistence failed");
        } finally {
            invoke(alarms, "close");
        }
        seedLogs(context, beforeCompliance);
        require(
                context.getSharedPreferences("predictor_sp_store", 0)
                        .edit()
                        .clear()
                        .putFloat("key_ave_recharge_ac", 123456f)
                        .putFloat("key_ave_recharge_wl", 234567f)
                        .putFloat("key_ave_recharge_usb", 345678f)
                        .putInt("key_predictor_state_version", 2)
                        .commit(),
                "Predictor state commit failed");
        if (beforeCompliance) {
            verify(context, running);
            saveOrder(context);
        } else report(snapshot(context).toString());
        // The service uses a separate process, just as in the historical production manifest.
        if (running) startService(context);
    }

    // Exercise the ordering dialog's Serializable item across the actual class-loader change.
    // The test hands the Parcel between versions on the same emulator and Android version.
    private void saveOrder(Context context) throws Exception {
        Object item =
                type(context, "ui.settings.SettingsOrderItem")
                        .getConstructor(String.class, String.class, boolean.class)
                        .newInstance("temperature", "fixture", true);
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeValue(Collections.singletonList(item));
            Files.write(new File(context.getFilesDir(), "e2e-order").toPath(), parcel.marshall());
        } finally {
            parcel.recycle();
        }
    }

    private void verifySavedOrder(Context context) throws Exception {
        byte[] bytes = Files.readAllBytes(new File(context.getFilesDir(), "e2e-order").toPath());
        Parcel parcel = Parcel.obtain();
        try {
            parcel.unmarshall(bytes, 0, bytes.length);
            parcel.setDataPosition(0);
            List<?> items = (List<?>) parcel.readValue(context.getClassLoader());
            require(items != null && items.size() == 1, "Saved order was lost");
            Object item = items.get(0);
            require(
                    "temperature".equals(savedField(item, "value"))
                            && "fixture".equals(savedField(item, "label"))
                            && Boolean.TRUE.equals(savedField(item, "selected")),
                    "Saved order item changed");
            result.putBoolean("restoredSavedOrder", true);
        } finally {
            parcel.recycle();
        }
    }

    private static Object savedField(Object item, String name) throws Exception {
        java.lang.reflect.Field field = item.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(item);
    }

    private void seedLogs(Context context, boolean beforeCompliance) throws Exception {
        Object logs = construct(context, "logs.LogDatabase");
        try {
            Class<?> record = type(context, "logs.LogRecord");
            if (beforeCompliance) {
                java.lang.reflect.Constructor<?> constructor =
                        record.getConstructor(
                                int.class,
                                Integer.class,
                                long.class,
                                Integer.class,
                                Integer.class,
                                Long.class,
                                Long.class,
                                List.class,
                                boolean.class,
                                String.class);
                List<?> records =
                        Arrays.asList(
                                constructor.newInstance(
                                        3,
                                        72,
                                        1700000000000L,
                                        287,
                                        4011,
                                        null,
                                        null,
                                        Collections.emptyList(),
                                        false,
                                        null),
                                constructor.newInstance(
                                        3,
                                        71,
                                        1700000060000L,
                                        291,
                                        4007,
                                        null,
                                        null,
                                        Collections.emptyList(),
                                        false,
                                        null));
                Class<?> sequence = context.getClassLoader().loadClass("kotlin.sequences.Sequence");
                Object source =
                        Proxy.newProxyInstance(
                                context.getClassLoader(),
                                new Class<?>[] {sequence},
                                (proxy, method, args) -> records.iterator());
                invoke(logs, "replaceAllLogs", sequence, source);
                return;
            }
            Object first =
                    record.getConstructor(
                                    int.class,
                                    Integer.class,
                                    long.class,
                                    Integer.class,
                                    Integer.class)
                            .newInstance(3, 72, 1700000000000L, 287, 4011);
            Object second =
                    record.getConstructor(
                                    int.class,
                                    Integer.class,
                                    long.class,
                                    Integer.class,
                                    Integer.class)
                            .newInstance(3, 71, 1700000060000L, 291, 4007);
            invoke(logs, "replaceAllLogs", List.class, Arrays.asList(first, second));
        } finally {
            invoke(logs, "close");
        }
    }

    private void exportFixtures(Context context) throws Exception {
        requireHistorical(context);
        boolean running =
                context.getSharedPreferences("sp_store_main", 0)
                        .getBoolean("serviceDesired", false);
        stopService(context);
        seedLogs(context, false);
        File directory = new File(context.getExternalFilesDir(null), "e2e-historical");
        require(
                directory.isDirectory() || directory.mkdirs(),
                "Cannot create historical fixture directory");
        Object settings = singleton(context, "settings.backup.SettingsBackup");
        write(
                directory,
                "settings.json",
                invoke(
                                settings,
                                "exportToJson",
                                SharedPreferences.class,
                                context.getSharedPreferences(SETTINGS, 0))
                        .toString());
        Object alarms = construct(context, "alarms.AlarmDatabase");
        try {
            Object backup = singleton(context, "alarms.backup.AlarmBackup");
            write(
                    directory,
                    "alarms.json",
                    invoke(backup, "exportToJson", alarms.getClass(), alarms).toString());
        } finally {
            invoke(alarms, "close");
        }
        Class<?> dataType = type(context, "devicebackup.DeviceDataType");
        HashSet<Object> selection = new HashSet<>(Arrays.asList(dataType.getEnumConstants()));
        Object deviceBackup = singleton(context, "devicebackup.DeviceDataBackup");
        write(
                directory,
                "device.json",
                invoke(
                                deviceBackup,
                                "exportToJson",
                                new Class<?>[] {Context.class, java.util.Set.class},
                                context,
                                selection)
                        .toString());
        File archive = new File(directory, PREFIX + "general.zip");
        invoke(
                singleton(context, "devicebackup.GeneralBackup"),
                "exportToUri",
                new Class<?>[] {Context.class, Uri.class, SharedPreferences.class},
                context,
                Uri.fromFile(archive),
                context.getSharedPreferences(SETTINGS, 0));
        Object logs = construct(context, "logs.LogDatabase");
        try (FileOutputStream output =
                new FileOutputStream(new File(directory, PREFIX + "history.csv"))) {
            List<?> records = (List<?>) invoke(logs, "getAllLogRecords");
            invoke(
                    singleton(context, "logs.LogExport"),
                    "writeCsv",
                    new Class<?>[] {
                        Context.class, java.io.OutputStream.class, List.class, boolean.class
                    },
                    context,
                    output,
                    records,
                    true);
        } finally {
            invoke(logs, "close");
        }
        JSONObject hashes = new JSONObject();
        for (String name :
                new String[] {
                    "settings.json", "alarms.json", "device.json", "general.zip", "history.csv"
                }) {
            File fixture = new File(directory, PREFIX + name);
            require(fixture.length() > 0, "Historical exporter produced empty " + name);
            hashes.put(
                    fixture.getName(),
                    hex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(Files.readAllBytes(fixture.toPath()))));
        }
        JSONObject provenance =
                new JSONObject()
                        .put("producerVersion", "1.7.3")
                        .put(
                                "producerApkSha256",
                                "eb5d370187c3699a9d4d74d1890e8226a165ed65f66a16e6a968aa5baf19aec7")
                        .put("producer", "Unmodified historical APK code; dedicated CI signature")
                        .put("sha256", hashes);
        write(directory, "provenance.json", provenance.toString(2));
        report("fixtureDirectory=" + directory.getAbsolutePath());
        report(provenance.toString());
        if (running) startService(context);
    }

    private void capture(Context context) throws Exception {
        try (SQLiteDatabase logs =
                        SQLiteDatabase.openDatabase(
                                context.getDatabasePath("logs.db").getPath(),
                                null,
                                SQLiteDatabase.OPEN_READONLY);
                Cursor row =
                        logs.rawQuery(
                                "SELECT COALESCE(MAX(_id),0),COALESCE(MAX(time),0) FROM logs",
                                null)) {
            require(row.moveToFirst(), "Could not capture history high-water mark");
            result.putLong("latestLogId", row.getLong(0));
            result.putLong("latestLogTime", row.getLong(1));
        }
        report(snapshot(context).toString());
    }

    private static void startService(Context context) {
        context.startForegroundService(
                new Intent()
                        .setComponent(
                                new ComponentName(APP, APP + ".monitoring.BatteryInfoService")));
    }

    private static void stopService(Context context) {
        ComponentName service = new ComponentName(APP, APP + ".monitoring.BatteryInfoService");
        context.stopService(new Intent().setComponent(service));
        ActivityManager manager =
                (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        long deadline = SystemClock.elapsedRealtime() + 10000;
        do {
            boolean found = false;
            // Instrumentation shares the target UID, whose own services remain visible for
            // lifecycle checks.
            @SuppressWarnings("deprecation")
            List<ActivityManager.RunningServiceInfo> services =
                    manager.getRunningServices(Integer.MAX_VALUE);
            for (ActivityManager.RunningServiceInfo info : services) {
                if (service.equals(info.service)) found = true;
            }
            if (!found) {
                // The stopped historical service process caches preferences independently of the
                // probe.
                List<ActivityManager.RunningAppProcessInfo> processes =
                        manager.getRunningAppProcesses();
                if (processes != null) {
                    for (ActivityManager.RunningAppProcessInfo process : processes) {
                        if ((APP + ".BIS").equals(process.processName)
                                && process.uid == Process.myUid()
                                && process.pid != Process.myPid()) Process.killProcess(process.pid);
                    }
                }
                return;
            }
            // Poll the actual remote service lifecycle; never race its final database write.
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(
                "Historical monitoring service did not stop before seeding/export");
    }

    private void verify(Context context, boolean running) throws Exception {
        SharedPreferences preferences = context.getSharedPreferences(SETTINGS, 0);
        require(
                "fahrenheit".equals(preferences.getString("temperature_unit", null)),
                "Expected migrated temperature_unit=fahrenheit; actual=" + preferences.getAll());
        require(
                "-1".equals(preferences.getString("max_log_age", null)),
                "History retention preference was reset");
        require(
                preferences.getBoolean("enable_logging", false),
                "History logging preference was reset");
        require(
                "temperature".equals(preferences.getString("icon_content", null)),
                "Notification content preference was reset");
        require(
                preferences.getBoolean("show_icon_unit", false),
                "Notification unit preference was reset");
        require(
                (running ? "always" : "auto").equals(preferences.getString("autostart", null)),
                "Autostart preference was reset");
        try (SQLiteDatabase alarms =
                        SQLiteDatabase.openDatabase(
                                context.getDatabasePath("alarms.db").getPath(),
                                null,
                                SQLiteDatabase.OPEN_READONLY);
                Cursor rows =
                        alarms.rawQuery(
                                "SELECT enabled,type,threshold FROM alarms ORDER BY _id", null)) {
            require(
                    rows.getCount() == 2,
                    "Expected two preserved alarms; actual=" + rows.getCount());
            require(
                    rows.moveToNext()
                            && rows.getInt(0) == 1
                            && "charge_rises".equals(rows.getString(1))
                            && "83".equals(rows.getString(2)),
                    "Enabled alarm was changed");
            require(
                    rows.moveToNext()
                            && rows.getInt(0) == 0
                            && "charge_drops".equals(rows.getString(1))
                            && "17".equals(rows.getString(2)),
                    "Disabled alarm was changed");
        }
        try (SQLiteDatabase logs =
                        SQLiteDatabase.openDatabase(
                                context.getDatabasePath("logs.db").getPath(),
                                null,
                                SQLiteDatabase.OPEN_READONLY);
                Cursor rows =
                        logs.rawQuery(
                                "SELECT status,charge,time,temperature,voltage FROM logs WHERE time IN (1700000000000,1700000060000) ORDER BY time",
                                null)) {
            require(
                    rows.getCount() == 2,
                    "Expected both historical measurements; actual=" + rows.getCount());
            require(
                    rows.moveToNext()
                            && rows.getInt(0) == 3
                            && rows.getInt(1) == 72
                            && rows.getLong(2) == 1700000000000L
                            && rows.getInt(3) == 287
                            && rows.getInt(4) == 4011,
                    "First historical measurement changed");
            require(
                    rows.moveToNext()
                            && rows.getInt(0) == 3
                            && rows.getInt(1) == 71
                            && rows.getLong(2) == 1700000060000L
                            && rows.getInt(3) == 291
                            && rows.getInt(4) == 4007,
                    "Second historical measurement changed");
        }
        SharedPreferences predictor = context.getSharedPreferences("predictor_sp_store", 0);
        require(
                predictor.getFloat("key_ave_recharge_ac", -1) == 123456f
                        && predictor.getFloat("key_ave_recharge_wl", -1) == 234567f
                        && predictor.getFloat("key_ave_recharge_usb", -1) == 345678f,
                "Historical charging predictor values changed: " + predictor.getAll());
        require(
                context.getSharedPreferences("sp_store_main", 0)
                                .getBoolean("serviceDesired", !running)
                        == running,
                "Explicit monitoring choice changed across upgrade");
        report(snapshot(context).toString());
    }

    private JSONObject settingsDefaults(Context context) throws Exception {
        // The inventory comes from the app's settings definitions, independent of its backup
        // schema.
        Class<?> function = context.getClassLoader().loadClass("kotlin.jvm.functions.Function1");
        Object strings =
                Proxy.newProxyInstance(
                        context.getClassLoader(),
                        new Class<?>[] {function},
                        (proxy, method, args) -> context.getString((Integer) args[0]));
        Object definitions = singleton(context, "settings.SettingsDefinitions");
        JSONObject defaults =
                new JSONObject(
                        (java.util.Map<?, ?>)
                                invoke(definitions, "defaultValues", function, strings));

        Object contract = singleton(context, "settings.SettingsContract");
        Class<?> theme = type(context, "ui.theme.ThemeSettingsKt");
        defaults.put(
                "ui_color_source",
                ((Enum<?>) theme.getMethod("colorSource", String.class).invoke(null, (String) null))
                        .name());
        defaults.put(
                "ui_brightness",
                ((Enum<?>) theme.getMethod("brightness", String.class).invoke(null, (String) null))
                        .name());
        defaults.put("chip_content", JSONObject.wrap(invoke(contract, "getDEFAULT_CHIP_CONTENT")));
        defaults.put(
                "vital_signs_content",
                JSONObject.wrap(invoke(contract, "getDEFAULT_VITAL_SIGNS_CONTENT")));
        defaults.put("chip_content_order", defaultSettingsOrder(context, "ChipContentOrder"));
        defaults.put("vital_signs_order", defaultSettingsOrder(context, "VitalSignsOrder"));
        return defaults;
    }

    @SuppressWarnings("unchecked")
    private String defaultSettingsOrder(Context context, String name) throws Exception {
        Object order = singleton(context, "settings." + name);
        return String.join(",", (List<String>) invoke(order, "parse", String.class, null));
    }

    private void seedPortableSettings(Context context) throws Exception {
        JSONObject fixture =
                new JSONObject(
                        new String(
                                Base64.decode(arguments.getString("fixture"), Base64.URL_SAFE),
                                StandardCharsets.UTF_8));
        stopCurrentMonitoring(context);
        SharedPreferences.Editor editor =
                context.getSharedPreferences(SETTINGS, 0)
                        .edit()
                        .remove("battery_current_multiplier_detection_pending");
        for (Iterator<String> keys = fixture.keys(); keys.hasNext(); ) {
            String key = keys.next();
            Object value = fixture.get(key);
            if (value instanceof Boolean) editor.putBoolean(key, (Boolean) value);
            else if (value instanceof Integer) editor.putInt(key, (Integer) value);
            else if (value instanceof String) editor.putString(key, (String) value);
            else if (value instanceof JSONArray) {
                JSONArray values = (JSONArray) value;
                HashSet<String> set = new HashSet<>();
                for (int i = 0; i < values.length(); i++) set.add(values.getString(i));
                editor.putStringSet(key, set);
            } else throw new IllegalArgumentException("Unsupported fixture value for " + key);
        }
        require(editor.commit(), "Could not seed portable settings");
    }

    private void seedBackupData(Context context) throws Exception {
        stopCurrentMonitoring(context);
        require(
                context.getSharedPreferences(SETTINGS, 0)
                        .edit()
                        .putString("temperature_unit", "fahrenheit")
                        .putString("autostart", "never")
                        .putBoolean("enable_logging", false)
                        .putString("max_log_age", "-1")
                        .putString("ui_brightness", "Dark")
                        .putString("charging_target_mode", "custom")
                        .putInt("custom_charging_target", 87)
                        .putInt("discharging_target", 13)
                        .putString("battery_current_multiplier", "1")
                        .commit(),
                "Current backup settings seed failed");
        replaceCurrentAlarms(context, false, false);
        replaceCurrentLogs(context, false, false);
        require(
                context.getSharedPreferences("predictor_sp_store", 0)
                        .edit()
                        .clear()
                        .putFloat("key_ave_discharge", 456789f)
                        .putFloat("key_ave_recharge_ac", 123456f)
                        .putFloat("key_ave_recharge_wl", 234567f)
                        .putFloat("key_ave_recharge_usb", 345678f)
                        .putInt("key_predictor_state_version", 2)
                        .commit(),
                "Current predictor seed failed");
    }

    private void seedSentinelData(Context context) throws Exception {
        seedBackupData(context);
        require(
                context.getSharedPreferences(SETTINGS, 0)
                        .edit()
                        .putString("temperature_unit", "celsius")
                        .putBoolean("enable_logging", false)
                        .putString("max_log_age", "24")
                        .putString("icon_content", "percentage")
                        .putBoolean("show_icon_unit", false)
                        .commit(),
                "Sentinel settings seed failed");
        replaceCurrentAlarms(context, true, false);
        replaceCurrentLogs(context, true, false);
        require(
                context.getSharedPreferences("predictor_sp_store", 0)
                        .edit()
                        .putFloat("key_ave_recharge_ac", 999999f)
                        .commit(),
                "Sentinel predictor seed failed");
    }

    private void replaceCurrentAlarms(Context context, boolean sentinel, boolean empty)
            throws Exception {
        Object database = construct(context, "alarms.AlarmDatabase");
        try {
            java.lang.reflect.Constructor<?> record =
                    type(context, "alarms.AlarmRecord")
                            .getConstructor(boolean.class, String.class, String.class);
            List<?> alarms =
                    empty
                            ? Collections.emptyList()
                            : sentinel
                                    ? Collections.singletonList(
                                            record.newInstance(false, "temp_rises", "444"))
                                    : Arrays.asList(
                                            record.newInstance(true, "charge_rises", "83"),
                                            record.newInstance(false, "charge_drops", "17"));
            require(
                    Boolean.TRUE.equals(invoke(database, "replaceAllAlarms", List.class, alarms)),
                    "Current alarm persistence failed");
        } finally {
            invoke(database, "close");
        }
    }

    private void replaceCurrentLogs(Context context, boolean sentinel, boolean empty)
            throws Exception {
        Object database = construct(context, "logs.LogDatabase");
        try {
            java.lang.reflect.Constructor<?> record =
                    type(context, "logs.LogRecord")
                            .getConstructor(
                                    int.class,
                                    Integer.class,
                                    long.class,
                                    Integer.class,
                                    Integer.class,
                                    Long.class,
                                    Long.class);
            List<?> logs =
                    empty
                            ? Collections.emptyList()
                            : sentinel
                                    ? Collections.singletonList(
                                            record.newInstance(
                                                    3, 33, 1710000000000L, 299, 3999, null, null))
                                    : Arrays.asList(
                                            record.newInstance(
                                                    3,
                                                    72,
                                                    1700000000000L,
                                                    287,
                                                    4011,
                                                    -120000L,
                                                    2100000L),
                                            record.newInstance(
                                                    3,
                                                    71,
                                                    1700000060000L,
                                                    291,
                                                    4007,
                                                    -140000L,
                                                    2070000L));
            invoke(database, "replaceAllLogs", List.class, logs);
        } finally {
            invoke(database, "close");
        }
    }

    private void fireExportAlarm(Context context) throws Exception {
        SharedPreferences settings = context.getSharedPreferences(SETTINGS, 0);
        String key = "next_auto_log_export_time";
        long previous = settings.getLong(key, 0);
        long interval =
                TimeUnit.HOURS.toMillis(
                        Long.parseLong(settings.getString("auto_log_export_frequency", "0")));
        PendingIntent alarm =
                PendingIntent.getBroadcast(
                        context,
                        3084,
                        new Intent(context, type(context, "logs.AutoLogExportReceiver")),
                        PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        require(alarm != null, "Missing automatic export PendingIntent");
        long start = System.currentTimeMillis();
        require(previous > start && previous <= start + interval, "Invalid export schedule");

        // Consume the one-shot alarm and deliver its existing intent without advancing device time.
        context.getSystemService(AlarmManager.class).cancel(alarm);
        alarm.send();
        long deadline = SystemClock.elapsedRealtime() + 10000;
        do {
            long next = settings.getLong(key, 0);
            if (next != previous
                    && next >= start + interval
                    && next <= System.currentTimeMillis() + interval) {
                // apply() exposes the new schedule in memory first. An empty commit waits for
                // pending writes before finishing instrumentation terminates the app process.
                require(settings.edit().commit(), "Pending export preferences failed to persist");
                return;
            }
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Export receiver did not schedule the next interval");
    }

    private void seedComponentHistory(Context context) throws Exception {
        long time = Long.parseLong(arguments.getString("componentHistoryTime"));
        Class<?> channelType = type(context, "monitoring.power.PowerMonitorChannel");
        java.lang.reflect.Constructor<?> channel =
                channelType.getConstructor(int.class, String.class, String.class);
        Object rail = channel.newInstance(1, "Fixture rail, \"GPU\"", null);
        Object subsystem = channel.newInstance(0, "Fixture radio", null);
        java.lang.reflect.Constructor<?> observation =
                type(context, "monitoring.power.PowerMonitorObservation")
                        .getConstructor(
                                channelType,
                                String.class,
                                long.class,
                                long.class,
                                long.class,
                                Long.class,
                                Long.class);
        long energy = 9_007_199_254_740_993L;
        Object firstRail =
                observation.newInstance(
                        rail, "fixture-rail", energy, 10_000L, time - 3_000, null, null);
        Object firstSubsystem =
                observation.newInstance(
                        subsystem, "fixture-radio", 0L, 10_000L, time - 3_000, null, null);
        Object laterRail =
                observation.newInstance(
                        rail,
                        "fixture-rail",
                        energy + 240_000L,
                        12_000L,
                        time - 1_000,
                        2_000L,
                        240_000L);
        java.lang.reflect.Constructor<?> record =
                type(context, "logs.LogRecord")
                        .getConstructor(
                                int.class,
                                Integer.class,
                                long.class,
                                Integer.class,
                                Integer.class,
                                Long.class,
                                Long.class,
                                List.class,
                                boolean.class,
                                String.class,
                                String.class,
                                Integer.class,
                                Boolean.class);
        Object first =
                record.newInstance(
                        3,
                        72,
                        time,
                        287,
                        4011,
                        -120000L,
                        2100000L,
                        Arrays.asList(firstSubsystem, firstRail),
                        false,
                        null,
                        "BatteryManager / BATTERY_PROPERTY_CURRENT_NOW",
                        1,
                        true);
        Object second =
                record.newInstance(
                        3,
                        71,
                        time,
                        291,
                        4007,
                        -140000L,
                        2070000L,
                        Collections.singletonList(laterRail),
                        true,
                        null,
                        "/sys/class/power_supply/battery/current_now",
                        -10,
                        false);
        Object database = construct(context, "logs.LogDatabase");
        try {
            if ("appendComponentHistory".equals(arguments.getString("phase"))) {
                Class<?> sequence = context.getClassLoader().loadClass("kotlin.sequences.Sequence");
                Object newRecord =
                        Proxy.newProxyInstance(
                                context.getClassLoader(),
                                new Class<?>[] {sequence},
                                (proxy, method, args) ->
                                        Collections.singletonList(second).iterator());
                invoke(database, "addLogs", sequence, newRecord);
            } else {
                List<?> records =
                        arguments.containsKey("firstComponentRecordOnly")
                                ? Collections.singletonList(first)
                                : Arrays.asList(first, second);
                invoke(database, "replaceAllLogs", List.class, records);
            }
        } finally {
            invoke(database, "close");
        }
    }

    private JSONArray componentHistorySnapshot(Context context) throws Exception {
        JSONArray samples = new JSONArray();
        File path = context.getDatabasePath("logs.db");
        if (!path.isFile()) return samples;
        try (SQLiteDatabase database =
                        SQLiteDatabase.openDatabase(
                                path.getPath(), null, SQLiteDatabase.OPEN_READONLY);
                Cursor rows =
                        database.rawQuery(
                                "SELECT l.charge,p.monitor_type,p.monitor_name,p.discriminator,p.segment,p.energy_uj,"
                                        + "p.source_elapsed_ms,p.source_time_ms,p.interval_ms,p.interval_uj "
                                        + "FROM power_monitor_observations p JOIN logs l ON p.log_id=l._id "
                                        + "ORDER BY l.time,l._id,p.monitor_type,p.monitor_name",
                                null)) {
            while (rows.moveToNext()) {
                JSONObject sample =
                        new JSONObject()
                                .put("logCharge", rows.getInt(0))
                                .put("type", rows.getInt(1))
                                .put("name", rows.getString(2))
                                .put("segment", rows.getString(4))
                                .put("energyMicroJoules", rows.getLong(5))
                                .put("sourceElapsedMillis", rows.getLong(6))
                                .put("sourceTimeMillis", rows.getLong(7));
                if (!rows.isNull(3)) sample.put("discriminator", rows.getString(3));
                if (!rows.isNull(8)) sample.put("intervalMillis", rows.getLong(8));
                if (!rows.isNull(9)) sample.put("intervalMicroJoules", rows.getLong(9));
                samples.put(sample);
            }
        }
        return samples;
    }

    private void writeDesired(Context context, boolean running) throws Exception {
        require(
                Boolean.TRUE.equals(
                        invoke(
                                singleton(context, "monitoring.MonitoringDesiredState"),
                                "write",
                                new Class<?>[] {Context.class, boolean.class},
                                context,
                                running)),
                "Could not persist monitoring desire " + running);
    }

    private void stopCurrentMonitoring(Context context) throws Exception {
        writeDesired(context, false);
        Object watchdog =
                type(context, "monitoring.BackgroundServiceWatchdog")
                        .getField("Companion")
                        .get(null);
        invoke(watchdog, "cancel", Context.class, context);
        stopService(context);
        require(
                Boolean.FALSE.equals(
                        invoke(
                                singleton(context, "monitoring.MonitoringDesiredState"),
                                "read",
                                Context.class,
                                context)),
                "Monitoring desire remained active after stop");
    }

    private void startMonitoringForAlarm(Context context) throws Exception {
        stopCurrentMonitoring(context);
        require(
                context.getSharedPreferences(SETTINGS, 0)
                        .edit()
                        .putBoolean("enable_logging", true)
                        .putString("max_log_age", "-1")
                        .putString("autostart", "always")
                        .commit(),
                "Alarm monitoring settings seed failed");
        replaceCurrentAlarms(context, false, true);
        replaceCurrentLogs(context, false, true);
        NotificationManager notifications =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        require(notifications != null, "Notification service is unavailable");
        notifications.cancelAll();
        writeDesired(context, true);
        startService(context);
    }

    private void alarmFailure(Context context, boolean install) throws Exception {
        try (SQLiteDatabase database =
                SQLiteDatabase.openDatabase(
                        context.getDatabasePath("alarms.db").getPath(),
                        null,
                        SQLiteDatabase.OPEN_READWRITE)) {
            database.execSQL(
                    install
                            ? "CREATE TRIGGER e2e_fail_restore BEFORE INSERT ON alarms BEGIN SELECT RAISE(ABORT, 'injected alarm failure'); END"
                            : "DROP TRIGGER IF EXISTS e2e_fail_restore");
        }
    }

    private JSONArray alarmSnapshot(Context context) throws Exception {
        JSONArray result = new JSONArray();
        if (!context.getDatabasePath("alarms.db").isFile()) return result;
        try (SQLiteDatabase database =
                        SQLiteDatabase.openDatabase(
                                context.getDatabasePath("alarms.db").getPath(),
                                null,
                                SQLiteDatabase.OPEN_READONLY);
                Cursor rows =
                        database.rawQuery(
                                "SELECT enabled,type,threshold FROM alarms ORDER BY _id", null)) {
            while (rows.moveToNext())
                result.put(
                        new JSONObject()
                                .put("enabled", rows.getInt(0) == 1)
                                .put("type", rows.getString(1))
                                .put("threshold", rows.getString(2)));
        }
        return result;
    }

    private JSONArray logSnapshot(Context context) throws Exception {
        JSONArray result = new JSONArray();
        if (!context.getDatabasePath("logs.db").isFile()) return result;
        try (SQLiteDatabase database =
                        SQLiteDatabase.openDatabase(
                                context.getDatabasePath("logs.db").getPath(),
                                null,
                                SQLiteDatabase.OPEN_READONLY);
                Cursor rows = database.rawQuery("SELECT * FROM logs ORDER BY time,_id", null)) {
            while (rows.moveToNext()) {
                JSONObject record = new JSONObject();
                for (String column :
                        new String[] {
                            "status",
                            "charge",
                            "time",
                            "temperature",
                            "voltage",
                            "current",
                            "remaining_charge_uah"
                        }) {
                    int index = rows.getColumnIndex(column);
                    record.put(
                            column,
                            index < 0 || rows.isNull(index)
                                    ? JSONObject.NULL
                                    : rows.getLong(index));
                }
                int source = rows.getColumnIndex("current_source");
                if (source >= 0 && !rows.isNull(source)) {
                    record.put("current_source", rows.getString(source));
                }
                int multiplier = rows.getColumnIndex("current_multiplier");
                if (multiplier >= 0 && !rows.isNull(multiplier)) {
                    record.put("current_multiplier", rows.getInt(multiplier));
                }
                int automatic = rows.getColumnIndex("current_multiplier_auto");
                if (automatic >= 0 && !rows.isNull(automatic)) {
                    record.put("current_multiplier_auto", rows.getInt(automatic));
                }
                int warning = rows.getColumnIndex("charge_warning");
                if (warning >= 0 && !rows.isNull(warning)) {
                    record.put("charge_warning", rows.getInt(warning));
                }
                result.put(record);
            }
        }
        return result;
    }

    private JSONObject snapshot(Context context) throws Exception {
        boolean desired;
        try {
            desired =
                    Boolean.TRUE.equals(
                            invoke(
                                    singleton(context, "monitoring.MonitoringDesiredState"),
                                    "read",
                                    Context.class,
                                    context));
        } catch (ClassNotFoundException historicalVersion) {
            desired =
                    context.getSharedPreferences("sp_store_main", 0)
                            .getBoolean("serviceDesired", false);
        }
        return new JSONObject()
                .put("settings", new JSONObject(context.getSharedPreferences(SETTINGS, 0).getAll()))
                .put(
                        "main",
                        new JSONObject(context.getSharedPreferences("sp_store_main", 0).getAll()))
                .put(
                        "predictor",
                        new JSONObject(
                                context.getSharedPreferences("predictor_sp_store", 0).getAll()))
                .put("alarms", alarmSnapshot(context))
                .put("logs", logSnapshot(context))
                .put("monitoringDesired", desired);
    }

    private Class<?> type(Context context, String name) throws Exception {
        return context.getClassLoader().loadClass(APP + "." + name);
    }

    private Object singleton(Context context, String name) throws Exception {
        return type(context, name).getField("INSTANCE").get(null);
    }

    private Object construct(Context context, String name) throws Exception {
        return type(context, name).getConstructor(Context.class).newInstance(context);
    }

    private static Object invoke(Object target, String name, Class<?> argumentType, Object argument)
            throws Exception {
        return invoke(target, name, new Class<?>[] {argumentType}, argument);
    }

    private static Object invoke(Object target, String name, Class<?>[] types, Object... arguments)
            throws Exception {
        Method method = target.getClass().getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(target, arguments);
    }

    private static Object invoke(Object target, String name) throws Exception {
        return invoke(target, name, new Class<?>[0]);
    }

    private static void write(File directory, String name, String value) throws Exception {
        Files.write(
                new File(directory, PREFIX + name).toPath(),
                value.getBytes(StandardCharsets.UTF_8));
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 255));
        return result.toString();
    }
}
