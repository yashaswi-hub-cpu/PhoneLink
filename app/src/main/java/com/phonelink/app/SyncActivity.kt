package com.phonelink.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.phonelink.app.sync.LocalFs
import com.phonelink.app.sync.SyncEngine
import com.phonelink.app.sync.SyncState
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Selected files/folders, pending changes, last sync, progress, conflicts and errors for each saved phone. */
class SyncActivity : Activity() {
    private class PeerView(val dev: Trust.Dev, val st: SyncState, val pending: List<SyncEngine.Pending>)

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var progress: TextView
    private lateinit var stop: Button
    private lateinit var list: LinearLayout
    private var views: List<PeerView> = emptyList()
    private var wasRunning = false

    private val tick = object : Runnable {
        override fun run() {
            val r = SyncRunner.running
            progress.text = if (r) SyncRunner.line.ifEmpty { "Syncing..." } else ""
            stop.visibility = if (r) View.VISIBLE else View.GONE
            if (wasRunning && !r) reload()
            wasRunning = r
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Sync"
        val pad = dp(16)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(pad, pad, pad, pad)
        progress = TextView(this)
        progress.textSize = 15f
        stop = Button(this)
        stop.text = "Stop sync"
        stop.visibility = View.GONE
        stop.setOnClickListener { SyncRunner.cancel = true }
        list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        col.addView(progress)
        col.addView(stop)
        col.addView(list)
        val sv = ScrollView(this)
        sv.addView(col)
        setContentView(sv)
    }

    override fun onResume() {
        super.onResume()
        reload()
        ui.post(tick)
    }

    override fun onPause() {
        ui.removeCallbacks(tick)
        super.onPause()
    }

    private fun toast(m: String) = runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_LONG).show() }

    private fun fmt(t: Long): String = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date(t))

    /** Reads saved state and looks at this phone's own files (no connection needed). */
    private fun reload() {
        Thread {
            val out = ArrayList<PeerView>()
            for (d in Trust.servers(applicationContext)) {
                val st = SyncStore.load(applicationContext, d.id)
                val pend: List<SyncEngine.Pending> =
                    if (st.sels.isEmpty() || st.localBase.isEmpty()) emptyList()
                    else SyncEngine.pending(LocalFs(File(st.localBase)), st)
                out.add(PeerView(d, st, pend))
            }
            runOnUiThread {
                views = out
                build()
            }
        }.start()
    }

    private fun label(t: String, size: Float = 14f) = TextView(this).also {
        it.text = t
        it.textSize = size
        it.setPadding(0, dp(6), 0, dp(2))
    }

    private fun bar(vararg b: Pair<String, () -> Unit>): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        for ((name, fn) in b) {
            val x = Button(this)
            x.text = name
            x.setOnClickListener { fn() }
            r.addView(x, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        return r
    }

    private fun askStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 2)
        }
    }

    private fun build() {
        list.removeAllViews()
        list.addView(
            label(
                "Your local copies always open here, with or without any connection. Changes made on the other phone " +
                    "arrive only when both phones can reach each other (same Wi-Fi/hotspot, or the remote address with both phones " +
                    "online and sharing ON). A phone with no connection keeps its files and queues its own changes, " +
                    "but cannot receive anything new until it reconnects."
            )
        )
        if (!SyncStore.canUseSharedStorage(this)) {
            list.addView(label("Storage access is not allowed. New local copies go to the app's own folder; existing ones in shared storage cannot be synced."))
            list.addView(bar("Allow storage access" to { askStorage() }))
        }
        val auto = CheckBox(this)
        auto.text = "Auto-sync about every 15 min when the other phone answers"
        auto.isChecked = SyncStore.auto(this)
        auto.setOnCheckedChangeListener { _, on ->
            SyncStore.setAuto(this, on)
            SyncScheduler.apply(this)
        }
        val met = CheckBox(this)
        met.text = "Allow auto-sync over the remote address on mobile data"
        met.isChecked = SyncStore.meteredOk(this)
        met.setOnCheckedChangeListener { _, on -> SyncStore.setMeteredOk(this, on) }
        list.addView(auto)
        list.addView(met)

        if (views.isEmpty()) list.addView(label("No saved phones. On the main screen connect once with IP + PIN and keep 'Remember this phone' ticked.", 16f))
        for (v in views) addPeer(v)
    }

    private fun addPeer(v: PeerView) {
        val d = v.dev
        val st = v.st
        val head = label(d.name, 20f)
        head.setPadding(0, dp(18), 0, dp(4))
        list.addView(head)
        val sb = StringBuilder()
        sb.append("Selected items: ").append(st.sels.size).append('\n')
        sb.append("Waiting to be sent from this phone: ").append(v.pending.count { it.kind != "error" }).append('\n')
        sb.append("Last successful sync: ").append(if (st.lastOk > 0) fmt(st.lastOk) else "never").append('\n')
        if (st.lastTry > 0) {
            sb.append("Last try: ").append(fmt(st.lastTry))
            if (st.lastNote.isNotEmpty()) sb.append(" - ").append(st.lastNote)
            sb.append('\n')
        }
        if (st.conflicts.isNotEmpty()) sb.append("Conflicts (both copies kept): ").append(st.conflicts.size).append('\n')
        if (st.errors.isNotEmpty()) sb.append("Errors: ").append(st.errors.size).append('\n')
        if (st.held.isNotEmpty()) sb.append("Deletions waiting for your approval: ").append(st.held.size).append('\n')
        if (st.localBase.isNotEmpty()) sb.append("Local copies: ").append(st.localBase).append('\n')
        val rh = SyncStore.remoteHost(this, d.id)
        sb.append("Remote address: ").append(if (rh.isEmpty()) "not set (Wi-Fi/hotspot only)" else rh)
        list.addView(label(sb.toString(), 15f))
        if (st.sels.isEmpty())
            list.addView(label("Nothing selected. Open this phone under Connect, tap a file and choose 'Sync (keep a copy)', or long-press a folder."))

        list.addView(bar("Sync now" to { startSync(d.id, false) }, "Check connection" to { check(d) }))
        list.addView(bar("Waiting changes" to { showPending(v) }, "Conflicts / errors" to { showProblems(v) }))
        list.addView(bar("Selected items" to { showSelected(v) }, "Local copies" to { openLocal(v) }))
        list.addView(bar("Remote address" to { editRemote(d) }))
        if (st.held.isNotEmpty()) list.addView(bar("Approve ${st.held.size} deletion(s) and sync" to { confirmApprove(d, st) }))
    }

    private fun confirmApprove(d: Trust.Dev, st: SyncState) {
        AlertDialog.Builder(this)
            .setTitle("Approve deletions?")
            .setMessage(
                "These files were deleted on one phone and will be moved to the trash of the other phone " +
                    "(kept 30 days):\n\n" + st.held.take(30).joinToString("\n") +
                    (if (st.held.size > 30) "\n... and ${st.held.size - 30} more" else "")
            )
            .setPositiveButton("Approve") { _, _ -> startSync(d.id, true) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startSync(peer: String, approve: Boolean) {
        if (SyncRunner.running) {
            toast("Already syncing")
            return
        }
        try {
            startForegroundService(Intent(this, SyncService::class.java).putExtra("peer", peer).putExtra("approve", approve))
            toast("Syncing...")
        } catch (e: Exception) {
            toast("Could not start: ${e.message}")
        }
    }

    private fun check(d: Trust.Dev) {
        toast("Looking for ${d.name}...")
        Thread {
            try {
                val l = PeerLink.connect(applicationContext, d, true, true)
                toast("Reachable: ${l.how}")
            } catch (e: Exception) {
                toast(e.message ?: "Not reachable")
            }
        }.start()
    }

    private fun showPending(v: PeerView) {
        val words = mapOf("new" to "New", "modified" to "Changed", "deleted" to "Deleted", "renamed" to "Renamed", "error" to "Problem")
        val txt = if (v.pending.isEmpty()) "Nothing waiting on this phone."
        else v.pending.take(300).joinToString("\n") { "${words[it.kind] ?: it.kind}: ${it.path}" } +
            (if (v.pending.size > 300) "\n... and ${v.pending.size - 300} more" else "")
        AlertDialog.Builder(this)
            .setTitle("Waiting to be sent")
            .setMessage(txt + "\n\nChanges made on the other phone are only known after connecting.")
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showProblems(v: PeerView) {
        val st = v.st
        val sb = StringBuilder()
        if (st.conflicts.isNotEmpty()) {
            sb.append("Both phones changed these files. The newer one kept its name; the other was saved next to it:\n")
            for (c in st.conflicts.take(100)) sb.append("  ").append(c).append('\n')
            sb.append('\n')
        }
        if (st.errors.isNotEmpty()) {
            sb.append("Errors from the last sync (they are retried next time):\n")
            for ((p, m) in st.errors.entries.take(100)) sb.append("  ").append(p).append(": ").append(m).append('\n')
        }
        if (sb.isEmpty()) sb.append("No conflicts or errors.")
        val b = AlertDialog.Builder(this).setTitle("Conflicts / errors").setMessage(sb.toString()).setNegativeButton("Close", null)
        if (st.conflicts.isNotEmpty()) b.setPositiveButton("Clear conflict list") { _, _ ->
            if (SyncRunner.running) {
                toast("A sync is running. Try again when it ends.")
            } else {
                val s = SyncStore.load(applicationContext, v.dev.id)
                s.conflicts.clear()
                try {
                    s.save(SyncStore.stateFile(applicationContext, v.dev.id))
                } catch (e: Exception) {
                    toast("Could not save")
                }
                reload()
            }
        }
        b.show()
    }

    private fun showSelected(v: PeerView) {
        if (v.st.sels.isEmpty()) {
            toast("Nothing selected")
            return
        }
        val names = v.st.sels.map { (if (it.dir) "[folder] " else "[file] ") + it.rel }
        AlertDialog.Builder(this)
            .setTitle("Selected (tap one to stop syncing it)")
            .setItems(names.toTypedArray()) { _, i ->
                val sel = v.st.sels[i]
                AlertDialog.Builder(this)
                    .setMessage("Stop syncing ${sel.rel}?\nThe local copy stays on this phone and nothing is deleted on either phone.")
                    .setPositiveButton("Stop syncing") { _, _ ->
                        if (SyncRunner.running) {
                            toast("A sync is running. Try again when it ends.")
                        } else {
                            val s = SyncStore.load(applicationContext, v.dev.id)
                            s.removeSelection(sel.rel)
                            try {
                                s.save(SyncStore.stateFile(applicationContext, v.dev.id))
                            } catch (e: Exception) {
                                toast("Could not save")
                            }
                            reload()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openLocal(v: PeerView) {
        if (v.st.localBase.isEmpty()) {
            toast("Nothing synced yet")
            return
        }
        File(v.st.localBase).mkdirs()
        startActivity(Intent(this, LocalFilesActivity::class.java).putExtra("base", v.st.localBase).putExtra("name", v.dev.name))
    }

    private fun editRemote(d: Trust.Dev) {
        val et = EditText(this)
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        et.hint = "100.x.y.z or name"
        et.setText(SyncStore.remoteHost(this, d.id))
        AlertDialog.Builder(this)
            .setTitle("Remote address of ${d.name}")
            .setMessage(
                "For phones in different places: install Tailscale on both phones, sign in with the same account, " +
                    "then enter the other phone's Tailscale address (100.x.y.z) here. Leave empty to use Wi-Fi/hotspot only."
            )
            .setView(et)
            .setPositiveButton("Save") { _, _ ->
                val h = et.text.toString().trim()
                if (h.isNotEmpty() && !Regex("^[A-Za-z0-9.\\-]+$").matches(h)) {
                    toast("Not a valid address")
                } else {
                    SyncStore.setRemoteHost(this, d.id, h)
                    reload()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
