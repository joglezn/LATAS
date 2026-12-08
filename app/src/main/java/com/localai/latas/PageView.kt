// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller

/**
 * One page of a document: fitted to the width of the view, with pinch zoom (around the fingers), double tap, drag and fling, and
 * highlights drawn over it. One view does it all (no nested scroll views), so every gesture reaches it.
 */
class PageView(context: Context) : View(context) {
    class Mark(val l: Float, val t: Float, val r: Float, val b: Float, val color: Int)

    var onTap: () -> Unit = {}
    private var bitmap: Bitmap? = null
    private var marks: List<Mark> = emptyList()
    private var scale = 1f            // 1 = the page as wide as the view
    private var tx = 0f
    private var ty = 0f
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint()
    private val dst = RectF()
    private val scroller = OverScroller(context)

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoomTo(scale * d.scaleFactor, d.focusX, d.focusY); return true }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); return true }
        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean { tx -= dx; ty -= dy; clamp(); invalidate(); return true }
        override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
            val w = pageWidth(); val h = pageHeight()
            scroller.fling(tx.toInt(), ty.toInt(), vx.toInt(), vy.toInt(), minX(w), maxX(w), minY(h), maxY(h))
            postOnAnimation(flingStep); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { zoomTo(if (scale > 1.2f) 1f else 2.5f, e.x, e.y); return true }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap(); return true }
    })
    private val flingStep = object : Runnable {
        override fun run() {
            if (scroller.computeScrollOffset()) { tx = scroller.currX.toFloat(); ty = scroller.currY.toFloat(); invalidate(); postOnAnimation(this) }
        }
    }

    private fun pageWidth() = width * scale
    private fun pageHeight(): Float { val b = bitmap ?: return 0f; return width.toFloat() * b.height / b.width * scale }
    private fun minX(w: Float) = if (w <= width) ((width - w) / 2).toInt() else (width - w).toInt()
    private fun maxX(w: Float) = if (w <= width) ((width - w) / 2).toInt() else 0
    // The page starts below the top controls and may be scrolled up past the floating ones at the bottom.
    private var topPad = 0
    private var bottomPad = 0
    fun setPadsPx(top: Int, bottom: Int) { topPad = top; bottomPad = bottom; clamp(); invalidate() }
    private fun minY(h: Float) = if (h + topPad + bottomPad <= height) topPad else (height - h - bottomPad).toInt()
    private fun maxY(h: Float) = topPad

    private fun clamp() {
        val w = pageWidth(); val h = pageHeight()
        tx = tx.coerceIn(minX(w).toFloat(), maxX(w).toFloat())
        ty = ty.coerceIn(minY(h).toFloat(), maxY(h).toFloat())
    }

    /** The point of the page under ([fx], [fy]) stays there while the zoom changes (1 to 5). */
    private fun zoomTo(target: Float, fx: Float, fy: Float) {
        val s = target.coerceIn(1f, 5f)
        if (s == scale) return
        val k = s / scale
        tx = fx - (fx - tx) * k
        ty = fy - (fy - ty) * k
        scale = s
        clamp(); invalidate()
    }

    fun setPage(b: Bitmap?) { bitmap = b; marks = emptyList(); scroller.forceFinished(true); tx = 0f; ty = topPad.toFloat(); clamp(); invalidate() }

    fun setMarks(list: List<Mark>) { marks = list; invalidate() }

    /** Scrolls so the point at [fy] (0..1 of the page's height) is a quarter of the way down the view. */
    fun focus(fy: Float) {
        ty = topPad - (fy * pageHeight() - (height - topPad) / 4f); clamp(); invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { clamp() }

    override fun onDraw(c: Canvas) {
        val b = bitmap ?: return
        val w = pageWidth(); val h = pageHeight()
        dst.set(tx, ty, tx + w, ty + h)
        c.drawBitmap(b, null, dst, paint)
        for (m in marks) { fill.color = m.color; c.drawRect(tx + m.l * w, ty + m.t * h, tx + m.r * w, ty + m.b * h, fill) }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        scaler.onTouchEvent(ev)
        // A finger still down after a pinch must not drag the page.
        if (!scaler.isInProgress) gestures.onTouchEvent(ev)
        return true
    }
}
