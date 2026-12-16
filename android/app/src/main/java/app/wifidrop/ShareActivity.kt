package app.wifidrop

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import java.io.File

/** Target of the system Share sheet: pick a Mac (or auto-pick the paired one) and send. */
class ShareActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var status: android.widget.TextView
    private lateinit var discovery: MacDiscovery
    private var uris: List<Uri> = emptyList()
    private var sent = false
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notif.ensureChannels(this)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        uris = extractUris(intent)
        val (_, col) = screen()
        if (uris.isEmpty()) {
            col.addView(text("Nothing to send.", 18f, bold = true))
            col.addView(button("Close") { finish() })
            return
        }
        col.addView(text("Send ${uris.size} item${if (uris.size == 1) "" else "s"} to…", 22f, bold = true))
        col.addView(text("Original files, no compression.", 13f, secondary = true))
        status = text("Looking for your Mac…", 14f, secondary = true)
        col.addView(status)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(card().apply { addView(list) })
        col.addView(button("Cancel") { finish() })

        discovery = MacDiscovery(this) { onDevices(it) }
        discovery.start()
        main.postDelayed({
            if (!sent && discovery.devices.isEmpty()) {
                status.text = "No Mac found yet. Make sure WifiDrop is running on the Mac and both are on the same Wi‑Fi."
            }
        }, 6000)
    }

    private fun onDevices(devices: List<MacDevice>) {
        if (sent) return
        val paired = devices.filter { it.paired(this) }
        // Auto-send when the choice is obvious: the last-used Mac, or the only paired Mac.
        val auto = paired.firstOrNull { it.id == Store.lastMac(this) }
            ?: paired.singleOrNull()?.takeIf { Store.peers(this).size == 1 }
        if (auto != null) { send(auto); return }

        status.text = if (devices.isEmpty()) "Looking for your Mac…" else "Choose a Mac:"
        list.removeAllViews()
        for (mac in devices) {
            val isPaired = mac.paired(this)
            val action = if (isPaired) button("Send") { send(mac) }
            else button("Pair") { promptPair(mac) { send(mac) } }
            list.addView(row(mac.name, if (isPaired) "Paired ✓" else "Not paired yet", action))
        }
    }

    private fun send(mac: MacDevice) {
        if (sent) return
        sent = true
        Store.setLastMac(this, mac.id)
        status.text = "Preparing ${uris.size} item${if (uris.size == 1) "" else "s"}…"
        list.removeAllViews()
        // Open the files now, while we still hold the sharing app's read permission.
        Thread {
            val items = uris.mapNotNull { uri ->
                runCatching { Client.describe(this, uri) }
                    .onFailure { android.util.Log.w("WifiDrop", "Can't read $uri", it) }.getOrNull()
            }
            runOnUiThread {
                if (items.isEmpty()) {
                    toast("Couldn't read the shared files"); finish(); return@runOnUiThread
                }
                runCatching { SendService.start(this, items, mac) }
                    .onSuccess { toast("Sending to ${mac.name}…") }
                    .onFailure { toast("Couldn't start sending: ${it.message}") }
                finish()
            }
        }.start()
    }

    override fun onDestroy() {
        if (::discovery.isInitialized) discovery.stop()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun extractUris(intent: Intent): List<Uri> {
        val result = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val u = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_STREAM)
                u?.let { result.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val l = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                l?.let { result.addAll(it) }
            }
        }
        if (result.isEmpty()) {
            intent.clipData?.let { clip -> (0 until clip.itemCount).mapNotNullTo(result) { clip.getItemAt(it).uri } }
        }
        // Shared plain text (e.g. a link) becomes a .txt file.
        if (result.isEmpty()) {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let { txt ->
                val f = File(cacheDir, "Shared text ${System.currentTimeMillis()}.txt")
                f.writeText(txt)
                result.add(Uri.fromFile(f))
            }
        }
        return result
    }
}
