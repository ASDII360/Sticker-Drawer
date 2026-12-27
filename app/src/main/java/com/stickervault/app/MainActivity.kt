package com.stickervault.app

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.UUID
import java.util.regex.Pattern

class MainActivity : AppCompatActivity() {

    private lateinit var drawerLayout: DrawerLayout
    private lateinit var gridAdapter: StickerGridAdapter
    private var allStickers: List<File> = emptyList()
    private var deleteMode: Boolean = false
    private var lastRefreshTime: Long = 0L

    private val internalDir: File by lazy {
        File(filesDir, "stickers").apply { mkdirs() }
    }

    private val publicDir: File by lazy {
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "StickerVault")
            .apply { runCatching { mkdirs() } }
    }

    private val thumbCache: LruCache<String, Bitmap> by lazy {
        val maxKb = ((Runtime.getRuntime().maxMemory() / 1024L) / 8L).toInt().coerceAtLeast(2048)
        object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
            if (uris.isNotEmpty()) importImageUris(uris)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        drawerLayout = findViewById(R.id.drawer_layout)
        val sidePanel = findViewById<FrameLayout>(R.id.nav_side_panel)
        populateSidePanel(sidePanel)

        val btnHowToUse = findViewById<Button>(R.id.btn_how_to_use)
        val btnAdd = findViewById<Button>(R.id.btn_add_sticker)
        val btnDelete = findViewById<Button>(R.id.btn_delete_sticker)
        val etSearch = findViewById<EditText>(R.id.et_search)
        val rvStickers = findViewById<RecyclerView>(R.id.rv_stickers)

        btnHowToUse.setOnClickListener { drawerLayout.openDrawer(Gravity.START) }
        btnAdd.setOnClickListener { pickImageLauncher.launch("image/*") }
        btnAdd.setOnLongClickListener {
            importFromClipboard()
            true
        }

        btnDelete.setOnClickListener {
            deleteMode = !deleteMode
            btnDelete.text = if (deleteMode) "Done" else "Delete"
            gridAdapter.setDeleteMode(deleteMode)
            Toast.makeText(
                this,
                if (deleteMode) "Tap a sticker to delete" else "Delete mode off",
                Toast.LENGTH_SHORT
            ).show()
        }

        gridAdapter = StickerGridAdapter(
            cache = thumbCache,
            isDeleteMode = { deleteMode },
            onClick = { file ->
                if (deleteMode) confirmDelete(file) else shareSticker(file)
            },
            onLongClick = { file -> confirmDelete(file) }
        )

        rvStickers.layoutManager = GridLayoutManager(this, 3)
        rvStickers.setHasFixedSize(true)
        rvStickers.itemAnimator = null
        rvStickers.adapter = gridAdapter

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applyFilter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        refreshStickers(force = true)
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (SystemClock.elapsedRealtime() - lastRefreshTime > 2000L) {
            refreshStickers(findViewById<EditText>(R.id.et_search)?.text?.toString().orEmpty())
        }
    }

    private fun populateSidePanel(panel: FrameLayout) {
        panel.removeAllViews()
        val d = resources.displayMetrics.density
        val scroll = ScrollView(this).apply {
            setPadding((16 * d).toInt(), (20 * d).toInt(), (16 * d).toInt(), (20 * d).toInt())
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(this).apply {
            text = "How to Use"
            setTextColor(Color.WHITE)
            textSize = 20f
            setPadding(0, 0, 0, (12 * d).toInt())
        }
        val body = TextView(this).apply {
            text = """
                1. Enable Sticker Vault Keyboard
                   Settings -> System -> Languages & input -> On-screen keyboard -> Manage keyboards -> turn Sticker Vault Keyboard ON.

                2. Add Stickers
                   - Tap + Add to pick images from gallery.
                   - Long-press + Add to import a copied Pinterest or Google link.
                   - Share an image or link straight into Sticker Vault.

                3. Send in Chats
                   - Tap the keyboard / switcher icon and select Sticker Vault Keyboard.
                   - Tap a sticker to insert it (or pick from Pictures/StickerVault in Gallery).
                   - Tap the switcher icon to return to Gboard.

                4. Delete Stickers
                   - Tap Delete, or long-press any sticker.
            """.trimIndent()
            setTextColor(Color.parseColor("#D6DCE5"))
            textSize = 14f
            setLineSpacing(6f, 1.2f)
        }
        val btnSettings = Button(this).apply {
            text = "Open Keyboard Settings"
            isAllCaps = false
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (16 * d).toInt() }
            layoutParams = lp
            setOnClickListener { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
        }
        box.addView(title)
        box.addView(body)
        box.addView(btnSettings)
        scroll.addView(box)
        panel.addView(scroll)
    }

    private fun refreshStickers(query: String = "", force: Boolean = false) {
        if (!force && SystemClock.elapsedRealtime() - lastRefreshTime < 1000L) return
        lastRefreshTime = SystemClock.elapsedRealtime()
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) {
                listOf(internalDir, publicDir)
                    .flatMap { it.listFiles()?.filter { f -> f.isFile && f.length() > 0L }.orEmpty() }
                    .distinctBy { it.name }
                    .sortedByDescending { it.lastModified() }
            }
            allStickers = files
            applyFilter(query)
        }
    }

    private fun applyFilter(query: String) {
        val q = query.trim().lowercase()
        val filtered = if (q.isEmpty()) allStickers else allStickers.filter { it.name.lowercase().contains(q) }
        gridAdapter.submitList(filtered)
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this)
            .setTitle("Delete sticker?")
            .setMessage(file.name)
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    val deleted = withContext(Dispatchers.IO) {
                        val a = file.delete()
                        val peer = if (file.parentFile == internalDir) File(publicDir, file.name) else File(internalDir, file.name)
                        val b = peer.takeIf { it.exists() }?.delete() ?: true
                        a || b
                    }
                    if (deleted) {
                        thumbCache.remove(file.absolutePath)
                        refreshStickers(findViewById<EditText>(R.id.et_search)?.text?.toString().orEmpty(), force = true)
                        Toast.makeText(this@MainActivity, "Deleted", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                if (intent.type?.startsWith("image/") == true) {
                    val uri = getStreamUri(intent)
                    if (uri != null) importImageUris(listOf(uri))
                } else {
                    val url = extractFirstUrl(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())
                    if (url != null) importImageFromUrl(url)
                }
            }
        }
    }

    private fun importFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        val url = extractFirstUrl(text)
        if (url != null) {
            Toast.makeText(this, "Importing link...", Toast.LENGTH_SHORT).show()
            importImageFromUrl(url)
        } else {
            pickImageLauncher.launch("image/*")
        }
    }

    private fun importImageUris(uris: List<Uri>) {
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                var saved = 0
                for (uri in uris) {
                    runCatching {
                        val ext = guessExtension(contentResolver.getType(uri), uri.toString())
                        val name = "sticker_${UUID.randomUUID()}.$ext"
                        val dest = File(internalDir, name)
                        contentResolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(dest).use { out -> input.copyTo(out) }
                        }
                        if (dest.length() > 0L) {
                            runCatching {
                                File(publicDir, name).takeIf { it.parentFile?.canWrite() == true }?.let { pub ->
                                    dest.inputStream().use { i -> FileOutputStream(pub).use { o -> i.copyTo(o) } }
                                }
                            }
                            saved++
                        } else {
                            dest.delete()
                        }
                    }
                }
                saved
            }
            refreshStickers(findViewById<EditText>(R.id.et_search)?.text?.toString().orEmpty(), force = true)
            Toast.makeText(this@MainActivity, "Saved \$count sticker(s)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importImageFromUrl(rawUrl: String) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val direct = resolveImageUrl(rawUrl) ?: return@runCatching false
                    downloadSticker(direct)
                }.getOrDefault(false)
            }
            refreshStickers(findViewById<EditText>(R.id.et_search)?.text?.toString().orEmpty(), force = true)
            Toast.makeText(this@MainActivity, if (ok) "Saved from link" else "Not a direct image", Toast.LENGTH_SHORT).show()
        }
    }

    private fun resolveImageUrl(rawUrl: String): String? {
        val cleaned = rawUrl.trim()
        extractImgUrlParam(cleaned)?.let { return it }
        if (looksLikeImageUrl(cleaned)) return cleaned
        val html = fetchText(cleaned) ?: return null
        val patterns = listOf(
            """<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""",
            """<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:image["']""",
            """https://i\.pinimg\.com/[^\s"'<>]+"""
        )
        for (regex in patterns) {
            val m = Pattern.compile(regex, Pattern.CASE_INSENSITIVE).matcher(html)
            if (m.find()) {
                val cand = (if (m.groupCount() >= 1) m.group(1) else m.group(0))?.replace("&amp;", "&")
                if (!cand.isNullOrBlank()) return cand
            }
        }
        return null
    }

    private fun downloadSticker(imageUrl: String): Boolean {
        val conn = (URL(imageUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        return try {
            conn.connect()
            if (conn.responseCode !in 200..299) return false
            val ct = conn.contentType.orEmpty()
            if (ct.startsWith("text/html")) return false
            val ext = guessExtension(ct, imageUrl)
            val name = "sticker_${UUID.randomUUID()}.$ext"
            val dest = File(internalDir, name)
            conn.inputStream.use { i -> FileOutputStream(dest).use { o -> i.copyTo(o) } }
            if (dest.length() > 256L) {
                runCatching {
                    File(publicDir, name).takeIf { it.parentFile?.canWrite() == true }?.let { pub ->
                        dest.inputStream().use { i -> FileOutputStream(pub).use { o -> i.copyTo(o) } }
                    }
                }
                true
            } else {
                dest.delete()
                false
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchText(url: String): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        return try {
            conn.connect()
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText().take(250_000) }
        } finally {
            conn.disconnect()
        }
    }

    private fun extractFirstUrl(text: String): String? {
        val m = Pattern.compile("""https?://[^\s<>"]+""").matcher(text)
        return if (m.find()) m.group(0) else null
    }

    private fun extractImgUrlParam(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        for (key in listOf("imgurl", "mediaurl", "url", "src")) {
            val v = uri.getQueryParameter(key)
            if (!v.isNullOrBlank() && looksLikeImageUrl(v)) return URLDecoder.decode(v, "UTF-8")
        }
        return null
    }

    private fun looksLikeImageUrl(url: String): Boolean {
        val l = url.lowercase()
        return l.contains(".png") || l.contains(".jpg") || l.contains(".jpeg") || l.contains(".webp") || l.contains(".gif")
    }

    private fun guessExtension(mime: String?, src: String): String {
        val m = mime?.lowercase().orEmpty()
        val s = src.lowercase()
        return when {
            m.contains("png") || s.contains(".png") -> "png"
            m.contains("webp") || s.contains(".webp") -> "webp"
            m.contains("gif") || s.contains(".gif") -> "gif"
            else -> "jpg"
        }
    }

    private fun getStreamUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }

    private fun shareSticker(file: File) {
        val uri = FileProvider.getUriForFile(this, "\$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/*"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share sticker"))
    }

    private inner class StickerGridAdapter(
        private val cache: LruCache<String, Bitmap>,
        private val isDeleteMode: () -> Boolean,
        private val onClick: (File) -> Unit,
        private val onLongClick: (File) -> Unit
    ) : RecyclerView.Adapter<StickerGridAdapter.Holder>() {

        private val items = mutableListOf<File>()
        private var showBadges = false

        fun submitList(newItems: List<File>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        fun setDeleteMode(enabled: Boolean) {
            showBadges = enabled
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val d = parent.resources.displayMetrics.density
            val size = (112 * d).toInt()
            val pad = (4 * d).toInt()
            val container = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, size).apply {
                    setMargins(pad, pad, pad, pad)
                }
            }
            val iv = ImageView(parent.context).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#22252B"))
            }
            val badge = TextView(parent.context).apply {
                text = "X"
                setTextColor(Color.WHITE)
                textSize = 12f
                gravity = Gravity.CENTER
                val b = (24 * d).toInt()
                layoutParams = FrameLayout.LayoutParams(b, b, Gravity.TOP or Gravity.END).apply {
                    setMargins((6 * d).toInt(), (6 * d).toInt(), (6 * d).toInt(), (6 * d).toInt())
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#C62828"))
                }
                visibility = View.GONE
            }
            container.addView(iv)
            container.addView(badge)
            return Holder(container, iv, badge)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val file = items[position]
            val key = file.absolutePath
            holder.job?.cancel()
            holder.badge.visibility = if (showBadges || isDeleteMode()) View.VISIBLE else View.GONE

            cache.get(key)?.let {
                holder.iv.setImageBitmap(it)
            } ?: run {
                holder.iv.setImageBitmap(null)
                holder.job = lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.IO) { decodeSampled(file, 256, 256) }
                    if (bmp != null) {
                        cache.put(key, bmp)
                        if (holder.bindingAdapterPosition == position) holder.iv.setImageBitmap(bmp)
                    }
                }
            }

            holder.itemView.setOnClickListener { onClick(file) }
            holder.itemView.setOnLongClickListener { onLongClick(file); true }
        }

        override fun getItemCount(): Int = items.size

        private fun decodeSampled(file: File, reqW: Int, reqH: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outHeight / sample > reqH || bounds.outWidth / sample > reqW) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample.coerceAtLeast(1)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            return BitmapFactory.decodeFile(file.absolutePath, opts)
        }

        inner class Holder(v: View, val iv: ImageView, val badge: TextView) : RecyclerView.ViewHolder(v) {
            var job: Job? = null
        }
    }
}
