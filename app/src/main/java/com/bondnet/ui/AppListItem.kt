package com.bondnet.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AppListItem(
    val packageName: String,
    val label: String,
    val icon: Drawable?,
    val isSystem: Boolean
)

suspend fun loadApps(context: Context): List<AppListItem> = withContext(Dispatchers.IO) {
    val pm = context.packageManager

    // Query by CATEGORY_LAUNCHER — this is exactly how the launcher finds apps to show.
    // More reliable than getLaunchIntentForPackage on Samsung/One UI.
    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val launcherPackages = pm.queryIntentActivities(launcherIntent, 0)
        .map { it.activityInfo.packageName }
        .toSet()

    launcherPackages.mapNotNull { pkg ->
        runCatching {
            val info = pm.getApplicationInfo(pkg, 0)
            AppListItem(
                packageName = pkg,
                label       = pm.getApplicationLabel(info).toString(),
                icon        = runCatching { pm.getApplicationIcon(pkg) }.getOrNull(),
                isSystem    = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            )
        }.getOrNull()
    }.sortedWith(compareBy({ it.isSystem }, { it.label.lowercase() }))
}
