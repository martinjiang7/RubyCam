package com.example.voicecamera

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.net.InetAddress
import java.util.Hashtable
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/**
 * Publishes `_https._tcp` on the LAN with a stable `.local` hostname via multicast DNS (JmDNS),
 * plus [NsdManager] registration for on-device service discovery.
 */
class LanMdnsAdvertiser(
    private val context: Context,
) {
    private var jmdns: JmDNS? = null
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start(hostname: String, port: Int, bindAddress: InetAddress) {
        stop()
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock =
                wm.createMulticastLock("voicecamera-mdns").apply {
                    setReferenceCounted(true)
                    acquire()
                }
            val hostLabel = hostname.removeSuffix(".local")
            jmdns = JmDNS.create(bindAddress, hostLabel)
            val props = Hashtable<String, String>()
            val info =
                ServiceInfo.create(
                    "_https._tcp.local.",
                    "VoiceCamera",
                    port,
                    0,
                    0,
                    props,
                )
            jmdns?.registerService(info)
            registerNsd(port)
            Log.i(TAG, "mDNS registered $hostname:$port on ${bindAddress.hostAddress}")
        } catch (e: Exception) {
            Log.w(TAG, "mDNS registration failed", e)
            stop()
        }
    }

    private fun registerNsd(port: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN) return
        try {
            val mgr = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
            val listener =
                object : NsdManager.RegistrationListener {
                    override fun onServiceRegistered(info: NsdServiceInfo) {
                        Log.i(TAG, "NSD registered ${info.serviceName}")
                    }

                    override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                        Log.w(TAG, "NSD registration failed code=$errorCode")
                    }

                    override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

                    override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                        Log.w(TAG, "NSD unregistration failed code=$errorCode")
                    }
                }
            nsdManager = mgr
            nsdListener = listener
            val serviceInfo =
                NsdServiceInfo().apply {
                    serviceName = "VoiceCamera"
                    serviceType = "_https._tcp."
                    setPort(port)
                }
            mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "NSD register failed", e)
            nsdManager = null
            nsdListener = null
        }
    }

    fun stop() {
        val mgr = nsdManager
        val listener = nsdListener
        if (mgr != null && listener != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            try {
                mgr.unregisterService(listener)
            } catch (e: Exception) {
                Log.w(TAG, "NSD unregister failed", e)
            }
        }
        nsdManager = null
        nsdListener = null
        try {
            jmdns?.unregisterAllServices()
            jmdns?.close()
        } catch (e: Exception) {
            Log.w(TAG, "JmDNS stop failed", e)
        }
        jmdns = null
        try {
            multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    companion object {
        private const val TAG = "LanMdns"
    }
}
