package com.unlockfps.ff

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Quét mDNS tìm cổng Gỡ lỗi qua Wi-Fi cục bộ:
 * - _adb-tls-pairing._tcp  (lúc ghép nối)
 * - _adb-tls-connect._tcp  (lúc kết nối)
 * Chỉ nhận địa chỉ loopback hoặc IP cục bộ của chính máy để tránh ghép nhầm máy khác cùng Wi-Fi.
 */
class AdbMdnsDiscovery(
    context: Context,
    private val serviceType: String,
    private val onFound: (host: String, port: Int) -> Unit,
    private val onLost: (() -> Unit)? = null
) {
    companion object {
        const val SERVICE_PAIRING = "_adb-tls-pairing._tcp"
        const val SERVICE_CONNECT = "_adb-tls-connect._tcp"

        fun isLocalAddress(addr: InetAddress?): Boolean {
            if (addr == null) return false
            if (addr.isLoopbackAddress) return true
            return runCatching {
                val target = addr.hostAddress
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching false
                while (ifaces.hasMoreElements()) {
                    val addrs = ifaces.nextElement().inetAddresses
                    while (addrs.hasMoreElements()) {
                        if (addrs.nextElement().hostAddress == target) return@runCatching true
                    }
                }
                false
            }.getOrDefault(false)
        }
    }

    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val started = AtomicBoolean(false)
    private val resolving = AtomicBoolean(false)
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            started.set(false)
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
        override fun onDiscoveryStarted(serviceType: String?) {}
        override fun onDiscoveryStopped(serviceType: String?) {}

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            synchronized(resolveQueue) {
                resolveQueue.addLast(serviceInfo)
            }
            drainResolveQueue()
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            onLost?.invoke()
        }
    }

    private fun drainResolveQueue() {
        if (!started.get()) return
        if (!resolving.compareAndSet(false, true)) return
        val next = synchronized(resolveQueue) {
            if (resolveQueue.isEmpty()) null else resolveQueue.removeFirst()
        }
        if (next == null) {
            resolving.set(false)
            return
        }
        runCatching {
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    resolving.set(false)
                    drainResolveQueue()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val host = serviceInfo.host
                    val port = serviceInfo.port
                    if (port > 0 && isLocalAddress(host)) {
                        val ip = host?.hostAddress ?: "127.0.0.1"
                        onFound(if (host?.isLoopbackAddress == true) "127.0.0.1" else ip, port)
                    }
                    resolving.set(false)
                    drainResolveQueue()
                }
            })
        }.onFailure {
            resolving.set(false)
            drainResolveQueue()
        }
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        runCatching {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        }.onFailure {
            started.set(false)
        }
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        synchronized(resolveQueue) { resolveQueue.clear() }
        runCatching { nsd.stopServiceDiscovery(discoveryListener) }
    }
}
