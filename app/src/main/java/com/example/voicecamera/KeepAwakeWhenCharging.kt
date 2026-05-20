package com.example.voicecamera

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.view.WindowManager

/**
 * Keeps the activity window awake while the activity is in the foreground and external power
 * is connected (USB, AC, or wireless). Clears [WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON]
 * when backgrounded or on battery only.
 */
class KeepAwakeWhenCharging(private val activity: Activity) {

    private var resumed = false
    private var receiverRegistered = false

    private val powerReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                applyKeepAwake()
            }
        }

    fun onResume() {
        resumed = true
        registerPowerReceiver()
        applyKeepAwake()
    }

    fun onPause() {
        resumed = false
        unregisterPowerReceiver()
        applyKeepAwake()
    }

    private fun registerPowerReceiver() {
        if (receiverRegistered) return
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            activity.registerReceiver(powerReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun unregisterPowerReceiver() {
        if (!receiverRegistered) return
        try {
            activity.unregisterReceiver(powerReceiver)
        } catch (_: IllegalArgumentException) {
            // already unregistered
        }
        receiverRegistered = false
    }

    private fun isPowerConnected(): Boolean {
        val bm = activity.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        if (bm != null && bm.isCharging) return true
        val sticky =
            activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return false
        val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun applyKeepAwake() {
        val keepOn = resumed && isPowerConnected()
        if (keepOn) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
}
