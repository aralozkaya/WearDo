package org.aralozkaya.weardo.shared.sync

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * Clean-room helper for launching DAVx5 account setup without accessing AccountManager passwords.
 */
object Davx5SetupHelper {
    const val DAVX5_PACKAGE = "at.bitfire.davdroid"
    const val LOGIN_ACTIVITY = "at.bitfire.davdroid.ui.setup.LoginActivity"

    fun buildLoginIntent(
        serverUrl: String,
        username: String,
        password: String,
    ): Intent = Intent().apply {
        component = ComponentName(DAVX5_PACKAGE, LOGIN_ACTIVITY)
        putExtra("url", serverUrl.trim())
        putExtra("username", username)
        putExtra("password", password)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun isDavx5Installed(context: Context): Boolean {
        val pm = context.packageManager
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(DAVX5_PACKAGE, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(DAVX5_PACKAGE, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun launchDavx5Login(
        context: Context,
        serverUrl: String,
        username: String,
        password: String,
    ): Boolean {
        val intent = buildLoginIntent(serverUrl, username, password)
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
