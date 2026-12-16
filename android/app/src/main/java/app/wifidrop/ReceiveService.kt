package app.wifidrop

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Foreground service: a small HTTP server that receives files from the paired Mac and saves
 * them byte-for-byte into Download/WifiDrop. Advertised via mDNS as _wifidrop._tcp.
 */
class ReceiveService : Service() {

    companion object {
        private const val NOTIF_ID = 1002
        private const val ACTION_STOP = "app.wifidrop.STOP_RECEIVE"
        @Volatile var isRunning = false
            private set

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, ReceiveService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ReceiveService::class.java))
        }
    }

    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private var registration: NsdManager.RegistrationListener? = null
    private var active = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notif.ensureChannels(this)
        if (intent?.action == ACTION_STOP) {
            Store.setReceiveEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, idleNotification("Ready to receive from your Mac"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (!isRunning) {
            isRunning = true
            Thread(::serve, "wifidrop-server").start()
        }
        return START_STICKY
    }

    private fun serve() {
        try {
            val ss = ServerSocket().apply {
                reuseAddress = true
                receiveBufferSize = Proto.SOCKET_BUF
                bind(InetSocketAddress(0))
            }
            server = ss
            register(ss.localPort)
            while (isRunning) {
                val sock = ss.accept()
                pool.execute { handle(sock) }
            }
        } catch (_: IOException) {
            // socket closed on stop
        }
    }

    private fun register(port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = Store.myName(this@ReceiveService)
            serviceType = Proto.SERVICE_TYPE
            setPort(port)
            setAttribute("id", Store.myId(this@ReceiveService))
            setAttribute("name", Store.myName(this@ReceiveService))
            setAttribute("platform", "android")
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(si: NsdServiceInfo) {}
            override fun onRegistrationFailed(si: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(si: NsdServiceInfo) {}
            override fun onUnregistrationFailed(si: NsdServiceInfo, errorCode: Int) {}
        }
        registration = l
        getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
    }

    private fun handle(sock: Socket) {
        sock.use { s ->
            try {
                s.tcpNoDelay = true
                s.soTimeout = 60_000
                val input = BufferedInputStream(s.getInputStream(), 1 shl 16)
                val out = s.getOutputStream()
                val head = Http.readHead(input, isResponse = false) ?: return
                when {
                    head.method == "GET" && head.path == "/ping" ->
                        Http.writeJson(out, 200, Store.identityJson(this))
                    head.method == "POST" && head.path == "/upload" -> receive(head, input, out)
                    else -> Http.writeJson(out, 404, JSONObject().put("error", "not found"))
                }
            } catch (_: IOException) {
            }
        }
    }

    private fun receive(head: HttpHead, input: BufferedInputStream, out: java.io.OutputStream) {
        val peer = Store.verify(this, head.headers["x-device-id"], head.headers["x-token"])
        if (peer == null) {
            Http.writeJson(out, 401, JSONObject().put("error", "Not paired")); return
        }
        val name = sanitizeFileName(
            runCatching { URLDecoder.decode(head.headers["x-file-name"] ?: "file", "UTF-8") }.getOrDefault("file"))
        val length = head.contentLength
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/WifiDrop")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            Http.writeJson(out, 500, JSONObject().put("error", "Phone storage unavailable")); return
        }

        transferStarted(name, peer.name)
        val md = MessageDigest.getInstance("SHA-256")
        var received = 0L
        val startedAt = System.currentTimeMillis()
        var lastNotify = 0L
        var ok = false
        try {
            resolver.openOutputStream(uri)!!.use { file ->
                val buf = ByteArray(Proto.CHUNK)
                while (received < length) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), length - received).toInt())
                    if (n < 0) throw IOException("Connection lost")
                    file.write(buf, 0, n)
                    md.update(buf, 0, n)
                    received += n
                    val now = System.currentTimeMillis()
                    if (now - lastNotify > 500) {
                        lastNotify = now
                        val pct = if (length > 0) (received * 100 / length).toInt() else 0
                        notifyProgress("Receiving $name", progressText(received, length, startedAt), pct)
                    }
                }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            ok = true
        } finally {
            if (!ok) runCatching { resolver.delete(uri, null, null) }
            transferEnded()
        }

        val savedAs = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: name
        Http.writeJson(out, 200, JSONObject().put("sha256", md.digest().hex())
            .put("savedAs", savedAs).put("bytes", received))
        receivedNotification(savedAs, peer.name, received, uri, mime)
    }

    // --- notifications & radio ---

    @Synchronized private fun transferStarted(name: String, from: String) {
        if (active++ == 0) Radio.acquire(this)
        notifyProgress("Receiving $name", "From $from", 0)
    }

    @Synchronized private fun transferEnded() {
        if (--active == 0) {
            Radio.release()
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, idleNotification("Ready to receive from your Mac"))
        }
    }

    private fun notifyProgress(title: String, text: String, pct: Int) {
        val n = Notification.Builder(this, Proto.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
    }

    private fun idleNotification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, ReceiveService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, Proto.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("WifiDrop")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun receivedNotification(name: String, from: String, bytes: Long, uri: Uri, mime: String) {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(this, uri.hashCode(), view, PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, Proto.CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Received $name")
            .setContentText("${formatBytes(bytes)} from $from · Download/WifiDrop · verified ✓")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(uri.hashCode(), n)
    }

    override fun onDestroy() {
        isRunning = false
        registration?.let { runCatching { getSystemService(NsdManager::class.java).unregisterService(it) } }
        runCatching { server?.close() }
        pool.shutdownNow()
        super.onDestroy()
    }
}
