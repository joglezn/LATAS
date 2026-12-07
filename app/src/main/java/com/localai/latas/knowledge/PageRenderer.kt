// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File

/** Draws a page of a stored PDF as a picture (Android's own PdfRenderer: no extra library). */
object PageRenderer {
    /** Number of pages of [pdf], or 0 if it cannot be opened. */
    fun pageCount(pdf: File): Int = try {
        ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY).use { fd -> PdfRenderer(fd).use { it.pageCount } }
    } catch (_: Exception) { 0 }

    /** Page [page] (1 = first) of [pdf] at [widthPx] pixels wide on a white background, or null if it cannot be drawn. */
    fun render(pdf: File, page: Int, widthPx: Int): Bitmap? = try {
        ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { r ->
                val index = (page - 1).coerceIn(0, r.pageCount - 1)
                r.openPage(index).use { p ->
                    val w = widthPx.coerceIn(200, 3000)
                    val h = (w.toLong() * p.height / p.width).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    Canvas(bmp).drawColor(android.graphics.Color.WHITE) // PDF pages are transparent
                    p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                }
            }
        }
    } catch (_: Throwable) { null }

    /** Like [render] but saved as a JPEG at [out]; returns [out] or null. */
    fun renderToFile(pdf: File, page: Int, out: File, widthPx: Int): File? {
        val bmp = render(pdf, page, widthPx) ?: return null
        return try {
            out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            out
        } catch (_: Exception) { null } finally { bmp.recycle() }
    }
}
