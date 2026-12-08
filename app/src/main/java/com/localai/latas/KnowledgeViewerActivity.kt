// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.localai.latas.db.AppDatabase
import com.localai.latas.knowledge.KnowledgeStore
import com.localai.latas.knowledge.PageRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Opens a source of an answer: the document at the page where the piece was found, with the piece quoted above it.
 * A PDF is drawn page by page (previous / next); a text file is shown whole with the piece highlighted. Without the stored original
 * (a document added before this was kept) it still shows the quoted passage.
 */
class KnowledgeViewerActivity : AppCompatActivity() {
    private lateinit var title: TextView
    private lateinit var passage: TextView
    private lateinit var page: ImageView
    private lateinit var pageBox: View
    private lateinit var textScroll: ScrollView
    private lateinit var body: TextView
    private lateinit var prev: MaterialButton
    private lateinit var next: MaterialButton
    private lateinit var external: MaterialButton

    private var pdf: File? = null
    private var pages = 0
    private var current = 1
    private var docName = ""
    private var zoom = 1f

    /** Page width = screen width x [z] (1 to 5). */
    private fun setZoom(z: Float) {
        zoom = z.coerceIn(1f, 5f)
        val w = (resources.displayMetrics.widthPixels * zoom).toInt()
        page.layoutParams = android.widget.FrameLayout.LayoutParams(w, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT)
        page.requestLayout()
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

        title = TextView(this).apply { setTypeface(typeface, Typeface.BOLD); textSize = 16f; setPadding(px(16), px(12), px(16), px(4)) }
        passage = TextView(this).apply {
            textSize = 13f; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            setBackgroundColor(Color.parseColor("#33FFD54F")); setPadding(px(16), px(6), px(16), px(6))
            // Folded to two lines so the page gets the room; a tap shows it whole and another folds it again.
            setOnClickListener { val open = maxLines == 2; maxLines = if (open) Int.MAX_VALUE else 2; ellipsize = if (open) null else android.text.TextUtils.TruncateAt.END }
        }
        page = ImageView(this).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_XY }
        // The page fits the screen's width; pinching (or double-tapping) zooms and both directions scroll.
        val zoomable = ZoomScroll(this) { f -> setZoom(zoom * f) }
        zoomable.addView(HorizontalScrollView(this).apply { addView(page) })
        pageBox = zoomable
        zoomable.onDoubleTap = { setZoom(if (zoom > 1.2f) 1f else 2.5f) }
        body = TextView(this).apply { textSize = 14f; setTextIsSelectable(true); setPadding(px(16), px(8), px(16), px(16)) }
        textScroll = ScrollView(this).apply { addView(body); visibility = View.GONE }
        prev = MaterialButton(this).apply { text = "◀"; setOnClickListener { show(current - 1) } }
        next = MaterialButton(this).apply { text = "▶"; setOnClickListener { show(current + 1) } }
        external = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = tr("Open in another app", "Abrir en otra app"); setOnClickListener { openExternal() }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(px(8), px(4), px(8), px(4))
            addView(prev); addView(external, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)); addView(next)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(com.google.android.material.color.MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface, Color.WHITE))
            addView(title); addView(passage); addView(bar)
            addView(pageBox, LinearLayout.LayoutParams(-1, 0, 1f)); addView(textScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(root)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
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
            val file = store.fileOf(doc.id)
            when {
                file == null -> { title.text = "${doc.name} · ${tr("p.", "pág.")}${chunk.page}"; pageBox.visibility = View.GONE; prev.isEnabled = false; next.isEnabled = false; external.isEnabled = false
                    passage.maxLines = Int.MAX_VALUE }
                file.extension == "pdf" -> {
                    pdf = file
                    pages = withContext(Dispatchers.IO) { PageRenderer.pageCount(file) }
                    show(chunk.page)
                }
                else -> showText(file, chunk.text, doc.name)
            }
        }
    }

    private fun show(n: Int) {
        val f = pdf ?: return
        current = n.coerceIn(1, maxOf(pages, 1))
        title.text = "$docName · ${tr("p.", "pág.")}$current" + if (pages > 0) " / $pages" else ""
        prev.isEnabled = current > 1
        next.isEnabled = current < pages
        // Drawn at up to 3 screen widths so zooming in stays sharp.
        val width = (resources.displayMetrics.widthPixels * 3).coerceAtMost(3000)
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) { PageRenderer.render(f, current, width) }
            if (bmp != null) { page.setImageBitmap(bmp); setZoom(zoom) }
            else Toast.makeText(this@KnowledgeViewerActivity, tr("The page could not be drawn.", "No se pudo dibujar la página."), Toast.LENGTH_SHORT).show()
        }
    }

    /** A text file: all of it, scrolled to the piece, which is highlighted. */
    private fun showText(file: File, piece: String, name: String) {
        title.text = name
        pageBox.visibility = View.GONE; textScroll.visibility = View.VISIBLE
        prev.visibility = View.GONE; next.visibility = View.GONE; external.visibility = View.GONE
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) { file.readText() }
            val sp = SpannableString(text)
            // The piece has its line breaks joined: look for its first words with any whitespace between them.
            val words = piece.split(' ').filter { it.isNotBlank() }.take(8)
            val m = if (words.isEmpty()) null else Regex(words.joinToString("\\s+") { Regex.escape(it) }).find(text)
            if (m != null) sp.setSpan(BackgroundColorSpan(Color.parseColor("#66FFD54F")), m.range.first, minOf(text.length, m.range.first + piece.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            body.text = sp
            if (m != null) body.post { textScroll.scrollTo(0, (body.layout?.getLineTop(body.layout.getLineForOffset(m.range.first)) ?: 0).coerceAtLeast(0)) }
        }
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
