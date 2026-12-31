package com.phonelink.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.phonelink.app.sync.HttpRemote
import com.phonelink.app.sync.LocalFs
import com.phonelink.app.sync.Sel
import com.phonelink.app.sync.SyncEngine
import com.phonelink.app.sync.SyncState
import java.io.File
import java.util.concurrent.TimeUnit

/** Settings + saved sync state (what is selected, what was last synced) for each paired phone. */
object SyncStore {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("sync", Context.MODE_PRIVATE)

    fun stateFile(ctx: Context, peerId: String): File = File(File(ctx.filesDir, "sync"), "$peerId.tsv")

    fun load(ctx: Context, peerId: String): SyncState = SyncState.load(stateFile(ctx, peerId))

    fun canUseSharedStorage(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ctx.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
            ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    fun sharedRoot(): String = Environment.getExternalStorageDirectory().path

    /** Local copies live here. Without "all files" access it is the app's own folder, which needs no permission. */
    @Suppress("DEPRECATION")
    private fun defaultBase(ctx: Context, peerName: String): File {
        val safe = peerName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "phone" }
        val root = if (canUseSharedStorage(ctx)) Environment.getExternalStorageDirectory()
        else (ctx.getExternalFilesDir(null) ?: ctx.filesDir)
        return File(File(root, "PhoneLinkSync"), safe)
    }

    fun remoteHost(ctx: Context, id: String): String = sp(ctx).getString("rh_$id", "") ?: ""

    fun setRemoteHost(ctx: Context, id: String, host: String) {
        sp(ctx).edit().putString("rh_$id", host.trim()).apply()
    }

    fun auto(ctx: Context): Boolean = sp(ctx).getBoolean("auto", false)

    fun setAuto(ctx: Context, v: Boolean) {
        sp(ctx).edit().putBoolean("auto", v).apply()
    }

    /** Background sync over the remote address on mobile data: off unless the user turns it on. */
    fun meteredOk(ctx: Context): Boolean = sp(ctx).getBoolean("metered", false)

    fun setMeteredOk(ctx: Context, v: Boolean) {
        sp(ctx).edit().putBoolean("metered", v).apply()
    }

    private val protRx = Regex("(^|/)Android/(data|obb)(/|$)", RegexOption.IGNORE_CASE)

    /** Returns a short message for the user. */
    @Synchronized
    fun addSelection(ctx: Context, peerId: String, peerName: String, rel: String, dir: Boolean): String {
        if (protRx.containsMatchIn(rel)) return "Android/data cannot be synced"
        if (!rel.trim('/').contains('/')) return "Open a folder inside the storage first (not the whole storage)"
        if (SyncRunner.running) return "A sync is running. Try again when it ends."
        val st = SyncStore.load(ctx, peerId)
        if (st.localBase.isEmpty()) st.localBase = defaultBase(ctx, peerName).path
        val sel = try {
            Sel(rel, dir)
        } catch (e: IllegalArgumentException) {
            return "Not a valid path"
        }
        if (!st.addSelection(sel)) return "Already covered by a folder you selected"
        return try {
            st.save(stateFile(ctx, peerId))
            SyncScheduler.apply(ctx)
            "Selected. Open Sync and tap Sync now."
        } catch (e: Exception) {
            "Could not save: ${e.message}"
        }
    }
}

/** Finds the other phone and logs in: same Wi-Fi / hotspot first, then the remote (Tailscale) address if one is set. */
object PeerLink {
    class Link(val remote: HttpRemote, val how: String)
    class NotReachable(m: String) : Exception(m)

    private fun mk(s: Connector.Session) = HttpRemote(s.host, PORT, s.token, HttpRemote.Opener { u -> Lan.open(u) })

    private fun metered(ctx: Context): Boolean = try {
        ctx.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
    } catch (e: Exception) {
        true
    }

    /**
     * scan = also search the whole local network (only when the user asked; background syncs only try the last known address).
     * allowMetered = may use the remote address while on mobile data.
     */
    fun connect(ctx: Context, d: Trust.Dev, scan: Boolean, allowMetered: Boolean): Link {
        var why = ""
        val lan: String? = try {
            if (scan) Connector.locate(d.id, d.ip)
            else if (d.ip.isNotEmpty() && Connector.hello(d.ip, 900)?.id == d.id) d.ip else null
        } catch (e: Exception) {
            null
        }
        if (lan != null) {
            try {
                return Link(mk(Connector.auth(ctx, lan, d.id)), "Wi-Fi / hotspot ($lan)")
            } catch (e: Exception) {
                why = e.message ?: ""
            }
        }
        val rh = SyncStore.remoteHost(ctx, d.id)
        if (rh.isNotEmpty()) {
            if (!allowMetered && metered(ctx)) throw NotReachable("Remote address skipped: on mobile data (turn on 'Allow remote sync on mobile data' to use it)")
            val h = Connector.hello(rh, 3000)
            if (h != null && h.id == d.id) {
                return try {
                    Link(mk(Connector.auth(ctx, rh, d.id)), "Remote address ($rh)")
                } catch (e: Exception) {
                    throw NotReachable("Found ${d.name} at $rh but login failed: ${e.message}")
                }
            }
            throw NotReachable("Other phone not reachable at $rh. It must be online with PhoneLink sharing ON and Tailscale connected.")
        }
        throw NotReachable(
            if (why.isNotEmpty()) "Other phone not reachable: $why"
            else "Other phone not reachable. Same Wi-Fi/hotspot with sharing ON is needed, or set a remote address."
        )
    }
}

/** Runs the sync for every phone that has something selected. One run at a time. */
object SyncRunner {
    @Volatile var running = false
    @Volatile var cancel = false
    @Volatile var line = ""          // live progress text for the screen
    private val lock = Any()

    fun runAll(ctx: Context, approveDeletes: Boolean, userStarted: Boolean, onlyPeer: String? = null): String {
        synchronized(lock) {
            if (running) return "Already syncing"
            running = true
            cancel = false
        }
        val app = ctx.applicationContext
        try {
            val out = ArrayList<String>()
            for (d in Trust.servers(app)) {
                if (onlyPeer != null && d.id != onlyPeer) continue
                if (SyncStore.load(app, d.id).sels.isEmpty()) continue
                line = "Looking for ${d.name}..."
                out.add("${d.name}: " + syncPeer(app, d, approveDeletes, userStarted))
            }
            return if (out.isEmpty()) "Nothing selected to sync" else out.joinToString("\n")
        } finally {
            running = false
            line = ""
        }
    }

    private fun syncPeer(ctx: Context, d: Trust.Dev, approve: Boolean, userStarted: Boolean): String {
        val file = SyncStore.stateFile(ctx, d.id)
        val st = SyncState.load(file)
        if (st.localBase.startsWith(SyncStore.sharedRoot()) && !SyncStore.canUseSharedStorage(ctx))
            return "storage access is not allowed (local copies are in shared storage)"
        val link = try {
            PeerLink.connect(ctx, d, userStarted, userStarted || SyncStore.meteredOk(ctx))
        } catch (e: Exception) {
            st.lastTry = System.currentTimeMillis()
            st.lastNote = e.message ?: "Other phone not reachable"
            try {
                st.save(file)
            } catch (ignored: Exception) {
            }
            return "not reachable. ${e.message}"
        }
        val listener = object : SyncEngine.Listener {
            private var lastUi = 0L

            override fun progress(verb: String, path: String, done: Long, total: Long) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastUi < 400 && done < total) return
                lastUi = now
                val pct = if (total > 0) done * 100 / total else 0
                line = "$verb ${path.substringAfterLast('/')}  $pct%  (${fmtSize(done)} of ${fmtSize(total)})"
            }

            override fun cancelled(): Boolean = cancel
        }
        val eng = SyncEngine(LocalFs(File(st.localBase)), link.remote, st, file, Store.deviceName(), d.name, listener)
        val r = locked(ctx) { eng.run(approve) }
        val msg = summarize(r) + " (via ${link.how})"
        if (!r.offline && (r.up + r.down + r.moved + r.trashed + r.conflicts.size + r.errors.size) > 0)
            History.add(ctx, "sync", summarize(r), 0L, r.errors.isEmpty(), 0.0, d.name, "")
        return msg
    }

    fun summarize(r: SyncEngine.Result): String {
        if (r.offline) return "not reachable (${r.note})"
        val p = ArrayList<String>()
        if (r.up > 0) p.add("sent ${r.up}")
        if (r.down > 0) p.add("received ${r.down}")
        if (r.moved > 0) p.add("renamed ${r.moved}")
        if (r.trashed > 0) p.add("moved ${r.trashed} to trash")
        if (r.conflicts.isNotEmpty()) p.add("${r.conflicts.size} conflict(s) kept both copies")
        if (r.held.isNotEmpty()) p.add("${r.held.size} deletion(s) waiting for approval")
        if (r.errors.isNotEmpty()) p.add("${r.errors.size} error(s)")
        if (r.cancelled) p.add("stopped")
        return if (p.isEmpty()) "everything up to date" else p.joinToString(", ")
    }

    @Suppress("DEPRECATION")
    private fun <T> locked(ctx: Context, block: () -> T): T {
        val wl = (ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "phonelink:sync")
        val pw = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonelink:sync")
        wl.acquire()
        pw.acquire(30 * 60 * 1000L)
        try {
            return block()
        } finally {
            if (wl.isHeld) wl.release()
            if (pw.isHeld) pw.release()
        }
    }
}

/** Runs a sync that the user started, so it survives leaving the app. */
class SyncService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("sync", "PhoneLink sync", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "sync")
            .setContentTitle("PhoneLink is syncing")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(3, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(3, n)
        val approve = intent?.getBooleanExtra("approve", false) ?: false
        val peer = intent?.getStringExtra("peer")
        Thread {
            try {
                val msg = SyncRunner.runAll(applicationContext, approve, true, peer)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(applicationContext, msg, android.widget.Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                SyncRunner.line = ""
            } finally {
                stopForeground(true)
                stopSelf()
            }
        }.start()
        return START_NOT_STICKY
    }
}

/**
 * Background sync, about every 15 minutes (Android's minimum). Deliberately has NO network constraint:
 * Android only calls a hotspot "connected" when it has internet, and a hotspot without internet is the main case here.
 * The worker itself checks whether the other phone answers, and stops quickly if not.
 */
class SyncWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result {
        try {
            SyncRunner.runAll(applicationContext, false, false)
        } catch (e: Exception) {
        }
        return Result.success()
    }
}

object SyncScheduler {
    fun apply(ctx: Context) {
        try {
            val wm = WorkManager.getInstance(ctx.applicationContext)
            if (SyncStore.auto(ctx)) {
                val req = PeriodicWorkRequest.Builder(SyncWorker::class.java, 15, TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                    .build()
                wm.enqueueUniquePeriodicWork("phonelink-sync", ExistingPeriodicWorkPolicy.UPDATE, req)
            } else {
                wm.cancelUniqueWork("phonelink-sync")
            }
        } catch (e: Exception) {
        }
    }
}
