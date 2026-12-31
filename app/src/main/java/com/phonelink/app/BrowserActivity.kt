package com.phonelink.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ImageView
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 403 from the other phone: the PIN / login token is no longer valid. */
class AuthException(m: String) : IOException(m)

class BrowserActivity : Activity() {
    class Item(val name: String, val dir: Boolean, val size: Long)

    @Volatile private var host = ""
    @Volatile private var token = ""      // PIN, or the login token of a paired phone
    private var sid = ""                  // id of the paired phone ("" = connected with PIN only)
    private var sname = ""
    private var offline = false           // browsing saved copies only, no connection
    private var path = ""
    private var want = ""
    private var shown: String? = null
    private var items: List<Item> = emptyList()
    private val cache = ConcurrentHashMap<String, List<Item>>()
    private val pool = Executors.newCachedThreadPool()
    private val authLock = Any()
    private val protRx = Regex("(^|/)Android/(data|obb)(/|$)", RegexOption.IGNORE_CASE)
    private lateinit var pathView: TextView
    private lateinit var status: TextView
    private lateinit var lv: ListView
    private lateinit var ad: BaseAdapter
    private var selecting = false
    private var busy = false
    private val picked = LinkedHashSet<String>()
    private lateinit var selBar: LinearLayout
    private lateinit var countView: TextView
    private lateinit var allBtn: Button
    private lateinit var downBtn: Button
    private lateinit var offBtn: Button
    private lateinit var selBtn: Button
    private val thumbs = object : LruCache<String, Bitmap>(8 shl 20) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lan.start(applicationContext)
        System.setProperty("http.maxConnections", "16")
        host = intent.getStringExtra("host") ?: ""
        token = intent.getStringExtra("pin") ?: ""
        sid = intent.getStringExtra("sid") ?: ""
        sname = intent.getStringExtra("sname") ?: host
        offline = intent.getBooleanExtra("offline", false)
        title = if (sname.isEmpty()) host else sname

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL

        pathView = TextView(this)
        pathView.textSize = 15f
        pathView.setPadding(dp(12), dp(8), dp(12), dp(2))
        status = TextView(this)
        status.textSize = 13f
        status.setPadding(dp(12), 0, dp(12), dp(6))
        status.text = if (offline) "Offline - saved copy" else "Connecting..."

        val back = Button(this)
        back.text = "Back"
        back.setOnClickListener { goUp() }
        val send = Button(this)
        send.text = "Send file here"
        send.isEnabled = !offline
        send.setOnClickListener { pickFiles() }
        val hist = Button(this)
        hist.text = "History"
        hist.setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }
        val speed = Button(this)
        speed.text = "Speed test"
        speed.isEnabled = !offline
        speed.setOnClickListener { speedTest() }

        val bar1 = LinearLayout(this)
        bar1.addView(back, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar1.addView(send, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val syncHere = Button(this)
        syncHere.text = "Sync this folder"
        syncHere.setOnClickListener { addSync(path, true) }
        val bar2 = LinearLayout(this)
        selBtn = Button(this)
        selBtn.text = "Select"
        selBtn.setOnClickListener {
            if (selecting) endSelect() else {
                selecting = true
                updateSel()
            }
        }
        bar2.addView(selBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar2.addView(hist, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar2.addView(speed, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar2.addView(syncHere, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        ad = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(i: Int): Any = items[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, parent: ViewGroup?): View = row(items[i], v)
        }
        lv = ListView(this)
        lv.adapter = ad
        lv.isFastScrollEnabled = true
        lv.setOnItemClickListener { _, _, i, _ ->
            if (i < items.size) {
                if (selecting) toggle(items[i].name) else open(items[i])
            }
        }
        lv.setOnItemLongClickListener { _, _, i, _ ->
            if (i < items.size) {
                if (selecting) toggle(items[i].name)
                else {
                    selecting = true
                    toggle(items[i].name)
                }
                true
            } else false
        }

        countView = TextView(this)
        countView.textSize = 16f
        countView.setPadding(dp(12), 0, dp(12), 0)
        allBtn = Button(this)
        allBtn.setOnClickListener {
            if (picked.size == items.size) picked.clear() else items.forEach { picked.add(it.name) }
            updateSel()
        }
        downBtn = Button(this)
        downBtn.text = "Download"
        downBtn.setOnClickListener { batch(false) }
        offBtn = Button(this)
        offBtn.text = "Offline"
        offBtn.setOnClickListener { batch(true) }
        val selRow = LinearLayout(this)
        for (b in listOf(allBtn, downBtn, offBtn)) {
            selRow.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        selBar = LinearLayout(this)
        selBar.orientation = LinearLayout.VERTICAL
        selBar.addView(countView)
        selBar.addView(selRow)
        selBar.visibility = View.GONE

        col.addView(pathView)
        col.addView(status)
        col.addView(bar1)
        col.addView(bar2)
        col.addView(selBar)
        col.addView(lv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(col)
        load("")
    }

    private fun toast(m: String) = runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() }
    private fun setStatus(t: String) = runOnUiThread { status.text = t }

    private fun conn(ep: String, p: String, extra: String = ""): HttpURLConnection {
        val c = Lan.open(URL(Net.url(host, ep, p, token, extra))) as HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 20000
        c.setRequestProperty("Accept-Encoding", "identity")
        return c
    }

    private fun errText(c: HttpURLConnection): String =
        try {
            c.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP ${c.responseCode}"
        } catch (e: Exception) {
            "HTTP ${c.responseCode}"
        }

    /** Throws the right exception for a non-OK answer. */
    private fun fail(c: HttpURLConnection): Nothing {
        val code = c.responseCode
        val t = errText(c)
        if (code == 403) throw AuthException(t)
        throw IOException(t)
    }

    // ---- connection recovery: new IP / new login token / server restarted ----
    private fun authOk(): Boolean = try {
        val c = conn("ping", "")
        c.connectTimeout = 2000
        c.responseCode == 200
    } catch (e: Exception) {
        false
    }

    private fun reconnect(oldToken: String): Boolean {
        return synchronized(authLock) {
            if (token != oldToken) return@synchronized true   // another thread already fixed it
            if (authOk()) return@synchronized true
            if (sid.isEmpty()) return@synchronized false      // PIN-only: cannot log in again by itself
            setStatus("Reconnecting...")
            val ses = Connector.relogin(applicationContext, sid, host) ?: return@synchronized false
            host = ses.host
            token = ses.token
            true
        }
    }

    private fun <T> retry(times: Int, block: () -> T): T {
        var last: Exception? = null
        for (i in 0 until times) {
            val t = token
            try {
                return block()
            } catch (e: Exception) {
                last = e
                if (i == times - 1) break
                setStatus("Reconnecting...")
                try {
                    Thread.sleep(300L * (i + 1))
                } catch (ie: InterruptedException) {
                    break
                }
                if (e is AuthException || i >= 1) reconnect(t)
            }
        }
        throw last ?: IOException("failed")
    }

    // ---- browsing: memory cache + saved copy on disk (works with no connection) ----
    private fun cacheKey(): String = if (sid.isNotEmpty()) sid else host

    private fun fmtDate(t: Long): String = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date(t))

    private fun parseItems(txt: String): List<Item> {
        val arr = JSONArray(txt)
        val out = ArrayList<Item>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(Item(o.getString("n"), o.getBoolean("d"), o.getLong("s")))
        }
        return out
    }

    private fun show(p: String, list: List<Item>) {
        if (p != path) {
            picked.clear()
            selecting = false
        }
        items = list
        path = p
        picked.retainAll(list.map { it.name }.toSet())
        updateSel()
        pathView.text = "/$p"
        if (shown != p) lv.setSelection(0)
        shown = p
    }

    /** Shows the saved copy of a folder. Returns false if this folder was never saved. */
    private fun showSaved(p: String, note: String): Boolean {
        val saved = Offline.load(applicationContext, cacheKey(), p) ?: return false
        val list = parseItems(saved.second)
        runOnUiThread {
            if (want == p) show(p, list)
            status.text = "$note - saved copy from ${fmtDate(saved.first)}"
        }
        return true
    }

    private fun load(p: String) {
        want = p
        cache[p]?.let { show(p, it) }
        if (offline) {
            if (!showSaved(p, "Offline")) {
                toast("Not saved yet. Open this folder once while connected.")
                if (shown == null) show(p, emptyList())
            }
            return
        }
        pool.execute {
            try {
                val txt = retry(3) {
                    val c = conn("list", p)
                    if (c.responseCode != 200) fail(c)
                    c.inputStream.bufferedReader().use { it.readText() }
                }
                val res = parseItems(txt)
                cache[p] = res
                Offline.save(applicationContext, cacheKey(), p, txt)
                runOnUiThread {
                    if (want == p) show(p, res)
                    status.text = "Connected"
                }
            } catch (e: Exception) {
                if (showSaved(p, "Not connected")) {
                    toast("Not connected - showing saved copy")
                } else {
                    setStatus("Not connected")
                    toast("Failed: ${e.message}")
                }
            }
        }
    }

    // ---- selective sync: only what is selected here is ever synced ----
    private fun addSync(rel: String, dir: Boolean) {
        if (sid.isEmpty()) {
            toast("Sync needs a remembered phone: connect with 'Remember this phone' ticked")
            return
        }
        toast(SyncStore.addSelection(applicationContext, sid, sname, rel, dir))
    }

    private fun goUp() {
        if (selecting) endSelect()
        else if (path.isEmpty()) finish() else load(path.substringBeforeLast('/', ""))
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = goUp()

    private fun open(item: Item) {
        val rel = if (path.isEmpty()) item.name else "$path/${item.name}"
        if (item.dir) {
            load(rel)
            return
        }
        val e = extOf(item.name)
        val saved = savedCopy(rel, item.size)
        if (saved != null) {
            openSaved(saved, rel, item)
            return
        }
        if (offline) {
            toast("Not saved offline")
            return
        }
        val canView = e in VIDEO || e in AUDIO || e in IMAGE
        val labels = ArrayList<String>()
        labels.add("Open with...")
        if (canView) labels.add("Play / View here")
        labels.add("Download")
        labels.add("Save offline")
        labels.add("Sync (keep a copy)")
        AlertDialog.Builder(this).setTitle(item.name).setItems(labels.toTypedArray()) { _, w ->
            when (labels[w]) {
                "Sync (keep a copy)" -> addSync(rel, false)
                "Open with..." -> openWith(rel, item)
                "Save offline" -> runBatch(listOf(item), true)
                "Play / View here" -> {
                    History.add(applicationContext, "play", item.name, item.size, true, 0.0, sname, "")
                    startActivity(
                        Intent(this, PlayerActivity::class.java)
                            .putExtra("url", Net.url(host, "file", rel, token))
                            .putExtra("name", item.name)
                    )
                }
                else -> download(rel, item.name, item.size)
            }
        }.show()
    }

    // ---- multiple select ----
    private fun relOf(name: String) = if (path.isEmpty()) name else "$path/$name"

    private fun toggle(name: String) {
        if (!picked.remove(name)) picked.add(name)
        updateSel()
    }

    private fun endSelect() {
        selecting = false
        picked.clear()
        updateSel()
    }

    private fun updateSel() {
        selBar.visibility = if (selecting) View.VISIBLE else View.GONE
        selBtn.text = if (selecting) "Cancel" else "Select"
        countView.text = "${picked.size} of ${items.size} selected"
        allBtn.text = if (items.isNotEmpty() && picked.size == items.size) "Unselect all" else "Select all"
        downBtn.isEnabled = !offline && !busy && picked.isNotEmpty()
        offBtn.isEnabled = !offline && !busy && picked.isNotEmpty()
        ad.notifyDataSetChanged()
    }

    private fun row(item: Item, old: View?): View {
        val r = (old as? LinearLayout) ?: LinearLayout(this).also {
            it.gravity = Gravity.CENTER_VERTICAL
            it.setPadding(dp(10), dp(8), dp(10), dp(8))
            val check = CheckBox(this)
            check.isClickable = false
            check.isFocusable = false
            val img = ImageView(this)
            img.scaleType = ImageView.ScaleType.CENTER_CROP
            val text = TextView(this)
            text.textSize = 16f
            text.setPadding(dp(8), dp(6), 0, dp(6))
            it.addView(check)
            it.addView(img, LinearLayout.LayoutParams(dp(48), dp(48)))
            it.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val check = r.getChildAt(0) as CheckBox
        val img = r.getChildAt(1) as ImageView
        val text = r.getChildAt(2) as TextView
        check.visibility = if (selecting) View.VISIBLE else View.GONE
        check.isChecked = item.name in picked
        val saved = if (item.dir) null else savedCopy(relOf(item.name), item.size)
        text.text = if (item.dir) "[+]  ${item.name}"
        else "${item.name}  (${fmtSize(item.size)})" + if (saved != null) "  \u2713 offline" else ""
        img.setImageDrawable(null)
        img.tag = saved?.path
        if (saved != null && extOf(item.name) in IMAGE) {
            img.visibility = View.VISIBLE
            thumb(saved, img)
        } else img.visibility = View.GONE
        return r
    }

    private fun thumb(f: File, img: ImageView) {
        val key = f.path
        thumbs.get(key)?.let { img.setImageBitmap(it); return }
        pool.execute {
            val o = BitmapFactory.Options()
            o.inJustDecodeBounds = true
            BitmapFactory.decodeFile(key, o)
            var s = 1
            while (o.outWidth / s > 192 || o.outHeight / s > 192) s *= 2
            val o2 = BitmapFactory.Options()
            o2.inSampleSize = s
            val bmp = BitmapFactory.decodeFile(key, o2) ?: return@execute
            thumbs.put(key, bmp)
            runOnUiThread { if (img.tag == key) img.setImageBitmap(bmp) }
        }
    }

    // ---- offline copies ----
    private fun savedCopy(rel: String, size: Long): File? {
        val f = Offline.copy(applicationContext, cacheKey(), rel) ?: return null
        return if (f.isFile && f.length() == size) f else null
    }

    private fun openSaved(f: File, rel: String, item: Item) {
        val e = extOf(item.name)
        if (e in IMAGE) {
            val list = items.mapNotNull { x ->
                if (x.dir || extOf(x.name) !in IMAGE) null
                else savedCopy(relOf(x.name), x.size)?.let { Pair(Uri.fromFile(it).toString(), x.name) }
            }
            PlayerActivity.gallery = list
        }
        if (e in VIDEO || e in AUDIO || e in IMAGE) {
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .putExtra("url", Uri.fromFile(f).toString()).putExtra("name", item.name)
            )
        } else {
            try {
                Opener.openFile(this, f, item.name)
            } catch (ex: Exception) {
                toast("No app can open this")
            }
        }
    }

    // ---- download / save offline many files (folders included) ----
    private fun batch(keep: Boolean) {
        val chosen = items.filter { it.name in picked }
        endSelect()
        runBatch(chosen, keep)
    }

    private fun collect(rel: String, item: Item, out: MutableList<Pair<String, Item>>) {
        if (!item.dir) {
            out.add(Pair(rel, item))
            return
        }
        val txt = retry(3) {
            val c = conn("list", rel)
            if (c.responseCode != 200) fail(c)
            c.inputStream.bufferedReader().use { it.readText() }
        }
        Offline.save(applicationContext, cacheKey(), rel, txt)
        for (x in parseItems(txt)) collect("$rel/${x.name}", x, out)
    }

    private fun runBatch(chosen: List<Item>, keep: Boolean) {
        if (chosen.isEmpty()) return
        if (busy) {
            toast("Wait for the current download")
            return
        }
        busy = true
        val base = path
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pool.execute {
            var ok = 0
            var bad = 0
            try {
                val files = ArrayList<Pair<String, Item>>()
                setStatus("Reading list...")
                for (x in chosen) collect(if (base.isEmpty()) x.name else "$base/${x.name}", x, files)
                val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                for ((n, pair) in files.withIndex()) {
                    val (rel, item) = pair
                    var part: File? = null
                    try {
                        var target = if (keep) {
                            Offline.copy(applicationContext, cacheKey(), rel) ?: throw IOException("bad name")
                        } else {
                            val sub = if (base.isEmpty()) rel else rel.removePrefix("$base/")
                            val f = File(downloads, sub)
                            if (!f.canonicalPath.startsWith(downloads.canonicalPath + "/")) throw IOException("bad name")
                            f
                        }
                        if (!keep || savedCopy(rel, item.size) == null) {
                            val dir = target.parentFile ?: throw IOException("bad folder")
                            dir.mkdirs()
                            if (!keep && target.exists()) target = File(dir, "${System.currentTimeMillis()}_${item.name}")
                            val tmp = File(dir, target.name + ".part")
                            part = tmp
                            tmp.delete()
                            val sp = fetchTo(rel, item.size, tmp, "${n + 1}/${files.size} ${item.name}")
                            if (keep) target.delete()
                            if (!tmp.renameTo(target)) throw IOException("cannot save")
                            if (!keep) History.add(applicationContext, "down", item.name, item.size, true, sp, sname, target.absolutePath)
                        }
                        ok++
                    } catch (e: Exception) {
                        part?.delete()
                        bad++
                    }
                }
                val what = if (keep) "saved offline" else "saved to Downloads"
                setStatus("$ok $what" + if (bad > 0) ", $bad failed" else "")
            } catch (e: Exception) {
                setStatus("Failed: ${e.message}")
            }
            runOnUiThread {
                busy = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                updateSel()
            }
        }
    }

    /** Lets the user pick the app. Video / audio stream straight into it; other types are fetched first. */
    private fun openWith(rel: String, item: Item) {
        History.add(applicationContext, "play", item.name, item.size, true, 0.0, sname, "")
        val e = extOf(item.name)
        if (e in VIDEO || e in AUDIO) {
            try {
                Opener.openUrl(this, Net.url(host, "file", rel, token), item.name)
            } catch (ex: Exception) {
                toast("No app can open this")
            }
            return
        }
        pool.execute {
            val dir = File(cacheDir, "open")
            dir.mkdirs()
            val f = File(dir, item.name)
            try {
                f.delete()
                fetchTo(rel, item.size, f, "Opening ${item.name}")
                setStatus("Ready: ${item.name}")
                runOnUiThread {
                    try {
                        Opener.openFile(this, f, item.name)
                    } catch (ex: Exception) {
                        toast("No app can open this")
                    }
                }
            } catch (ex: Exception) {
                f.delete()
                setStatus("Failed")
                toast("Failed: ${ex.message}")
            }
        }
    }

    // ---- fast transfers: many parallel connections, work-queue of blocks, auto-retry ----
    @Suppress("DEPRECATION")
    private fun wifiMode(): Int =
        if (android.os.Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF

    private inline fun <T> locked(block: () -> T): T {
        val wl = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(wifiMode(), "phonelink:xfer")
        val pw = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonelink:xfer")
        wl.acquire()
        pw.acquire(30 * 60 * 1000L)
        try {
            return block()
        } finally {
            if (wl.isHeld) wl.release()
            if (pw.isHeld) pw.release()
        }
    }

    private fun mbps(bytes: Long, t0: Long): Double {
        val sec = maxOf(0.001, (System.nanoTime() - t0) / 1e9)
        return bytes / 1048576.0 / sec
    }

    /** Runs [workers] threads; each takes the next free block until all blocks are done. */
    private fun transfer(
        workers: Int, blocks: Int, label: String, total: Long, done: AtomicLong, t0: Long,
        job: (Int, AtomicBoolean) -> Unit
    ) {
        val next = AtomicInteger(0)
        val abort = AtomicBoolean(false)
        val err = AtomicReference<Exception?>(null)
        val latch = CountDownLatch(workers)
        for (w in 0 until workers) {
            pool.execute {
                try {
                    while (!abort.get()) {
                        val b = next.getAndIncrement()
                        if (b >= blocks) break
                        job(b, abort)
                    }
                } catch (ex: Exception) {
                    err.compareAndSet(null, ex)
                    abort.set(true)
                } finally {
                    latch.countDown()
                }
            }
        }
        while (!latch.await(400, TimeUnit.MILLISECONDS)) {
            val d = done.get()
            val pct = if (total > 0) d * 100 / total else 0
            setStatus("$label  $pct%  ${fmtSpeed(mbps(d, t0))}")
        }
        err.get()?.let { throw it }
    }

    /** Downloads a whole remote file into [t]. Returns the average MB/s. */
    private fun fetchTo(rel: String, size: Long, t: File, label: String): Double {
        val t0 = System.nanoTime()
        val done = AtomicLong(0)
        locked {
            if (size == 0L) {
                t.createNewFile()
            } else {
                RandomAccessFile(t, "rw").use { raf ->
                    raf.setLength(size)
                    val ch = raf.channel
                    val blocks = ((size + BLOCK - 1) / BLOCK).toInt()
                    transfer(minOf(WORKERS, blocks), blocks, label, size, done, t0) { b, abort ->
                        val s = b * BLOCK
                        fetchRange(rel, s, minOf(size - 1, s + BLOCK - 1), ch, done, abort)
                    }
                }
            }
        }
        return mbps(done.get(), t0)
    }

    private fun download(rel: String, name: String, size: Long) {
        pool.execute {
            var target: File? = null
            try {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                var t = File(dir, name)
                if (t.exists()) t = File(dir, "${System.currentTimeMillis()}_$name")
                target = t
                val sp = fetchTo(rel, size, t, "Down $name")
                setStatus("Saved Downloads/${t.name}  avg ${fmtSpeed(sp)}")
                History.add(applicationContext, "down", name, size, true, sp, sname, t.absolutePath)
            } catch (e: Exception) {
                target?.delete()
                setStatus("Download failed")
                toast("Download failed: ${e.message}")
                History.add(applicationContext, "down", name, size, false, 0.0, sname, "")
            }
        }
    }

    /**
     * Downloads bytes s..e. The block is collected in memory and written to storage in ONE big write
     * (many tiny writes are very slow on phone storage). Survives dropped connections.
     */
    private fun fetchRange(rel: String, s: Long, e: Long, ch: FileChannel, done: AtomicLong, abort: AtomicBoolean) {
        val len = (e - s + 1).toInt()
        val buf = ByteArray(len)
        var got = 0
        var tries = 0
        while (got < len) {
            if (abort.get()) throw IOException("cancelled")
            val before = got
            val t = token
            try {
                val c = conn("file", rel)
                c.setRequestProperty("Range", "bytes=${s + got}-$e")
                if (c.responseCode != 206) fail(c)
                c.inputStream.use { ins ->
                    while (got < len) {
                        val n = ins.read(buf, got, len - got)
                        if (n < 0) break
                        got += n
                        done.addAndGet(n.toLong())
                    }
                }
                if (got < len) throw IOException("Connection dropped")
            } catch (ex: IOException) {
                if (got > before) tries = 0
                if (++tries > 8 || abort.get()) throw ex
                try {
                    Thread.sleep(minOf(3000L, 300L * tries))
                } catch (ie: InterruptedException) {
                    throw ex
                }
                if (ex is AuthException || tries >= 2) reconnect(t)
            }
        }
        val bb = ByteBuffer.wrap(buf, 0, len)
        var p = s
        while (bb.hasRemaining()) p += ch.write(bb, p)
    }

    /** Pure network speed (no storage on either phone): shows whether Wi-Fi or storage is the limit. */
    private fun speedTest() {
        setStatus("Testing network speed...")
        pool.execute {
            val total = AtomicLong(0)
            val stop = AtomicBoolean(false)
            val bad = AtomicReference<Exception?>(null)
            val latch = CountDownLatch(4)
            val t0 = System.nanoTime()
            for (i in 0 until 4) {
                pool.execute {
                    try {
                        val c = conn("speed", "", "&mb=512")
                        if (c.responseCode != 200) fail(c)
                        val buf = ByteArray(1 shl 18)
                        c.inputStream.use { ins ->
                            while (!stop.get()) {
                                val n = ins.read(buf)
                                if (n < 0) break
                                total.addAndGet(n.toLong())
                            }
                        }
                    } catch (ex: Exception) {
                        bad.compareAndSet(null, ex)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            try {
                Thread.sleep(6000)
            } catch (ie: InterruptedException) {
            }
            stop.set(true)
            val r = mbps(total.get(), t0)
            latch.await(3, TimeUnit.SECONDS)
            if (total.get() == 0L) {
                setStatus("Speed test failed")
                toast("Speed test failed: ${bad.get()?.message}")
            } else {
                setStatus("Network speed: ${fmtSpeed(r)}  (4 streams, 6 s)")
            }
        }
    }

    // ---- sending files to the other phone ----
    private fun pickFiles() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        startActivityForResult(i, 7)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 7 || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        } else data.data?.let { uris.add(it) }
        val target = path
        pool.execute {
            for (u in uris) {
                try {
                    upload(u, target)
                } catch (e: Exception) {
                    toast("Upload failed: ${e.message}")
                }
            }
            runOnUiThread { load(target) }
        }
    }

    private fun upload(u: Uri, dir: String) {
        var name = "file"
        var size = -1L
        contentResolver.query(u, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) name = c.getString(ni)
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
            }
        }
        if (size < 0) throw Exception("unknown size")
        val fname = name
        val total = size
        val t0 = System.nanoTime()
        val done = AtomicLong(0)
        val prot = protRx.containsMatchIn(dir)
        try {
            locked {
                if (total < (8L shl 20) || prot) {
                    retry(3) {
                        done.set(0)
                        sendPart(u, dir, fname, 0L, total, total, false, done)
                    }
                } else {
                    val blocks = ((total + UBLOCK - 1) / UBLOCK).toInt()
                    transfer(minOf(WORKERS, blocks), blocks, "Up $fname", total, done, t0) { b, abort ->
                        val s = b * UBLOCK
                        val len = minOf(UBLOCK, total - s)
                        retry(5) {
                            if (abort.get()) throw IOException("cancelled")
                            sendPart(u, dir, fname, s, len, total, true, done)
                        }
                    }
                }
            }
            val sp = mbps(total, t0)
            setStatus("Sent $fname  avg ${fmtSpeed(sp)}")
            History.add(applicationContext, "up", fname, total, true, sp, sname, "")
        } catch (e: Exception) {
            History.add(applicationContext, "up", fname, total, false, 0.0, sname, "")
            throw e
        }
    }

    private fun sendPart(
        u: Uri, dir: String, name: String, off: Long, len: Long, total: Long, ranged: Boolean, done: AtomicLong
    ) {
        val extra = "&name=${Net.enc(name)}" + if (ranged) "&offset=$off&total=$total" else ""
        val c = conn("upload", dir, extra)
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/octet-stream")
        c.setFixedLengthStreamingMode(len)
        c.readTimeout = 120000

        var pfd: ParcelFileDescriptor? = null
        val ins: InputStream = if (ranged) {
            val d = contentResolver.openFileDescriptor(u, "r") ?: throw IOException("cannot open file")
            pfd = d
            FileInputStream(d.fileDescriptor).also { it.channel.position(off) }
        } else {
            contentResolver.openInputStream(u) ?: throw IOException("cannot open file")
        }
        var sent = 0L
        try {
            c.outputStream.use { o ->
                val buf = ByteArray(1 shl 20)
                var left = len
                while (left > 0) {
                    val n = ins.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw IOException("read failed")
                    o.write(buf, 0, n)
                    left -= n
                    sent += n
                    done.addAndGet(n.toLong())
                }
            }
            if (c.responseCode != 200) fail(c)
        } catch (e: Exception) {
            done.addAndGet(-sent)   // retry will count these bytes again
            throw e
        } finally {
            ins.close()
            pfd?.close()
        }
    }
}
