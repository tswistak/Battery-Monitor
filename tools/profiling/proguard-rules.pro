# ShellCollectorProbe.java runs from a separate DEX against the installed profile APK.
-keep,allowoptimization class codes.swistak.batterymonitor.privileged.PrivilegedAccess {
    public static final *** INSTANCE;
    public void setEnabled(codes.swistak.batterymonitor.settings.PrivilegedAccessSettings);
    public codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot readBatterySnapshot();
}
-keep,allowoptimization class codes.swistak.batterymonitor.settings.PrivilegedAccessSettings {
    public <init>();
    public <init>(boolean,boolean,boolean);
}
-keep,allowoptimization class codes.swistak.batterymonitor.advancedstats.AdvancedBatterySnapshot {
    public boolean hasStats();
    public java.lang.String getAccessMethod();
    public int getRemoteUid();
    public android.os.Bundle toBundle();
}
