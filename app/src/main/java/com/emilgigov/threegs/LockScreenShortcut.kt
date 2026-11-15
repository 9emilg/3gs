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
            Settings.Secure.putString(context.contentResolver, KEY, shortcut.toString())
        } catch (e: Exception) {
            Log.w("3GS", "could not update the lock-screen shortcut", e)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return
        val pending = goAsync()
        Thread {
            // The lock screen rebuilds the shortcut while it starts, and can still be doing so now.
            // A receiver gets about ten seconds, so: now, and twice more inside that.
            LockScreenShortcut.apply(context)
            Thread.sleep(4000)
            LockScreenShortcut.apply(context)
            Thread.sleep(4000)
            LockScreenShortcut.apply(context)
            pending.finish()
        }.start()
    }
}
