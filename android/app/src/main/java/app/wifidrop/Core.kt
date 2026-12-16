package app.wifidrop

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

object Proto {
    const val SERVICE_TYPE = "_wifidrop._tcp"
    const val CHUNK = 1 shl 20            // 1 MB read/write chunks
    const val SOCKET_BUF = 4 shl 20       // 4 MB socket buffers
    const val PARALLEL = 3                // files sent at the same time
    const val CHANNEL_PROGRESS = "progress"
    const val CHANNEL_DONE = "done"
}

data class Peer(val id: String, val name: String, val platform: String, val token: String)

/** This phone's identity and the Macs it is paired with (app-private storage). */
object Store {
    private fun prefs(c: Context) = c.getSharedPreferences("wifidrop", Context.MODE_PRIVATE)

    fun myId(c: Context): String {
        val p = prefs(c)
        p.getString("id", null)?.let { return it }
        val id = UUID.randomUUID().toString()
        p.edit().putString("id", id).apply()
        return id
    }

    fun myName(c: Context): String =
        Settings.Global.getString(c.contentResolver, Settings.Global.DEVICE_NAME)
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL

    @Synchronized
    fun peers(c: Context): List<Peer> {
        val arr = JSONArray(prefs(c).getString("peers", "[]"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Peer(o.getString("id"), o.getString("name"), o.optString("platform", "mac"), o.getString("token"))
        }
    }

    fun peer(c: Context, id: String): Peer? = peers(c).firstOrNull { it.id == id }

    @Synchronized
    fun addPeer(c: Context, peer: Peer) = save(c, peers(c).filter { it.id != peer.id } + peer)

    @Synchronized
    fun removePeer(c: Context, id: String) = save(c, peers(c).filter { it.id != id })

    fun verify(c: Context, id: String?, token: String?): Peer? {
        if (id == null || token == null) return null
        val p = peer(c, id) ?: return null
        return if (MessageDigest.isEqual(p.token.toByteArray(), token.toByteArray())) p else null
    }

    private fun save(c: Context, list: List<Peer>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name)
                .put("platform", it.platform).put("token", it.token))
        }
        prefs(c).edit().putString("peers", arr.toString()).apply()
    }

    fun receiveEnabled(c: Context): Boolean = prefs(c).getBoolean("receive", true)
    fun setReceiveEnabled(c: Context, on: Boolean) = prefs(c).edit().putBoolean("receive", on).apply()

    fun lastMac(c: Context): String? = prefs(c).getString("lastMac", null)
    fun setLastMac(c: Context, id: String) = prefs(c).edit().putString("lastMac", id).apply()

    fun identityJson(c: Context): JSONObject =
        JSONObject().put("id", myId(c)).put("name", myName(c)).put("platform", "android")
}

class HttpHead(
    val method: String,
    val path: String,
    val status: Int,
    val headers: Map<String, String>,
) {
    val contentLength: Long get() = headers["content-length"]?.toLongOrNull() ?: 0L
}

object Http {
    /** Reads an HTTP head (up to the blank line) from a buffered stream. */
    fun readHead(input: InputStream, isResponse: Boolean): HttpHead? {
        val bytes = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf(13, 10, 13, 10)
        while (matched < 4) {
            val b = input.read()
            if (b < 0) return null
            bytes.write(b)
            matched = if (b.toByte() == end[matched]) matched + 1 else if (b == 13) 1 else 0
            if (bytes.size() > 65536) return null
        }
        val lines = String(bytes.toByteArray(), Charsets.UTF_8).split("\r\n")
        val parts = lines.first().split(" ", limit = 3)
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        return if (isResponse) HttpHead("", "", parts[1].toIntOrNull() ?: 0, headers)
        else HttpHead(parts[0].uppercase(), parts[1].substringBefore('?'), 0, headers)
    }

    fun readSmallBody(input: InputStream, length: Long): ByteArray {
        if (length > 65536) throw IOException("Body too large")
        val buf = ByteArray(length.toInt())
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw IOException("Connection closed")
            off += n
        }
        return buf
    }

    fun writeJson(out: OutputStream, status: Int, json: JSONObject) {
        val body = json.toString().toByteArray()
        val reason = mapOf(200 to "OK", 400 to "Bad Request", 401 to "Unauthorized",
            404 to "Not Found", 500 to "Internal Server Error")[status] ?: "OK"
        val head = "HTTP/1.1 $status $reason\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray() + body)
        out.flush()
    }
}

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

fun randomHex(bytes: Int): String = ByteArray(bytes).also { SecureRandom().nextBytes(it) }.hex()

fun formatBytes(n: Long): String {
    if (n < 1024) return "$n B"
    val units = listOf("KB", "MB", "GB", "TB")
    var v = n / 1024.0
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return if (v >= 100) "%.0f %s".format(v, units[i]) else "%.1f %s".format(v, units[i])
}

/** Makes a received file name safe. */
fun sanitizeFileName(raw: String): String {
    var name = raw.substringAfterLast('/').substringAfterLast('\\').replace(":", "_").trim()
    while (name.startsWith(".")) name = name.substring(1)
    return name.ifBlank { "file" }.take(240)
}

/**
 * Keeps Wi‑Fi at full speed while a transfer runs: without this many phones put the
 * radio into power‑save and throughput collapses. Reference counted across transfers.
 */
object Radio {
    private var count = 0
    private var highPerf: WifiManager.WifiLock? = null
    private var lowLatency: WifiManager.WifiLock? = null
    private var wake: PowerManager.WakeLock? = null

    @Suppress("DEPRECATION")
    @Synchronized
    fun acquire(c: Context) {
        if (count++ > 0) return
        val wifi = c.applicationContext.getSystemService(WifiManager::class.java)
        highPerf = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wifidrop:perf").apply {
            setReferenceCounted(false); acquire()
        }
        lowLatency = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "wifidrop:latency").apply {
            setReferenceCounted(false); acquire()
        }
        wake = c.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wifidrop:transfer").apply {
                setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L)
            }
    }

    @Synchronized
    fun release() {
        if (count == 0 || --count > 0) return
        highPerf?.release(); lowLatency?.release(); wake?.release()
        highPerf = null; lowLatency = null; wake = null
    }
}

object Notif {
    fun ensureChannels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(Proto.CHANNEL_PROGRESS, "Transfers in progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(
            NotificationChannel(Proto.CHANNEL_DONE, "Finished transfers", NotificationManager.IMPORTANCE_DEFAULT))
    }
}

/** Speed/progress text like "120 MB of 1.2 GB · 45 MB/s". */
fun progressText(done: Long, total: Long, startedAt: Long): String {
    val secs = (System.currentTimeMillis() - startedAt) / 1000.0
    val speed = if (secs > 0.3) " · ${formatBytes((done / secs).toLong())}/s" else ""
    return "${formatBytes(done)} of ${formatBytes(total)}$speed"
}
