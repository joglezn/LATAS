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
    private lateinit var pageBox: PageView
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val surface = com.google.android.material.color.MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface, Color.WHITE)
        val onSurface = com.google.android.material.color.MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, Color.BLACK)
        fun chrome(alpha: Int) = Color.argb(alpha, Color.red(surface), Color.green(surface), Color.blue(surface))
        fun flat(label: String, click: () -> Unit) = TextView(this).apply {
            text = label; textSize = 20f; setTextColor(onSurface); gravity = Gravity.CENTER
            minWidth = px(44); minHeight = px(44); setPadding(px(6), 0, px(6), 0); setOnClickListener { click() }
        }

        title = TextView(this).apply { setTypeface(typeface, Typeface.BOLD); textSize = 15f; setTextColor(onSurface); maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }
        // One view draws the page: it fits the width; pinch and double tap zoom, dragging pans, a tap hides or shows the controls.
        pageBox = PageView(this).apply { onTap = { setChrome(!chromeShown) } }
        body = TextView(this).apply { textSize = 15f; setLineSpacing(0f, 1.1f); setTextIsSelectable(true); setPadding(px(16), px(64), px(16), px(80)) }
        textScroll = ScrollView(this).apply { addView(body); visibility = View.GONE }

        prev = MaterialButton(this).apply { visibility = View.GONE }   // kept for the state below; the pill has its own arrows
        next = MaterialButton(this).apply { visibility = View.GONE }
        val back = flat("←") { finish() }
        val searchButton = flat("🔍") { toggleSearch() }
        val more = flat("⋮") { }
        more.setOnClickListener { v ->
            val menu = android.widget.PopupMenu(this, v)
            if (pdf != null) menu.menu.add(0, 1, 0, tr("Go to page", "Ir a la página"))
            menu.menu.add(0, 2, 1, tr("Show the quote", "Ver la cita"))
            if (pdf != null) menu.menu.add(0, 3, 2, tr("Open in another app", "Abrir en otra app"))
            menu.setOnMenuItemClickListener { when (it.itemId) { 1 -> askPage(); 2 -> showQuote(); 3 -> openExternal() }; true }
            menu.show()
        }
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(chrome(235)); setPadding(px(4), 0, px(4), 0)
            addView(back); addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = px(4) })
            addView(searchButton); addView(more)
        }

        query = EditText(this).apply {
            hint = tr("Search words", "Buscar palabras"); inputType = InputType.TYPE_CLASS_TEXT; maxLines = 1; imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true); textSize = 15f
            setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEARCH) { runSearch(); true } else false }
        }
        count = TextView(this).apply { textSize = 13f; setTextColor(onSurface); setPadding(px(4), 0, px(4), 0); minWidth = px(48); gravity = Gravity.CENTER }
        searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(chrome(235)); setPadding(px(12), 0, px(4), px(4)); visibility = View.GONE
            addView(query, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)); addView(count)
            addView(flat("▲") { step(-1) }); addView(flat("▼") { step(1) })
        }

        // A small bar floating at the bottom: previous page, "p. 3 / 120" (tap to go to a page), next page.
        go = MaterialButton(this)  // not shown: the label lives in [pageLabel]
        pageLabel = TextView(this).apply { textSize = 14f; setTextColor(onSurface); gravity = Gravity.CENTER; minWidth = px(96); setPadding(px(8), 0, px(8), 0); setOnClickListener { askPage() } }
        pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = px(24).toFloat(); setColor(chrome(240)); setStroke(px(1), Color.argb(60, 128, 128, 128)) }
            elevation = px(6).toFloat()
            addView(flat("◀") { show(current - 1) }.also { pillPrev = it }); addView(pageLabel); addView(flat("▶") { show(current + 1) }.also { pillNext = it })
        }
        external = MaterialButton(this).apply { visibility = View.GONE }

        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(topBar); addView(searchRow) }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#FF8A8A8A"))   // the page is white: grey around it in both themes
            addView(pageBox, FrameLayout.LayoutParams(-1, -1)); addView(textScroll, FrameLayout.LayoutParams(-1, -1))
            addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = px(16) })
        }
        chromeViews = listOf(top, pill)
        setContentView(root)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val b = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.ime())
            top.setPadding(b.left, b.top, b.right, 0)
            top.post { pageBox.setPadsPx(top.height, px(72) + b.bottom) }
            (pill.layoutParams as FrameLayout.LayoutParams).bottomMargin = b.bottom + px(16)
            pill.requestLayout(); insets
        }

        val chunkId = intent.getLongExtra(EXTRA_CHUNK, -1)
        val remote = intent.getBooleanExtra(EXTRA_REMOTE, false)
        lifecycleScope.launch {
            // The passage, its page and the original file: from this phone's documents, or (Remote client mode) from the host phone.
            val src: Source? = if (remote) loadRemote(chunkId) else {
                val store = KnowledgeStore(this@KnowledgeViewerActivity, AppDatabase.getDatabase(this@KnowledgeViewerActivity))
                store.chunk(chunkId)?.let { (chunk, doc) -> Source(doc.name, chunk.page, chunk.text, store.fileOf(doc.id)) }
            }
            if (src == null) { finish(); return@launch }
            docName = src.name
            quoteText = src.text
            // The context marker "[chapter › section] " is not on the page.
            quote = PageText.foldAll(src.text.replace(Regex("^\\[[^\\]]{1,200}\\] "), ""))
            quotePage = src.page
            val file = src.file
            when {
                file == null -> {
                    // No original stored (added before they were kept): only the quoted passage.
                    title.text = "${src.name} · ${tr("p.", "pág.")}${src.page}"; pageBox.visibility = View.GONE; textScroll.visibility = View.VISIBLE
                    pill.visibility = View.GONE; searchButton.visibility = View.GONE
                    body.text = "“" + src.text + "”"
                }
                file.extension == "pdf" -> {
                    pdf = file
                    pages = withContext(Dispatchers.IO) { PageRenderer.pageCount(file) }
                    show(src.page)
                }
                else -> showText(file, src.text, src.name)
            }
        }
    }

    private class Source(val name: String, val page: Int, val text: String, val file: File?)

    /** Remote client mode: asks the host phone for the document behind the source and keeps a copy of its file in the cache. Null (with a message) if it fails. */
    private suspend fun loadRemote(chunkId: Long): Source? = withContext(Dispatchers.IO) {
        fun say(en: String, es: String) = runOnUiThread { Toast.makeText(this@KnowledgeViewerActivity, tr(en, es), Toast.LENGTH_LONG).show() }
        val rh = com.localai.latas.net.NetStore(getSharedPreferences("latas_prefs", Context.MODE_PRIVATE)).remoteHost
        if (rh == null) { say("This phone is not paired with a host.", "Este teléfono no está emparejado con un anfitrión."); return@withContext null }
        try {
            val client = com.localai.latas.net.AppClient(rh.host, rh.port, com.localai.latas.net.NetIdentity.clientContext(com.localai.latas.net.NetIdentity.certificate(emptyList(), 3650), rh.fingerprint))
            val info = client.source(chunkId)
            if (info == null) { say("That source no longer exists on the host phone (the document was removed or added again).", "Esa fuente ya no existe en el teléfono anfitrión (se quitó el documento o se añadió de nuevo)."); return@withContext null }
            val name = info["name"] as? String ?: "document"
            val page = ((info["page"] as? Long) ?: 1L).toInt()
            val text = info["text"] as? String ?: ""
            var file: File? = null
            val fid = info["file"] as? String
            if (fid != null) {
                // A copy per document (name and size), so the next source of the same document does not download it again.
                val dir = File(cacheDir, "remote_sources").also { it.mkdirs() }
                dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 7 * 86_400_000L }?.forEach { it.delete() }
                val ext = if (info["pdf"] == true) "pdf" else "txt"
                val key = java.security.MessageDigest.getInstance("SHA-256").digest("$name|${info["size"]}|${info["mtime"]}".toByteArray()).take(8).joinToString("") { "%02x".format(it) }
                val dest = File(dir, "$key.$ext")
                if (!dest.exists() || dest.length() != (info["size"] as? Long ?: -1L)) {
                    val part = File(dir, "$key.${System.nanoTime()}.part")
                    // The copy is kept only if it arrived complete (the size the host announced).
                    if (client.download(fid, part) && part.length() == (info["size"] as? Long ?: -1L) && part.renameTo(dest)) Unit else { part.delete(); say("The document could not be downloaded from the host phone.", "No se pudo descargar el documento del teléfono anfitrión."); return@withContext null }
                }
                file = dest
            }
            Source(name, page, text, file)
        } catch (e: Exception) {
            say("The host phone could not be reached (${e.message ?: e.javaClass.simpleName}).", "No se pudo conectar con el teléfono anfitrión (${e.message ?: e.javaClass.simpleName}).")
            null
        }
    }

    private lateinit var topBar: View
    private lateinit var pill: View
    private lateinit var pageLabel: TextView
    private lateinit var pillPrev: TextView
    private lateinit var pillNext: TextView
    private var chromeViews: List<View> = emptyList()
    private var chromeShown = true
    private var quoteText = ""

    private fun setChrome(show: Boolean) {
        chromeShown = show
        for (v in chromeViews) v.animate().alpha(if (show) 1f else 0f).withEndAction { v.visibility = if (show) View.VISIBLE else View.GONE }.also { if (show) v.visibility = View.VISIBLE }.start()
        if (!show) (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(query.windowToken, 0)
    }

    private fun showQuote() {
        AlertDialog.Builder(this).setTitle(tr("Quote", "Cita")).setMessage("“$quoteText”").setPositiveButton(tr("Close", "Cerrar"), null).show()
    }

    private fun show(n: Int, scrollTo: PageText.Words? = null) {
        val f = pdf ?: return
        current = n.coerceIn(1, maxOf(pages, 1))
        title.text = docName
        pageLabel.text = "${tr("p.", "pág.")} $current" + if (pages > 0) " / $pages" else ""
        pillPrev.alpha = if (current > 1) 1f else 0.3f
        pillNext.alpha = if (current < pages) 1f else 0.3f
        pageBox.setMarks(emptyList())
        // Drawn at up to 3 screen widths so zooming in stays sharp.
        val width = (resources.displayMetrics.widthPixels * 3).coerceAtMost(3000)
        val shown = current
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) { PageRenderer.render(f, shown, width) }
            if (shown != current) return@launch
            if (bmp != null) pageBox.setPage(bmp)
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
        val list = ArrayList<PageView.Mark>()
        fun add(from: Int, to: Int, color: Int) {
            for (i in from..minOf(to, w.norm.size - 1)) list.add(PageView.Mark(w.box[4 * i], w.box[4 * i + 1], w.box[4 * i + 2], w.box[4 * i + 3], color))
        }
        var focus = -1
        if (current == quotePage) PageText.locate(w.norm, quote)?.let { add(it.first, it.last, Color.parseColor("#66FFD54F")); focus = it.first }
        for ((idx, m) in matches.withIndex()) if (m.first == current) {
            val cur = idx == at
            add(m.second, m.second + queryWords.size - 1, if (cur) Color.parseColor("#B3FF6D00") else Color.parseColor("#66FF9800"))
            if (cur) focus = m.second
        }
        pageBox.setMarks(list)
        if (focus >= 0 && focus < w.norm.size) {
            val top = w.box[4 * focus + 1]
            pageBox.post { pageBox.focus(top) }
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
        pill.visibility = View.GONE; chromeViews = listOf(topBar)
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
        private const val EXTRA_REMOTE = "remote"
        fun open(context: Context, chunkId: Long) =
            context.startActivity(Intent(context, KnowledgeViewerActivity::class.java).putExtra(EXTRA_CHUNK, chunkId))
        /** The source of an answer that came from the host phone (Remote client mode): the document is fetched from the host. */
        fun openRemote(context: Context, chunkId: Long) =
            context.startActivity(Intent(context, KnowledgeViewerActivity::class.java).putExtra(EXTRA_CHUNK, chunkId).putExtra(EXTRA_REMOTE, true))
    }
}
