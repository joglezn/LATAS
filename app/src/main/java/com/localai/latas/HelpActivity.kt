// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.Html
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

/**
 * The help as a page of its own: a list of folded sections (tap a title to read it, the others close), so it is not one endless scroll.
 * Text is selectable; the system's back button closes it.
 */
class HelpActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = tr("Help", "Ayuda")
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val titles = intent.getStringArrayExtra(EXTRA_TITLES) ?: emptyArray()
        val bodies = intent.getStringArrayExtra(EXTRA_BODIES) ?: emptyArray()
        val onSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, Color.BLACK)
        val variant = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.GRAY)

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(12), px(12), px(12), px(24)) }
        val openers = mutableListOf<(Boolean) -> Unit>()
        titles.forEachIndexed { i, t ->
            val head = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); setTextColor(onSurface)
                setPadding(px(16), px(16), px(16), px(16))
                val tv = TypedValue(); theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true); setBackgroundResource(tv.resourceId)
            }
            val body = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); setLineSpacing(0f, 1.15f); setTextIsSelectable(true); setTextColor(variant)
                setPadding(px(16), 0, px(16), px(16))
                text = Html.fromHtml(bodies.getOrElse(i) { "" }, Html.FROM_HTML_MODE_COMPACT)
                movementMethod = android.text.method.LinkMovementMethod.getInstance()
                visibility = View.GONE
            }
            fun set(open: Boolean) {
                body.visibility = if (open) View.VISIBLE else View.GONE
                head.text = (if (open) "▾  " else "▸  ") + t
            }
            set(i == 0)
            openers += ::set
            head.setOnClickListener {
                val willOpen = body.visibility != View.VISIBLE
                openers.forEach { it(false) }
                if (willOpen) set(true)
            }
            val card = MaterialCardView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(8) }
                radius = 16 * dp
                addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(head); addView(body) })
            }
            list.addView(card)
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface, Color.WHITE))
            addView(list)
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
        private const val EXTRA_TITLES = "titles"
        private const val EXTRA_BODIES = "bodies"
        /** [sections]: title and HTML body of each folded section. */
        fun open(context: Context, sections: List<Pair<String, String>>) = context.startActivity(
            Intent(context, HelpActivity::class.java)
                .putExtra(EXTRA_TITLES, sections.map { it.first }.toTypedArray())
                .putExtra(EXTRA_BODIES, sections.map { it.second }.toTypedArray())
        )
    }
}
