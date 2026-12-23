package codes.swistak.batterymonitor.e2ehelper;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import dalvik.system.PathClassLoader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;

final class FixtureContext extends ContextWrapper {
    private final ClassLoader loader;
    private final Resources resources;

    FixtureContext(Context target, Context helper) throws Exception {
        super(target);
        File file = new File(target.getCodeCacheDir(), "e2e-fixtures.apk");
        Files.deleteIfExists(file.toPath());
        try (InputStream input = helper.getAssets().open("app-debug.apk");
                FileOutputStream output = new FileOutputStream(file)) {
            if (!file.setReadOnly()) throw new IllegalStateException("Cannot seal fixture APK");
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
        String path = file.getAbsolutePath();
        loader = new PathClassLoader(path, Context.class.getClassLoader());
        PackageManager manager = target.getPackageManager();
        PackageInfo archive = manager.getPackageArchiveInfo(path, 0);
        if (archive == null
                || archive.applicationInfo == null
                || !target.getPackageName().equals(archive.packageName)) {
            throw new IllegalStateException("Invalid fixture APK");
        }
        archive.applicationInfo.sourceDir = path;
        archive.applicationInfo.publicSourceDir = path;
        resources = manager.getResourcesForApplication(archive.applicationInfo);
    }

    @Override
    public ClassLoader getClassLoader() {
        return loader;
    }

    @Override
    public Resources getResources() {
        return resources;
    }
}
