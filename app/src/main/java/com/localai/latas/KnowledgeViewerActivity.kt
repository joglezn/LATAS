// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.localai.latas.db.AppDatabase
import com.localai.latas.knowledge.KnowledgeStore
import com.localai.latas.knowledge.PageRenderer
import com.localai.latas.knowledge.PageText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Opens a source of an answer: the document at the page where the piece was found, with the quote highlighted on the page.
 * A PDF is drawn page by page (previous / next / go to a page) and can be searched; a text file is shown whole with the piece
 * highlighted and can be searched too. Without the stored original (a document added before this was kept) it shows the quoted passage.
 */
class KnowledgeViewerActivity : AppCompatActivity() {
    private lateinit var title: TextView
    private lateinit var passage: TextView
    private lateinit var page: ImageView
    private lateinit var sheet: FrameLayout
    private lateinit var marks: Marks
    private lateinit var pageBox: ScrollView
    private lateinit var textScroll: ScrollView
    private lateinit var body: TextView
    private lateinit var prev: MaterialButton
    private lateinit var next: MaterialButton
    private lateinit var go: MaterialButton
    private lateinit var external: MaterialButton
    private lateinit var searchRow: View
    private lateinit var query: EditText
    private lateinit var count: TextView

    private var pdf: File? = null
    private var pages = 0
    private var current = 1
    private var docName = ""
    private var zoom = 1f
    private var quote: List<String> = emptyList()
    private var quotePage = 0
    private var words: PageText.Words? = null
    private var allPages: List<List<String>>? = null

    /** Matches of the search: (page, first word) for a PDF; the start offset in `page` slot 0 for a text file. */
    private var matches: List<Pair<Int, Int>> = emptyList()
    private var at = -1
    private var queryWords: List<String> = emptyList()
    private var textFile: String? = null
    private var textPiece = ""

    /** Draws the highlights over the page (rectangles in fractions of the page, so zooming needs no redraw of anything else). */
    private class Marks(context: Context) : View(context) {
        class Mark(val l: Float, val t: Float, val r: Float, val b: Float, val color: Int)
        var list: List<Mark> = emptyList()
        private val paint = Paint()
        override fun onDraw(c: Canvas) {
            for (m in list) { paint.color = m.color; c.drawRect(m.l * width, m.t * height, m.r * width, m.b * height, paint) }
        }
    }

    /** Page width = screen width x [z] (1 to 5). */
    private fun setZoom(z: Float) {
        zoom = z.coerceIn(1f, 5f)
        val w = (resources.displayMetrics.widthPixels * zoom).toInt()
        sheet.layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.WRAP_CONTENT)
        sheet.requestLayout()
    }

    /** A vertical scroll view that reports pinch gestures and double taps (the child scrolls sideways). */
    private class ZoomScroll(context: Context, val onScale: (Float) -> Unit) : ScrollView(context) {
        var onDoubleTap: () -> Unit = {}
        private val scaler = android.view.ScaleGestureDetector(context, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: android.view.ScaleGestureDetector): Boolean { onScale(d.scaleFactor); return true }
        })
        private val taps = android.view.GestureDetector(context, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean { onDoubleTap(); return true }
        })
        override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean { scaler.onTouchEvent(ev); taps.onTouchEvent(ev); return scaler.isInProgress || super.onInterceptTouchEvent(ev) }
        override fun onTouchEvent(ev: android.view.MotionEvent): Boolean { scaler.onTouchEvent(ev); taps.onTouchEvent(ev); return if (scaler.isInProgress) true else super.onTouchEvent(ev) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        title = TextView(this).apply { setTypeface(typeface, Typeface.BOLD); textSize = 16f; setPadding(px(16), px(10), px(16), px(2)); maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
        passage = TextView(this).apply {
            textSize = 13f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            setBackgroundColor(Color.parseColor("#33FFD54F")); setPadding(px(16), px(6), px(16), px(6))
            // Folded to two lines so the page gets the room; a tap shows it whole and another folds it again.
            setOnClickListener { val open = maxLines == 2; maxLines = if (open) Int.MAX_VALUE else 2; ellipsize = if (open) null else TextUtils.TruncateAt.END }
        }
        page = ImageView(this).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_XY }
        marks = Marks(this)
        sheet = FrameLayout(this).apply {
            addView(page, FrameLayout.LayoutParams(-1, -2))
            addView(marks, FrameLayout.LayoutParams(-1, -1))
        }
        // The page fits the screen's width; pinching (or double-tapping) zooms and both directions scroll.
        val zoomable = ZoomScroll(this) { f -> setZoom(zoom * f) }
        zoomable.addView(HorizontalScrollView(this).apply { addView(sheet) })
        zoomable.onDoubleTap = { setZoom(if (zoom > 1.2f) 1f else 2.5f) }
        pageBox = zoomable
        body = TextView(this).apply { textSize = 14f; setTextIsSelectable(true); setPadding(px(16), px(8), px(16), px(16)) }
        textScroll = ScrollView(this).apply { addView(body); visibility = View.GONE }

        prev = MaterialButton(this).apply { text = "◀"; setOnClickListener { show(current - 1) } }
        next = MaterialButton(this).apply { text = "▶"; setOnClickListener { show(current + 1) } }
        go = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { setOnClickListener { askPage() } }
        val searchButton = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "🔍"; setOnClickListener { toggleSearch() }
        }
        external = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "↗"; setOnClickListener { openExternal() }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(px(8), px(2), px(8), px(2)); gravity = Gravity.CENTER_VERTICAL
            addView(prev); addView(go, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)); addView(next)
            addView(searchButton); addView(external)
        }

        query = EditText(this).apply {
            hint = tr("Search words", "Buscar palabras"); inputType = InputType.TYPE_CLASS_TEXT; maxLines = 1; imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEARCH) { runSearch(); true } else false }
        }
        count = TextView(this).apply { textSize = 13f; setPadding(px(6), 0, px(6), 0); minWidth = px(56); gravity = Gravity.CENTER }
        val up = MaterialButton(this).apply { text = "▲"; setOnClickListener { step(-1) } }
        val down = MaterialButton(this).apply { text = "▼"; setOnClickListener { step(1) } }
        searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(px(8), 0, px(8), px(2)); gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
            addView(query, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)); addView(count); addView(up); addView(down)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(com.google.android.material.color.MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface, Color.WHITE))
            addView(title); addView(passage); addView(bar); addView(searchRow)
            addView(pageBox, LinearLayout.LayoutParams(-1, 0, 1f)); addView(textScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(root)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom); insets
        }

        val chunkId = intent.getLongExtra(EXTRA_CHUNK, -1)
        lifecycleScope.launch {
            val store = KnowledgeStore(this@KnowledgeViewerActivity, AppDatabase.getDatabase(this@KnowledgeViewerActivity))
            val found = store.chunk(chunkId)
            if (found == null) {
                Toast.makeText(this@KnowledgeViewerActivity, tr("That source no longer exists (the document was removed or added again).", "Esa fuente ya no existe (se quitó el documento o se añadió de nuevo)."), Toast.LENGTH_LONG).show()
                finish(); return@launch
            }
            val (chunk, doc) = found
            docName = doc.name
            passage.text = "“" + chunk.text + "”"
            // The context marker "[chapter › section] " is not on the page.
            quote = PageText.foldAll(chunk.text.replace(Regex("^\\[[^\\]]{1,200}\\] "), ""))
            quotePage = chunk.page
            val file = store.fileOf(doc.id)
            when {
                file == null -> {
                    title.text = "${doc.name} · ${tr("p.", "pág.")}${chunk.page}"; pageBox.visibility = View.GONE
                    prev.isEnabled = false; next.isEnabled = false; go.isEnabled = false; external.isEnabled = false; searchButton.isEnabled = false
                    passage.maxLines = Int.MAX_VALUE
                }
                file.extension == "pdf" -> {
                    pdf = file
                    pages = withContext(Dispatchers.IO) { PageRenderer.pageCount(file) }
                    show(chunk.page)
                }
                else -> showText(file, chunk.text, doc.name)
            }
        }
    }

    private fun show(n: Int, scrollTo: PageText.Words? = null) {
        val f = pdf ?: return
        current = n.coerceIn(1, maxOf(pages, 1))
        title.text = docName
        go.text = "${tr("p.", "pág.")} $current" + if (pages > 0) " / $pages" else ""
        prev.isEnabled = current > 1
        next.isEnabled = current < pages
        marks.list = emptyList(); marks.invalidate()
        // Drawn at up to 3 screen widths so zooming in stays sharp.
        val width = (resources.displayMetrics.widthPixels * 3).coerceAtMost(3000)
        val shown = current
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) { PageRenderer.render(f, shown, width) }
            if (shown != current) return@launch
            if (bmp != null) { page.setImageBitmap(bmp); setZoom(zoom) }
            else Toast.makeText(this@KnowledgeViewerActivity, tr("The page could not be drawn.", "No se pudo dibujar la página."), Toast.LENGTH_SHORT).show()
            val w = withContext(Dispatchers.IO) { PageText.words(this@KnowledgeViewerActivity, f, shown) }
            if (shown != current) return@launch
            words = w
            highlight()
        }
    }

    /** Quote (yellow) and search matches (orange, the current one stronger) on the page being shown. */
    private fun highlight() {
        val w = words ?: return
        val list = ArrayList<Marks.Mark>()
        fun add(from: Int, to: Int, color: Int) {
            for (i in from..minOf(to, w.norm.size - 1)) list.add(Marks.Mark(w.box[4 * i], w.box[4 * i + 1], w.box[4 * i + 2], w.box[4 * i + 3], color))
        }
        var focus = -1
        if (current == quotePage) PageText.locate(w.norm, quote)?.let { add(it.first, it.last, Color.parseColor("#66FFD54F")); focus = it.first }
        for ((idx, m) in matches.withIndex()) if (m.first == current) {
            val cur = idx == at
            add(m.second, m.second + queryWords.size - 1, if (cur) Color.parseColor("#B3FF6D00") else Color.parseColor("#66FF9800"))
            if (cur) focus = m.second
        }
        marks.list = list; marks.invalidate()
        if (focus >= 0 && focus < w.norm.size) {
            val top = w.box[4 * focus + 1]
            marks.post { pageBox.smoothScrollTo(0, (top * sheet.height - pageBox.height / 4).toInt().coerceAtLeast(0)) }
        }
    }

    private fun askPage() {
        if (pdf == null) return
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; hint = "1 – $pages"; setText(current.toString()); selectAll() }
        AlertDialog.Builder(this)
            .setTitle(tr("Go to page", "Ir a la página"))
            .setView(input)
            .setPositiveButton(tr("Go", "Ir")) { _, _ -> input.text.toString().toIntOrNull()?.let { show(it) } }
            .setNegativeButton(tr("Cancel", "Cancelar"), null)
            .show()
    }

    private fun toggleSearch() {
        val open = searchRow.visibility != View.VISIBLE
        searchRow.visibility = if (open) View.VISIBLE else View.GONE
        if (open) {
            query.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(query, 0)
        } else {
            matches = emptyList(); at = -1; count.text = ""
            if (pdf != null) highlight() else if (textFile != null) paintText(null)
        }
    }

    private fun runSearch() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(query.windowToken, 0)
        val raw = query.text.toString().trim()
        queryWords = PageText.foldAll(raw)
        if (raw.isEmpty()) return
        val f = pdf
        if (f == null) { searchText(raw); return }
        lifecycleScope.launch {
            var all = allPages
            if (all == null) {
                count.text = "…"
                all = withContext(Dispatchers.IO) { PageText.allPages(this@KnowledgeViewerActivity, f) { p, n -> if (p % 10 == 0) runOnUiThread { count.text = "$p/$n" } } }
                allPages = all
            }
            val found = ArrayList<Pair<Int, Int>>()
            if (queryWords.isNotEmpty()) all.forEachIndexed { i, ws -> for (s in PageText.find(ws, queryWords)) found.add((i + 1) to s) }
            matches = found
            if (found.isEmpty()) { at = -1; count.text = tr("none", "ninguno"); highlight(); return@launch }
            // The first match from the page being read on.
            at = found.indexOfFirst { it.first >= current }.let { if (it < 0) 0 else it }
            goToMatch()
        }
    }

    private fun step(d: Int) {
        if (matches.isEmpty()) { if (query.text.isNotBlank()) runSearch(); return }
        at = (at + d + matches.size) % matches.size
        goToMatch()
    }

    private fun goToMatch() {
        count.text = "${at + 1}/${matches.size}"
        if (pdf == null) { paintText(matches[at].second); return }
        val m = matches[at]
        if (m.first != current) show(m.first) else highlight()
    }

    // ---- text files ----------------------------------------------------------------------------------------------------

    /** A text file: all of it, scrolled to the piece, which is highlighted. */
    private fun showText(file: File, piece: String, name: String) {
        title.text = name
        pageBox.visibility = View.GONE; textScroll.visibility = View.VISIBLE
        prev.visibility = View.GONE; next.visibility = View.GONE; go.visibility = View.GONE; external.visibility = View.GONE
        textPiece = piece
        lifecycleScope.launch {
            textFile = withContext(Dispatchers.IO) { file.readText() }
            paintText(null)
        }
    }

    private fun searchText(raw: String) {
        val text = textFile ?: return
        val found = ArrayList<Pair<Int, Int>>()
        var i = text.indexOf(raw, 0, ignoreCase = true)
        while (i >= 0 && found.size < 5000) { found.add(0 to i); i = text.indexOf(raw, i + raw.length, ignoreCase = true) }
        matches = found
        queryWords = listOf(raw)
        if (found.isEmpty()) { at = -1; count.text = tr("none", "ninguno"); paintText(null); return }
        at = 0
        goToMatch()
    }

    /** The piece in yellow, the matches in orange; scrolled to the current match, or to the piece. */
    private fun paintText(focusAt: Int?) {
        val text = textFile ?: return
        val sp = SpannableString(text)
        // The piece has its line breaks joined: look for its first words with any whitespace between them.
        val words = textPiece.split(' ').filter { it.isNotBlank() }.take(8)
        val m = if (words.isEmpty()) null else Regex(words.joinToString("\\s+") { Regex.escape(it) }).find(text)
        if (m != null) sp.setSpan(BackgroundColorSpan(Color.parseColor("#66FFD54F")), m.range.first, minOf(text.length, m.range.first + textPiece.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val len = (queryWords.firstOrNull() ?: "").length
        if (len > 0) for ((idx, mm) in matches.withIndex()) {
            val color = if (idx == at) Color.parseColor("#B3FF6D00") else Color.parseColor("#66FF9800")
            sp.setSpan(BackgroundColorSpan(color), mm.second, minOf(text.length, mm.second + len), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        body.text = sp
        val target = focusAt ?: m?.range?.first
        if (target != null) body.post { textScroll.scrollTo(0, ((body.layout?.getLineTop(body.layout.getLineForOffset(target)) ?: 0) - textScroll.height / 4).coerceAtLeast(0)) }
    }

    private fun openExternal() {
        val f = pdf ?: return
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            Toast.makeText(this, tr("No app can open PDFs.", "Ninguna app puede abrir PDFs."), Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val EXTRA_CHUNK = "chunk"
        fun open(context: Context, chunkId: Long) =
            context.startActivity(Intent(context, KnowledgeViewerActivity::class.java).putExtra(EXTRA_CHUNK, chunkId))
    }
}
