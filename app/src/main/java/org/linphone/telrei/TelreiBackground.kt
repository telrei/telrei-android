/*
 * Telrei background ringing helper.
 *
 * This file is part of the Telrei Android app, a modified version of linphone-android.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.telrei

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.UiThread
import java.util.Locale
import org.linphone.R
import org.linphone.core.tools.Log

/**
 * Telrei does not use Google push. The app stays connected with a foreground service,
 * so Android must be told not to put it to sleep, or calls will not ring.
 */
object TelreiBackground {
    private const val TAG = "[Telrei Background]"
    private const val PREFS = "telrei_background"
    private const val KEY_SAMSUNG_SHOWN = "samsung_hint_shown"

    // Ask at most once each time the app is opened, never in a loop
    private var askedThisRun = false

    @UiThread
    fun check(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return

        val power = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!power.isIgnoringBatteryOptimizations(activity.packageName)) {
            if (askedThisRun) return
            askedThisRun = true
            try {
                AlertDialog.Builder(activity)
                    .setTitle(R.string.telrei_battery_title)
                    .setMessage(R.string.telrei_battery_message)
                    .setNegativeButton(R.string.telrei_battery_later, null)
                    .setPositiveButton(R.string.telrei_battery_allow) { _, _ ->
                        requestBatteryExemption(activity)
                    }
                    .show()
            } catch (e: Exception) {
                Log.e("$TAG Can't show battery dialog: $e")
            }
            return
        }

        if (Build.MANUFACTURER.lowercase(Locale.US) != "samsung") return
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SAMSUNG_SHOWN, false)) return
        prefs.edit().putBoolean(KEY_SAMSUNG_SHOWN, true).apply()
        try {
            AlertDialog.Builder(activity)
                .setTitle(R.string.telrei_samsung_title)
                .setMessage(R.string.telrei_samsung_message)
                .setNegativeButton(R.string.telrei_battery_later, null)
                .setPositiveButton(R.string.telrei_samsung_open) { _, _ ->
                    openSamsungBatterySettings(activity)
                }
                .show()
        } catch (e: Exception) {
            Log.e("$TAG Can't show Samsung dialog: $e")
        }
    }

    @SuppressLint("BatteryLife")
    @UiThread
    private fun requestBatteryExemption(activity: Activity) {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            intent.data = Uri.parse("package:${activity.packageName}")
            activity.startActivity(intent)
        } catch (e: Exception) {
            Log.w("$TAG Direct battery request not available ($e), opening the settings list")
            try {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                Log.e("$TAG Can't open battery settings: $e2")
            }
        }
    }

    @UiThread
    private fun openSamsungBatterySettings(activity: Activity) {
        val candidates = arrayListOf<Intent>()
        candidates.add(
            Intent().setComponent(
                ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.sm.battery.ui.BatteryActivity"
                )
            )
        )
        candidates.add(
            Intent().setComponent(
                ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.sm.ui.battery.BatteryActivity"
                )
            )
        )
        candidates.add(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
        candidates.add(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(
                Uri.parse("package:${activity.packageName}")
            )
        )
        for (intent in candidates) {
            try {
                activity.startActivity(intent)
                return
            } catch (e: Exception) {
                Log.w("$TAG Can't open [$intent]: $e")
            }
        }
    }
}
