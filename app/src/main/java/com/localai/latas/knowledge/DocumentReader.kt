// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.localai.latas.tr
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File

/** What was read from a file: the text of each page (a text file counts as one page) and its name. */
class ReadDocument(val name: String, val pages: List<String>, /** A copy of the original in the cache folder: the caller keeps it (moves it) or deletes it. */ val copy: File, val isPdf: Boolean)

/** Reads the text out of a PDF (PDFBox for Android) or of a plain text / Markdown file. Nothing leaves the phone. */
object DocumentReader {
    /** Larger files are refused. The file is copied to disk and read page by page, so its size matters little for RAM; the extracted text does. */
    const val MAX_BYTES = 500L * 1024 * 1024

    class ReadError(message: String) : Exception(message)

    /** [onPage] is called after each page with (done, total); runs on the caller's thread, so call it off the main one. */
    fun read(context: Context, uri: Uri, onPage: (Int, Int) -> Unit = { _, _ -> }): ReadDocument {
        val name = displayName(context, uri)
        val isPdf = name.endsWith(".pdf", true) || context.contentResolver.getType(uri) == "application/pdf"

        // A copy in the cache: PDFBox reads a file with little RAM, an InputStream it would load whole.
        val copy = File(context.cacheDir, "knowledge_import_${System.nanoTime()}.tmp")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw ReadError(tr("The file could not be opened.", "No se pudo abrir el archivo."))
            input.use { src ->
                copy.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_BYTES) throw ReadError(tr("The file is larger than ${MAX_BYTES shr 20} MB.", "El archivo pesa más de ${MAX_BYTES shr 20} MB."))
                        out.write(buf, 0, n)
                    }
                }
            }
            if (!isPdf) {
                onPage(1, 1)
                return ReadDocument(name, listOf(copy.readText()), copy, false)
            }
            return ReadDocument(name, readPdf(context, copy, onPage), copy, true)
        } catch (e: Throwable) {
            copy.delete()
            throw e
        }
    }

    private fun readPdf(context: Context, file: File, onPage: (Int, Int) -> Unit): List<String> {
        PDFBoxResourceLoader.init(context.applicationContext)
        val doc = try {
            PDDocument.load(file)
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (msg.contains("password", true))
                throw ReadError(tr("The PDF is protected with a password.", "El PDF está protegido con contraseña."))
            throw ReadError(tr("The PDF could not be read: $msg", "No se pudo leer el PDF: $msg"))
        }
        doc.use {
            val total = it.numberOfPages
            val stripper = PDFTextStripper()
            val pages = ArrayList<String>(total)
            for (p in 1..total) {
                stripper.startPage = p
                stripper.endPage = p
                pages.add(stripper.getText(it))
                onPage(p, total)
            }
            return pages
        }
    }

    private fun displayName(context: Context, uri: Uri): String {
        val fromProvider = try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
        return (fromProvider ?: uri.lastPathSegment ?: "document").substringAfterLast('/')
    }
}
