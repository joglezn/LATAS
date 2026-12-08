// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.Html
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.color.MaterialColors

/** The help as a full page of its own (a dialog was too small for it): selectable text, the system's back button closes it. */
class HelpActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = tr("Help", "Ayuda")
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val body = TextView(this).apply {
            textSize = 16f; setLineSpacing(0f, 1.15f); setTextIsSelectable(true)
            setPadding(px(16), px(12), px(16), px(24))
            text = Html.fromHtml(intent.getStringExtra(EXTRA_HTML).orEmpty(), Html.FROM_HTML_MODE_COMPACT)
            movementMethod = android.text.method.LinkMovementMethod.getInstance()
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface, Color.WHITE))
            addView(body)
        }
        setContentView(scroll)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val b = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom); insets
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    companion object {
        private const val EXTRA_HTML = "html"
        fun open(context: Context, html: String) = context.startActivity(Intent(context, HelpActivity::class.java).putExtra(EXTRA_HTML, html))
    }
}
