package com.phonelink.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.phonelink.app.sync.LocalFs
import java.io.File

/** The files already stored on this phone for a synced phone. Works with no connection. */
class LocalFilesActivity : Activity() {
    private lateinit var base: File
    private lateinit var dir: File
    private lateinit var pathView: TextView
    private lateinit var ad: ArrayAdapter<String>
    private var items: List<File> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val b = intent.getStringExtra("base")
        if (b == null) {
            finish()
            return
        }
        base = File(b)
        dir = base
        title = "Local copies: " + (intent.getStringExtra("name") ?: "")
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        pathView = TextView(this)
        pathView.textSize = 14f
        pathView.setPadding(dp(12), dp(8), dp(12), dp(6))
        ad = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList<String>())
        val lv = ListView(this)
        lv.adapter = ad
        lv.isFastScrollEnabled = true
        lv.setOnItemClickListener { _, _, i, _ -> if (i < items.size) pick(items[i]) }
        col.addView(pathView)
        col.addView(lv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(col)
        refresh()
    }

    private fun refresh() {
        val kids = (dir.listFiles() ?: emptyArray()).filter { it.name != ".nomedia" && it.name != LocalFs.PART }
        items = kids.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
        pathView.text = dir.path.removePrefix(base.path).ifEmpty { "/" }
        ad.setNotifyOnChange(false)
        ad.clear()
        if (items.isEmpty()) ad.add("(empty)")
        else ad.addAll(items.map {
            when {
                it.name == LocalFs.TRASH -> "[+]  Recently deleted (kept 30 days)"
                it.isDirectory -> "[+]  ${it.name}"
                else -> "${it.name}  (${fmtSize(it.length())})"
            }
        })
        ad.notifyDataSetChanged()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (dir.path == base.path) finish()
        else {
            dir = dir.parentFile ?: base
            refresh()
        }
    }

    private fun pick(f: File) {
        if (f.isDirectory) {
            dir = f
            refresh()
            return
        }
        val e = extOf(f.name)
        val trashRoot = File(base, LocalFs.TRASH)
        val inTrash = f.path.startsWith(trashRoot.path + "/")
        val opts = ArrayList<String>()
        opts.add("Open with...")
        if (e in VIDEO || e in AUDIO || e in IMAGE) opts.add("Play / View here")
        if (inTrash) opts.add("Restore to original place")
        AlertDialog.Builder(this).setTitle(f.name).setItems(opts.toTypedArray()) { _, w ->
            when (opts[w]) {
                "Open with..." -> try {
                    Opener.openFile(this, f, f.name)
                } catch (ex: Exception) {
                    toast("No app can open this")
                }
                "Play / View here" -> startActivity(
                    Intent(this, PlayerActivity::class.java).putExtra("url", Uri.fromFile(f).toString()).putExtra("name", f.name)
                )
                else -> restore(f, trashRoot)
            }
        }.show()
    }

    /** trash/<time>/<original path>  ->  <original path>. Never replaces a file that exists. */
    private fun restore(f: File, trashRoot: File) {
        val rel = f.relativeTo(trashRoot).path.substringAfter('/', "")
        if (rel.isEmpty()) {
            toast("Cannot tell where this came from")
            return
        }
        val target = File(base, rel)
        if (target.exists()) {
            toast("A file with this name already exists there")
            return
        }
        target.parentFile?.mkdirs()
        if (f.renameTo(target)) {
            toast("Restored. It is sent to the other phone on the next sync.")
            refresh()
        } else {
            toast("Could not restore")
        }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()
}
