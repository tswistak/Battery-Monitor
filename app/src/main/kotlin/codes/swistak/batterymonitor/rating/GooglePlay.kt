/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.rating

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.net.toUri
import codes.swistak.batterymonitor.BuildConfig

private const val PLAY_STORE_PACKAGE = "com.android.vending"

internal fun isGooglePlayInstall(context: Context): Boolean = runCatching {
    val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
    } else {
        @Suppress("DEPRECATION")
        context.packageManager.getInstallerPackageName(context.packageName)
    }
    installer == PLAY_STORE_PACKAGE
}.getOrDefault(false)

internal fun openPlayListing(context: Context): Boolean {
    val listing = "https://play.google.com/store/apps/details?id=${BuildConfig.PLAY_APPLICATION_ID}".toUri()
    return listOf(PLAY_STORE_PACKAGE, null).any { target ->
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, listing).setPackage(target))
        }.isSuccess
    }
}
