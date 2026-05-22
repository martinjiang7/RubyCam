package com.example.voicecamera

import android.content.Context
import android.provider.Settings

/** Stable LAN hostname and HTTPS port for remote file transfer. */
object LanTransferHost {
    const val HTTPS_PORT = 8443
    private const val PREFS_NAME = "voicecamera_prefs"
    private const val PREF_LAN_HOSTNAME = "lan_transfer_hostname"

    /** mDNS hostname persisted per install, e.g. `voicecamera-a1b2.local`. */
    fun hostname(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getString(PREF_LAN_HOSTNAME, null)?.let { return it }
        val id = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "0000"
        val suffix =
            id
                .takeLast(4)
                .lowercase()
                .filter { it.isLetterOrDigit() }
                .padStart(4, '0')
        val host = "voicecamera-$suffix.local"
        prefs.edit().putString(PREF_LAN_HOSTNAME, host).apply()
        return host
    }

    fun httpsUrl(hostname: String, port: Int = HTTPS_PORT): String = "https://$hostname:$port/"

    fun httpsUrlForIp(ip: String, port: Int = HTTPS_PORT): String = "https://$ip:$port/"
}
