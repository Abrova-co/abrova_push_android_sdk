package ir.abrova.push.sdk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.pm.PackageInfoCompat
import ir.abrova.push.sdk.internal.SavedConnection

/**
 * Receives broadcast when the app is updated.
 * Starts the connection again and triggers re-registration to refresh the device token.
 */
class AppUpdateReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "AppUpdate"
        private const val PREFS_NAME = "abrova_push_prefs"
        private const val KEY_LAST_VERSION = "last_app_version"
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null) return

        when (intent?.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Log.d(TAG, "====== APP UPDATED ======")
                handleAppUpdate(context)
                Log.d(TAG, "=========================")
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                Log.d(TAG, "====== BOOT COMPLETED ======")
                checkVersionChange(context)
                Log.d(TAG, "============================")
            }
        }
    }

    private fun handleAppUpdate(context: Context) {
        Log.d(TAG, "App was updated - marking for re-registration")

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // Store current version
        val currentVersion = getAppVersion(context)
        val lastVersion = prefs.getString(KEY_LAST_VERSION, null)

        Log.d(TAG, "Last version: $lastVersion")
        Log.d(TAG, "Current version: $currentVersion")

        // Mark that re-registration is needed
        prefs.edit()
            .putBoolean("needs_reregistration", true)
            .putString(KEY_LAST_VERSION, currentVersion)
            .apply()

        // The update stopped the app and its connection: start it again, the app need not be opened
        SavedConnection.start(context)
    }

    private fun checkVersionChange(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val currentVersion = getAppVersion(context)
        val lastVersion = prefs.getString(KEY_LAST_VERSION, null)

        Log.d(TAG, "Boot check - Last version: $lastVersion, Current: $currentVersion")

        if (lastVersion != null && lastVersion != currentVersion) {
            Log.d(TAG, "Version changed during boot - marking for re-registration")
            prefs.edit()
                .putBoolean("needs_reregistration", true)
                .putString(KEY_LAST_VERSION, currentVersion)
                .apply()
        }

        SavedConnection.start(context)
    }

    private fun getAppVersion(context: Context): String {
        return try {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            // PackageInfo.longVersionCode needs Android 9: below it, every update of the app ended in a crash here
            "${packageInfo.versionName}-${PackageInfoCompat.getLongVersionCode(packageInfo)}"
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get app version: ${e.message}")
            "unknown"
        }
    }
}
