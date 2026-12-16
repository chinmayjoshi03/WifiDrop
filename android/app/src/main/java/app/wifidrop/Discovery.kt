package app.wifidrop

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper

data class MacDevice(
    val id: String,
    val name: String,
    val host: String,   // IP address literal
    val port: Int,
) {
    fun paired(c: Context) = Store.peer(c, id) != null
}

/** Finds Macs running WifiDrop on the local network (Bonjour / mDNS). Callbacks on the main thread. */
class MacDiscovery(context: Context, private val onUpdate: (List<MacDevice>) -> Unit) {
    private val ctx = context.applicationContext
    private val nsd = ctx.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, MacDevice>()   // by service name
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null
    private var multicast: WifiManager.MulticastLock? = null
    private val myId = Store.myId(ctx)

    val devices: List<MacDevice> get() = found.values.toList()

    fun start() {
        if (listener != null) return
        multicast = ctx.getSystemService(WifiManager::class.java)
            .createMulticastLock("wifidrop:discovery").apply { setReferenceCounted(false); acquire() }
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { main.post { enqueue(info) } }
            override fun onServiceLost(info: NsdServiceInfo) {
                main.post { if (found.remove(info.serviceName) != null) publish() }
            }
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                main.post { listener = null }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        listener = l
        nsd.discoverServices(Proto.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
    }

    fun stop() {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        multicast?.let { if (it.isHeld) it.release() }
        multicast = null
        queue.clear()
    }

    private fun enqueue(info: NsdServiceInfo) {
        if (queue.none { it.serviceName == info.serviceName }) queue.addLast(info)
        resolveNext()
    }

    // Older Android versions allow only one resolve at a time, so resolve sequentially.
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving || listener == null) return
        val info = queue.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onServiceResolved(si: NsdServiceInfo) {
                main.post { resolving = false; handle(si); resolveNext() }
            }
            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                main.post {
                    resolving = false
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) {
                        main.postDelayed({ enqueue(info) }, 300)
                    }
                    resolveNext()
                }
            }
        })
    }

    @Suppress("DEPRECATION")
    private fun handle(si: NsdServiceInfo) {
        val attrs = si.attributes
        fun attr(k: String) = attrs[k]?.toString(Charsets.UTF_8)
        val id = attr("id") ?: return
        if (id == myId || attr("platform") != "mac") return
        val host = si.host?.hostAddress ?: return
        found[si.serviceName] = MacDevice(id, attr("name") ?: si.serviceName, host, si.port)
        publish()
    }

    private fun publish() = onUpdate(found.values.distinctBy { it.id })
}
