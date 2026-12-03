// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint

/** Draws one slide as a 16:9 frame: the picture the image model made, the title and the text the text model wrote. */
object SlideRenderer {
    const val WIDTH = 1280
    const val HEIGHT = 720

    private const val MARGIN = 56f

    /** One accent colour per slide, so the deck has rhythm without the text model choosing colours. */
    private val ACCENTS = intArrayOf(
        0xFF4FC3F7.toInt(), 0xFFFFB74D.toInt(), 0xFF81C784.toInt(), 0xFFBA68C8.toInt(), 0xFFF06292.toInt(), 0xFFFFD54F.toInt()
    )

    /**
     * Frame for slide [index] of [total]. [image] may be null (the picture failed): the text then uses the
     * whole frame. The first slide is a cover: the picture fills the frame under a dark veil.
     */
    fun render(slide: Slide, index: Int, total: Int, image: Bitmap?, deckTitle: String): Bitmap {
        val bmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val accent = ACCENTS[index % ACCENTS.size]
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        // Background: a dark vertical gradient.
        paint.shader = LinearGradient(0f, 0f, 0f, HEIGHT.toFloat(), 0xFF101826.toInt(), 0xFF1B2538.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), paint)
        paint.shader = null

        val cover = index == 0 && image != null
        if (cover) {
            drawCover(c, paint, image!!, slide, deckTitle, accent)
        } else {
            val textLeft: Float
            if (image != null) {
                // Square picture on the left with rounded corners.
                val side = HEIGHT - 2 * MARGIN
                val dst = RectF(MARGIN, MARGIN, MARGIN + side, MARGIN + side)
                val clip = Path().apply { addRoundRect(dst, 28f, 28f, Path.Direction.CW) }
                c.save()
                c.clipPath(clip)
                drawCrop(c, paint, image, dst)
                c.restore()
                textLeft = dst.right + MARGIN
            } else {
                textLeft = MARGIN + 40f
            }
            val textWidth = (WIDTH - MARGIN - textLeft).toInt()
            drawText(c, slide, textLeft, MARGIN + 10f, textWidth, HEIGHT - 2 * MARGIN - 40f, accent, titleSize = 56f, bodySize = 38f)
        }

        // Progress dots and page number.
        val dotY = HEIGHT - 28f
        val gap = 22f
        val startX = WIDTH - MARGIN - (total - 1) * gap
        for (i in 0 until total) {
            paint.color = if (i == index) accent else 0x66FFFFFF
            c.drawCircle(startX + i * gap, dotY, if (i == index) 7f else 5f, paint)
        }
        return bmp
    }

    /** Fills [dst] with [src] scaled to cover it, centred (the extra is cut off). */
    private fun drawCrop(c: Canvas, paint: Paint, src: Bitmap, dst: RectF) {
        val scale = maxOf(dst.width() / src.width, dst.height() / src.height)
        val w = src.width * scale
        val h = src.height * scale
        val l = dst.left + (dst.width() - w) / 2
        val t = dst.top + (dst.height() - h) / 2
        c.drawBitmap(src, null, RectF(l, t, l + w, t + h), paint)
    }

    private fun drawCover(c: Canvas, paint: Paint, image: Bitmap, slide: Slide, deckTitle: String, accent: Int) {
        drawCrop(c, paint, image, RectF(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat()))
        // A veil that is darker towards the bottom, where the text is.
        paint.shader = LinearGradient(0f, HEIGHT * 0.25f, 0f, HEIGHT.toFloat(), 0x00000000, 0xEE05080F.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), paint)
        paint.shader = null
        val title = deckTitle.ifBlank { slide.title }
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); textSize = 78f
            setShadowLayer(8f, 0f, 3f, 0xAA000000.toInt())
        }
        val width = (WIDTH - 2 * MARGIN).toInt()
        val titleLayout = fit(title, tp, width, 3 * 90f, 78f, 40f)
        val subtitle = slide.text
        val sp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE3E8F0.toInt(); textSize = 34f; setShadowLayer(6f, 0f, 2f, 0xAA000000.toInt()) }
        val subLayout = if (subtitle.isNotBlank()) fit(subtitle, sp, width, 120f, 34f, 22f) else null
        val total = titleLayout.height + (subLayout?.let { it.height + 18f } ?: 0f) + 22f
        var y = HEIGHT - MARGIN - total
        paint.color = accent
        c.drawRoundRect(RectF(MARGIN, y, MARGIN + 120f, y + 8f), 4f, 4f, paint)
        y += 22f
        c.save(); c.translate(MARGIN, y); titleLayout.draw(c); c.restore()
        y += titleLayout.height + 18f
        if (subLayout != null) { c.save(); c.translate(MARGIN, y); subLayout.draw(c); c.restore() }
    }

    /** Title (bold, accent bar above) and body text in a column; both shrink until they fit [maxHeight]. */
    private fun drawText(c: Canvas, slide: Slide, left: Float, top: Float, width: Int, maxHeight: Float, accent: Int, titleSize: Float, bodySize: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD) }
        val bp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD5DCE8.toInt(); typeface = Typeface.SANS_SERIF }
        val titleLayout = fit(slide.title, tp, width, maxHeight * 0.38f, titleSize, 30f)
        val bodyLayout = fit(slide.text, bp, width, maxHeight - titleLayout.height - 60f, bodySize, 22f, spacing = 1.15f)
        val blockHeight = titleLayout.height + 40f + bodyLayout.height
        // Vertically centred in the column.
        var y = top + (maxHeight - blockHeight) / 2
        paint.color = accent
        c.drawRoundRect(RectF(left, y - 22f, left + 110f, y - 14f), 4f, 4f, paint)
        c.save(); c.translate(left, y); titleLayout.draw(c); c.restore()
        y += titleLayout.height + 40f
        c.save(); c.translate(left, y); bodyLayout.draw(c); c.restore()
    }

    /** A layout of [text] whose size starts at [start] and shrinks (to [min]) until it is at most [maxHeight] tall. */
    private fun fit(text: String, paint: TextPaint, width: Int, maxHeight: Float, start: Float, min: Float, spacing: Float = 1.0f): StaticLayout {
        var size = start
        while (true) {
            paint.textSize = size
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(0f, spacing).build()
            if (layout.height <= maxHeight || size <= min) return layout
            size -= 2f
        }
    }
}
