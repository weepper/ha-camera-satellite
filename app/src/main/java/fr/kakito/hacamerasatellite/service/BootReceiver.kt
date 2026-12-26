package fr.kakito.hacamerasatellite.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import fr.kakito.hacamerasatellite.config.SettingsStore

/**
 * Boot autostart ("where the OS allows it"): on BOOT_COMPLETED /
 * MY_PACKAGE_REPLACED, restart the service if the user enabled autostart
 * and the runtime permissions are already granted.
 *
 * Caveats (documented in the README): Android 12+ restricts FGS starts
 * from the background, Android 15 restricts camera/mic FGS from boot
 * receivers specifically (we targetSdk 34 partly for this), and many OEMs
 * kill anything not whitelisted in battery settings. Failure here must
 * never crash the boot process — we log and give up quietly.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        try {
            val settings = SettingsStore.load(context)
            if (!settings.autostartOnBoot) return
            val granted = context.checkSelfPermission(android.Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Log.w(TAG, "autostart skipped: camera permission not granted")
                return
            }
            val serviceIntent = SatelliteService.startIntent(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            Log.i(TAG, "autostart requested on $action")
        } catch (t: Throwable) {
            Log.w(TAG, "autostart failed (${t.javaClass.simpleName}); continuing boot")
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
