# FragmentManager restores the class names stored by the previous installation.
-keep,allowshrinking,allowoptimization class codes.swistak.batterymonitor.** extends androidx.fragment.app.Fragment

# These values can cross an app update in a Compose saved-state Bundle.
-keep,allowshrinking,allowoptimization enum codes.swistak.batterymonitor.alarms.AlarmPlayback
-keep,allowshrinking,allowoptimization enum codes.swistak.batterymonitor.alarms.AlarmVolumeCategory
-keep,allowshrinking,allowoptimization enum codes.swistak.batterymonitor.ui.alarms.AlarmChannelSaveAction
-keep,allowshrinking,allowoptimization enum codes.swistak.batterymonitor.logs.LogExportFormat
-keep,allowshrinking,allowoptimization enum codes.swistak.batterymonitor.logs.HistoryComponentQuantity
-keep,allowshrinking,allowoptimization enum codes.swistak.batterymonitor.ui.history.ChartScaleMode
-keep,allowshrinking,allowoptimization enum codes.swistak.batterymonitor.ui.history.ChartDrawingStyle
-keep,allowshrinking,allowoptimization enum codes.swistak.batterymonitor.ui.history.ChartValueScale

# Java serialization looks up fields by name, even when their getters are inlined.
-keep class codes.swistak.batterymonitor.ui.settings.SettingsOrderItem {
    private static final long serialVersionUID;
    !static <fields>;
}
