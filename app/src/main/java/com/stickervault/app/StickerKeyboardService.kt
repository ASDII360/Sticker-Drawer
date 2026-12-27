package com.stickervault.app

import android.content.ClipDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Environment
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class StickerKeyboardService : InputMethodService() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var allFiles: List<File> = emptyList()
    private var deleteMode = false

    private lateinit var adapter: KeyboardAdapter
    private lateinit var etSearch: EditText
    private lateinit var btnDelete: Button
    private lateinit var emptyView: TextView

    private val dirs: List<File> by lazy {
        listOf(
            File(filesDir, "stickers"),
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "StickerVault")
        ).onEach { runCatching { it.mkdirs() } }
    }

    private val cache: LruCache<String, Bitmap> by lazy {
        val kb = ((Runtime.getRuntime().maxMemory() / 1024L) / 8L).toInt().coerceAtLeast(2048)
        object : LruCache<String, Bitmap>(kb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    override fun onCreateInputView(): View {
        val d = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121214"))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (290 * d).toInt())
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((8 * d).toInt(), (6 * d).toInt(), (8 * d).toInt(), (6 * d).toInt())
            setBackgroundColor(Color.parseColor("#1A1C1E"))
        }

        val btnSwitch = ImageButton(this).apply {
            val s = (36 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(s, s).apply { marginEnd = (6 * d).toInt() }
            setBackgroundResource(android.R.color.transparent)
            setImageResource(android.R.drawable.ic_menu_agenda)
            setColorFilter(Color.parseColor("#B0B7C3"))
            setOnClickListener { switchToGboard() }
        }

        etSearch = EditText(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, (36 * d).toInt(), 1f).apply { marginEnd = (6 * d).toInt() }
            hint = "Search Sticker Vault..."
            setHintTextColor(Color.parseColor("#7A808B"))
            setTextColor(Color.WHITE)
            textSize = 13f
            isSingleLine = true
            setPadding((10 * d).toInt(), 0, (10 * d).toInt(), 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#25282D"))
                cornerRadius = 18 * d
            }
        }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applyFilter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        btnDelete = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (32 * d).toInt())
            text = "Delete"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor("#EF5350"))
            setPadding((10 * d).toInt(), 0, (10 * d).toInt(), 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A1C1E"))
                cornerRadius = 16 * d
            }
            setOnClickListener { toggleDelete() }
        }

        topBar.addView(btnSwitch)
        topBar.addView(etSearch)
        topBar.addView(btnDelete)

        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        adapter = KeyboardAdapter(cache, { deleteMode }) { file ->
            if (deleteMode) deleteFile(file) else commitSticker(file)
        }

        val rv = RecyclerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            layoutManager = GridLayoutManager(this@StickerKeyboardService, 3)
            setHasFixedSize(true)
            itemAnimator = null
            adapter = this@StickerKeyboardService.adapter
        }

        emptyView = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
            text = "No stickers yet.\nAdd stickers in Sticker Vault."
            setTextColor(Color.parseColor("#7A808B"))
            textSize = 13f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }

        frame.addView(rv)
        frame.addView(emptyView)
        root.addView(topBar)
        root.addView(frame)
        return root
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        loadFiles()
    }

    private fun loadFiles() {
        scope.launch {
            allFiles = withContext(Dispatchers.IO) {
                dirs.flatMap { it.listFiles()?.filter { f -> f.isFile && f.length() > 0L }.orEmpty() }
                    .distinctBy { it.name }
                    .sortedByDescending { it.lastModified() }
            }
            applyFilter(etSearch.text?.toString().orEmpty())
        }
    }

    private fun applyFilter(query: String) {
        val q = query.trim().lowercase()
        val list = if (q.isEmpty()) allFiles else allFiles.filter { it.name.lowercase().contains(q) }
        adapter.submitList(list)
        emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun toggleDelete() {
        deleteMode = !deleteMode
        btnDelete.text = if (deleteMode) "Done" else "Delete"
        adapter.notifyDataSetChanged()
    }

    private fun deleteFile(file: File) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) { file.delete() }
            if (ok) {
                cache.remove(file.absolutePath)
                loadFiles()
                Toast.makeText(this@StickerKeyboardService, "Deleted", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun commitSticker(file: File) {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo ?: return
        val mime = when {
            file.name.endsWith(".png", true) -> "image/png"
            file.name.endsWith(".webp", true) -> "image/webp"
            file.name.endsWith(".gif", true) -> "image/gif"
            else -> "image/jpeg"
        }
        val uri = FileProvider.getUriForFile(this, "\$packageName.fileprovider", file)
        val contentInfo = InputContentInfoCompat(uri, ClipDescription("Sticker", arrayOf(mime)), null)
        val ok = InputConnectionCompat.commitContent(
            ic,
            info,
            contentInfo,
            InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
            null
        )
        if (!ok) {
            Toast.makeText(this, "Chat doesn't accept direct sticker insert", Toast.LENGTH_SHORT).show()
        }
    }

    private fun switchToGboard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            switchInputMethod("com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME")
        } else {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private inner class KeyboardAdapter(
        private val cache: LruCache<String, Bitmap>,
        private val isDeleteMode: () -> Boolean,
        private val onTap: (File) -> Unit
    ) : RecyclerView.Adapter<KeyboardAdapter.Holder>() {

        private val items = mutableListOf<File>()

        fun submitList(newItems: List<File>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val d = parent.resources.displayMetrics.density
            val size = (84 * d).toInt()
            val pad = (4 * d).toInt()
            val container = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, size).apply {
                    setMargins(pad, pad, pad, pad)
                }
            }
            val iv = ImageView(parent.context).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#1C1E22"))
            }
            val badge = TextView(parent.context).apply {
                text = "X"
                setTextColor(Color.WHITE)
                textSize = 11f
                gravity = Gravity.CENTER
                val b = (20 * d).toInt()
                layoutParams = FrameLayout.LayoutParams(b, b, Gravity.TOP or Gravity.END).apply {
                    setMargins((4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt())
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
            holder.badge.visibility = if (isDeleteMode()) View.VISIBLE else View.GONE

            cache.get(key)?.let {
                holder.iv.setImageBitmap(it)
            } ?: run {
                holder.iv.setImageBitmap(null)
                holder.job = scope.launch {
                    val bmp = withContext(Dispatchers.IO) { decodeSampled(file, 160, 160) }
                    if (bmp != null) {
                        cache.put(key, bmp)
                        if (holder.bindingAdapterPosition == position) holder.iv.setImageBitmap(bmp)
                    }
                }
            }
            holder.itemView.setOnClickListener { onTap(file) }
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
