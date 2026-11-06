package com.sumit.connector

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Finds the paired Mac: last known IP → IPs from the QR → Bonjour + UDP beacon (for 4 s).
 * Every candidate is verified with an encrypted ping, so only the real paired Mac is accepted.
 * Blocking; call off the main thread.
 */
object Discovery {
    private const val TAG = "Discovery"
    private const val BEACON_PORT = 53118

    fun find(context: Context, p: Pairing, lastHost: String?, listenMs: Long = 4000): String? {
        val tried = mutableSetOf<String>()
        fun verify(host: String): Boolean {
            if (!tried.add(host)) return false
            return try { MacClient.ping(host, p, 1000).ok } catch (e: Exception) { false }
        }

        (listOfNotNull(lastHost) + p.hosts).forEach { if (verify(it)) return it }

        val found = LinkedBlockingQueue<String>()
        val stopAt = System.currentTimeMillis() + listenMs
        val beacon = thread(name = "beacon") { listenBeacon(context, p, found, stopAt) }
        val nsd = startNsd(context, found)
        try {
            while (true) {
                val left = stopAt - System.currentTimeMillis()
                if (left <= 0) return null
                val host = found.poll(left, TimeUnit.MILLISECONDS) ?: return null
                if (verify(host)) return host
            }
        } finally {
            nsd?.invoke()
            beacon.interrupt()
        }
    }

    private fun listenBeacon(context: Context, p: Pairing, found: LinkedBlockingQueue<String>, stopAt: Long) {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val lock = wifi?.createMulticastLock("connector")?.apply { setReferenceCounted(false); acquire() }
        try {
            DatagramSocket(null).use { sock ->
                sock.reuseAddress = true
                sock.broadcast = true
                sock.bind(InetSocketAddress(BEACON_PORT))
                sock.soTimeout = 300
                val buf = ByteArray(512)
                while (System.currentTimeMillis() < stopAt && !Thread.currentThread().isInterrupted) {
                    val packet = DatagramPacket(buf, buf.size)
                    try { sock.receive(packet) } catch (e: SocketTimeoutException) { continue }
                    val o = try { JSONObject(String(packet.data, 0, packet.length)) } catch (e: Exception) { continue }
                    if (o.optString("app") == "connector" && o.optString("id") == p.macId) {
                        packet.address?.hostAddress?.let(found::offer)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "beacon listen failed", e)
        } finally {
            lock?.release()
        }
    }

    /** Starts Bonjour browsing; returns a function that stops it. */
    @Suppress("DEPRECATION")
    private fun startNsd(context: Context, found: LinkedBlockingQueue<String>): (() -> Unit)? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                try {
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            resolved.host?.hostAddress?.let(found::offer)
                        }
                        override fun onResolveFailed(i: NsdServiceInfo, code: Int) {}
                    })
                } catch (e: Exception) { /* resolver busy; the beacon usually covers it */ }
            }
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {}
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
        }
        try {
            nsd.discoverServices("_connector._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            return null
        }
        return { try { nsd.stopServiceDiscovery(listener) } catch (e: Exception) {} }
    }
}
