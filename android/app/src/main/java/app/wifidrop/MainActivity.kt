package app.wifidrop

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.Switch

class MainActivity : Activity() {
    private lateinit var macList: LinearLayout
    private lateinit var receiveSwitch: Switch
    private lateinit var discovery: MacDiscovery

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Notif.ensureChannels(this)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        val (_, col) = screen()
        col.addView(text("WifiDrop", 28f, bold = true))
        col.addView(text("This phone: ${Store.myName(this)}", 14f, secondary = true))

        // Receive toggle
        val receiveCard = card()
        receiveSwitch = Switch(this).apply {
            text = "Receive files from Mac"
            textSize = 16f
            setOnCheckedChangeListener { _, on ->
                Store.setReceiveEnabled(this@MainActivity, on)
                if (on) ReceiveService.start(this@MainActivity) else ReceiveService.stop(this@MainActivity)
            }
        }
        receiveCard.addView(receiveSwitch)
        receiveCard.addView(text("Files from the Mac are saved in Download/WifiDrop, untouched.", 13f, secondary = true))
        col.addView(receiveCard)

        // Macs
        val macCard = card()
        macCard.addView(text("Macs on this Wi‑Fi", 17f, bold = true))
        macList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        macCard.addView(macList)
        col.addView(macCard)

        // How to send
        val help = card()
        help.addView(text("How to send", 17f, bold = true))
        help.addView(text("In Gallery, Files or any app: select photos, videos or files → Share → WifiDrop. " +
            "They arrive on the Mac in the WifiDrop folder in your home folder, in original quality.", 14f))
        help.addView(text("Tip: for maximum speed use 5 GHz / Wi‑Fi 6 and keep both near the router.", 13f, secondary = true))
        col.addView(help)

        discovery = MacDiscovery(this) { render() }
        render()
    }

    override fun onResume() {
        super.onResume()
        val on = Store.receiveEnabled(this)
        receiveSwitch.isChecked = on
        if (on && !ReceiveService.isRunning) ReceiveService.start(this)
        discovery.start()
        render()
    }

    override fun onPause() {
        discovery.stop()
        super.onPause()
    }

    private fun render() {
        macList.removeAllViews()
        val online = discovery.devices
        val paired = Store.peers(this)
        if (online.isEmpty()) {
            macList.addView(text("Searching… Open WifiDrop on your Mac and make sure both are on the same Wi‑Fi.",
                14f, secondary = true))
        }
        for (mac in online) {
            val isPaired = mac.paired(this)
            val action = if (isPaired) null else button("Pair") { promptPair(mac) { render() } }
            macList.addView(row(mac.name, if (isPaired) "Paired ✓ · online" else "Not paired", action))
        }
        for (p in paired.filter { p -> online.none { it.id == p.id } }) {
            macList.addView(row(p.name, "Paired · offline", button("Forget") {
                Store.removePeer(this, p.id); render()
            }))
        }
    }
}
