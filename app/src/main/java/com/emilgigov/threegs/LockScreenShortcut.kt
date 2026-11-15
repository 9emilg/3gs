package com.emilgigov.threegs

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import org.json.JSONObject

/**
 * Keeps the HyperOS lock-screen camera button pointed at 3GS. The system rebuilds that shortcut from
 * Xiaomi's camera when the lock screen starts, so it has to be set again after every boot. This only
 * does anything once WRITE_SECURE_SETTINGS has been granted over adb, and only touches the shortcut
 * while it is the camera one, so picking something else in Xiaomi's editor is respected.
 */
object LockScreenShortcut {

    private const val KEY = "keyguard_shortcut_right"

    fun apply(context: Context) {
        if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) return
        try {
            val current = Settings.Secure.getString(context.contentResolver, KEY) ?: return
            val shortcut = JSONObject(current)
            if (shortcut.optString("tag") != "CAMERA_CAPTURE" || shortcut.optString("targetPackage") == context.packageName) return
            shortcut.put("targetPackage", context.packageName)
            shortcut.put("targetClass", MainActivity::class.java.name)
            // An overlay entry is used as stored; anything else is rebuilt from the camera app at boot.
            shortcut.put("isOverlay", true)
            Settings.Secure.putString(context.contentResolver, KEY, shortcut.toString())
        } catch (e: Exception) {
            Log.w("3GS", "could not update the lock-screen shortcut", e)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        Thread {
            LockScreenShortcut.apply(context)
            // The lock screen can still be finishing its own start-up at this point.
            Thread.sleep(8000)
            LockScreenShortcut.apply(context)
            pending.finish()
        }.start()
    }
}
