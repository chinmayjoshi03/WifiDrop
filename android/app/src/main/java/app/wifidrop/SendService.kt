package app.wifidrop

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Foreground service that streams shared files to a Mac, several in parallel. */
class SendService : Service() {

    companion object {
        private const val NOTIF_ID = 1001
        private const val ACTION_CANCEL = "app.wifidrop.CANCEL_SEND"

        /** Files already opened by the Share screen, waiting for the service (same process). */
        private class Job(val items: List<SendItem>, val mac: MacDevice)
        private val pending = java.util.concurrent.ConcurrentLinkedQueue<Job>()

        fun start(ctx: Context, items: List<SendItem>, mac: MacDevice) {
            pending.add(Job(items, mac))
            ctx.startForegroundService(Intent(ctx, SendService::class.java))
        }
    }

    private val pool = Executors.newFixedThreadPool(Proto.PARALLEL)
    private val cancelled = AtomicBoolean(false)
    private val sentBytes = AtomicLong(0)
    private var totalBytes = 0L
    private var totalFiles = 0
    private var doneFiles = 0
    private var failedFiles = 0
    private var lastError: String? = null
    private var macName = "Mac"
    private var startedAt = 0L
    private var lastNotify = 0L
    private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notif.ensureChannels(this)
        if (intent?.action == ACTION_CANCEL) {
            cancelled.set(true)
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, progressNotification("Preparing…", 0, true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val jobs = generateSequence { pending.poll() }.toList()
        if (jobs.isEmpty()) {
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        for (job in jobs) {
            val peer = Store.peer(this, job.mac.id)
            if (peer == null) {
                job.items.forEach { runCatching { it.pfd?.close() } }
                finishNotification("Not paired with ${job.mac.name}", "Open WifiDrop and pair first.")
                if (!running) stopSelf()
                continue
            }
            synchronized(this) {
                if (!running) {
                    running = true
                    cancelled.set(false)
                    startedAt = System.currentTimeMillis()
                    sentBytes.set(0); totalBytes = 0; totalFiles = 0; doneFiles = 0; failedFiles = 0; lastError = null
                    Radio.acquire(this)
                }
                macName = job.mac.name
                totalFiles += job.items.size
                totalBytes += job.items.sumOf { it.size }
            }
            for (item in job.items) pool.execute { sendOne(item, job.mac, peer) }
        }
        return START_NOT_STICKY
    }

    private fun sendOne(item: SendItem, mac: MacDevice, peer: Peer) {
        var reported = 0L
        try {
            Client.upload(this, item, mac, peer, cancelled::get) { sent ->
                sentBytes.addAndGet(sent - reported)
                reported = sent
                maybeUpdateProgress()
            }
            fileFinished(true, null)
        } catch (e: Exception) {
            sentBytes.addAndGet(-reported)
            fileFinished(false, if (cancelled.get()) "Cancelled" else e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { item.pfd?.close() }
            if (item.uri.scheme == "file" && item.uri.path?.startsWith(cacheDir.path) == true) {
                File(item.uri.path!!).delete()
            }
        }
    }

    private fun maybeUpdateProgress() {
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (now - lastNotify < 500) return
            lastNotify = now
        }
        val total = totalBytes
        val sent = sentBytes.get()
        val pct = if (total > 0) (sent * 100 / total).toInt() else 0
        val title = "Sending ${totalFiles} file${if (totalFiles == 1) "" else "s"} to $macName"
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, progressNotification(progressText(sent, total, startedAt), pct, false, title))
    }

    private fun fileFinished(ok: Boolean, error: String?) {
        val allDone: Boolean
        synchronized(this) {
            if (ok) doneFiles++ else { failedFiles++; lastError = error }
            allDone = doneFiles + failedFiles >= totalFiles
            if (allDone) running = false
        }
        if (!allDone) { maybeUpdateProgress(); return }
        Radio.release()
        val secs = (System.currentTimeMillis() - startedAt) / 1000.0
        val avg = if (secs > 0.3) " · avg ${formatBytes((sentBytes.get() / secs).toLong())}/s" else ""
        if (failedFiles == 0) {
            finishNotification("Sent $doneFiles file${if (doneFiles == 1) "" else "s"} to $macName ✓",
                "${formatBytes(sentBytes.get())}$avg · verified, original quality")
        } else {
            finishNotification("$failedFiles of $totalFiles failed to send to $macName",
                (if (doneFiles > 0) "$doneFiles sent. " else "") + (lastError ?: ""))
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun progressNotification(text: String, pct: Int, indeterminate: Boolean,
                                     title: String = "Sending to $macName"): Notification {
        val cancel = PendingIntent.getService(this, 0,
            Intent(this, SendService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, Proto.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, pct, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
            .build()
    }

    private fun finishNotification(title: String, text: String) {
        val n = Notification.Builder(this, Proto.CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify((System.currentTimeMillis() % 100000).toInt() + 2000, n)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelled.set(true)
        stopSelf()
    }

    override fun onDestroy() {
        cancelled.set(true)
        pool.shutdownNow()
        synchronized(this) { if (running) { running = false; Radio.release() } }
        super.onDestroy()
    }
}
