package app.wifidrop

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest

class NotPairedException : IOException("Not paired — pair with the Mac again")
class CancelledException : IOException("Cancelled")

/**
 * A file to send, with the metadata the Mac needs. `pfd` is opened by the Share screen while it
 * still holds the sharing app's read permission, so the background sender can read it later.
 */
data class SendItem(val uri: Uri, val name: String, val size: Long, val mtime: Long,
                    val pfd: ParcelFileDescriptor? = null)

object Client {
    private fun connect(host: String, port: Int): Socket = Socket().apply {
        sendBufferSize = Proto.SOCKET_BUF
        receiveBufferSize = Proto.SOCKET_BUF
        tcpNoDelay = true
        keepAlive = true
        connect(InetSocketAddress(host, port), 6000)
        soTimeout = 60_000
    }

    private fun readJson(socket: Socket): Pair<Int, JSONObject> {
        val input = BufferedInputStream(socket.getInputStream(), 65536)
        val head = Http.readHead(input, isResponse = true) ?: throw IOException("No response from Mac")
        val body = Http.readSmallBody(input, head.contentLength)
        val json = runCatching { JSONObject(String(body)) }.getOrDefault(JSONObject())
        return head.status to json
    }

    /** Pairs with a Mac using the PIN shown on its screen. Blocking. */
    fun pair(ctx: Context, mac: MacDevice, pin: String): Peer {
        val body = Store.identityJson(ctx).put("pin", pin).toString().toByteArray()
        connect(mac.host, mac.port).use { s ->
            val head = "POST /pair HTTP/1.1\r\nHost: wifidrop\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            s.getOutputStream().apply { write(head.toByteArray() + body); flush() }
            val (status, json) = readJson(s)
            if (status != 200) throw IOException(json.optString("error", "Pairing failed ($status)"))
            val peer = Peer(json.getString("id"), json.optString("name", mac.name), "mac", json.getString("token"))
            Store.addPeer(ctx, peer)
            return peer
        }
    }

    /**
     * Streams one file as the raw request body (no re-encoding), hashing while it goes,
     * and checks the Mac's SHA-256 of what it received. Blocking.
     */
    fun upload(
        ctx: Context, item: SendItem, mac: MacDevice, peer: Peer,
        cancelled: () -> Boolean, onProgress: (Long) -> Unit,
    ) {
        connect(mac.host, mac.port).use { s ->
            val out = s.getOutputStream()
            val md = MessageDigest.getInstance("SHA-256")
            var sent = 0L
            try {
                val head = "POST /upload HTTP/1.1\r\nHost: wifidrop\r\n" +
                    "Content-Length: ${item.size}\r\n" +
                    "X-Device-Id: ${Store.myId(ctx)}\r\nX-Token: ${peer.token}\r\n" +
                    "X-File-Name: ${URLEncoder.encode(item.name, "UTF-8").replace("+", "%20")}\r\n" +
                    "X-File-Mtime: ${item.mtime}\r\nConnection: close\r\n\r\n"
                out.write(head.toByteArray())
                val input = item.pfd?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
                    ?: ctx.contentResolver.openInputStream(item.uri) ?: throw IOException("Can't open file")
                input.use {
                    val buf = ByteArray(Proto.CHUNK)
                    while (true) {
                        if (cancelled()) throw CancelledException()
                        val n = it.read(buf)
                        if (n < 0) break
                        if (sent + n > item.size) throw IOException("File changed while sending")
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                        sent += n
                        onProgress(sent)
                    }
                }
                if (sent != item.size) throw IOException("File changed while sending")
                out.flush()
            } catch (e: IOException) {
                if (e is CancelledException) throw e
                // The Mac may have rejected us early (e.g. not paired) and closed the socket.
                val status = runCatching { readJson(s).first }.getOrNull()
                if (status == 401) throw NotPairedException()
                throw e
            }
            val (status, json) = readJson(s)
            when (status) {
                200 -> if (json.optString("sha256") != md.digest().hex())
                    throw IOException("Checksum mismatch — file was not received intact")
                401 -> throw NotPairedException()
                else -> throw IOException(json.optString("error", "Mac replied $status"))
            }
        }
    }

    /** Reads name/size/mtime for a shared URI. Copies to cache if the size is unknown. */
    fun describe(ctx: Context, uri: Uri): SendItem {
        var name: String? = null
        var size = -1L
        var mtime = 0L
        runCatching {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    fun col(n: String) = c.getColumnIndex(n).takeIf { it >= 0 && !c.isNull(it) }
                    col(OpenableColumns.DISPLAY_NAME)?.let { name = c.getString(it) }
                    col(OpenableColumns.SIZE)?.let { size = c.getLong(it) }
                    col(DocumentsContract.Document.COLUMN_LAST_MODIFIED)?.let { mtime = c.getLong(it) }
                    if (mtime == 0L) col(MediaStore.MediaColumns.DATE_MODIFIED)?.let { mtime = c.getLong(it) * 1000 }
                }
            }
        }
        if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            if (name == null) name = f.name
            if (size < 0) size = f.length()
            if (mtime == 0L) mtime = f.lastModified()
        }
        if (size < 0) {
            size = runCatching {
                ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
        }
        val finalName = name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        val pfd = runCatching { ctx.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
        if (size < 0 && pfd != null && pfd.statSize >= 0) size = pfd.statSize
        if (size < 0) {
            runCatching { pfd?.close() }
            // Unknown length (some providers stream): copy to cache so we can send Content-Length.
            val tmp = File(ctx.cacheDir, "share-${System.nanoTime()}-${sanitizeFileName(finalName)}")
            ctx.contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { i.copyTo(it, Proto.CHUNK) } }
            return SendItem(Uri.fromFile(tmp), finalName, tmp.length(), mtime)
        }
        return SendItem(uri, finalName, size, mtime, pfd)
    }
}
