package com.sumit.connector

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast

/** Permission checks/requests and system screens shared by the Home and Settings screens. */
object Setup {
    private val photosPermission =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

    fun hasPhotos(c: Context) = ConnectorService.hasMediaPermission(c)

    fun hasNotifications(c: Context) = Build.VERSION.SDK_INT < 33 ||
        c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun hasBackground(c: Context) =
        c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName)

    fun missingCount(c: Context) = listOf(hasPhotos(c), hasNotifications(c), hasBackground(c)).count { !it }

    /** Asks for photos + notifications at once (first launch). */
    fun requestMissing(a: Activity, prefs: Prefs) = request(a, prefs, buildList {
        if (!hasPhotos(a)) add(photosPermission)
        if (!hasNotifications(a)) add(Manifest.permission.POST_NOTIFICATIONS)
    }, openSettingsIfDenied = false)

    fun requestPhotos(a: Activity, prefs: Prefs) = request(a, prefs, listOf(photosPermission), true)

    fun requestNotifications(a: Activity, prefs: Prefs) =
        request(a, prefs, listOf(Manifest.permission.POST_NOTIFICATIONS), true)

    private fun request(a: Activity, prefs: Prefs, perms: List<String>, openSettingsIfDenied: Boolean) {
        if (perms.isEmpty()) return
        // Android stops showing the dialog after two denials; send the user to settings instead.
        if (openSettingsIfDenied && perms.none(a::shouldShowRequestPermissionRationale) && prefs.askedBefore) {
            openAppInfo(a)
            return
        }
        prefs.askedBefore = true
        a.requestPermissions(perms.toTypedArray(), 1)
    }

    fun openBackgroundSettings(a: Activity) {
        // No special permission needed: Bridge's App info page has "App battery usage" → Unrestricted.
        openAppInfo(a)
        Toast.makeText(a, "Tap “App battery usage” → choose “Unrestricted”", Toast.LENGTH_LONG).show()
    }

    private fun openAppInfo(a: Activity) =
        a.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.packageName}")))

    fun openDownloads(a: Activity) {
        try {
            a.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(a, "Open your Files app → Downloads → Bridge", Toast.LENGTH_LONG).show()
        }
    }
}
