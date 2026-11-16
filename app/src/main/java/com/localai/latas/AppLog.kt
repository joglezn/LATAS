package com.localai.latas

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.util.Date
import kotlin.concurrent.thread

/**
 * Persists this app's own logcat output (Kotlin and native llama.cpp/mtmd logs)
 * to a file, so it survives restarts and can be viewed or shared from the UI.
 * An app may read its own process' logcat without any permission.
 */
object AppLog {

    private const val MAX_BYTES = 2_000_000L
    private const val KEEP_BYTES = 1_000_000L

    private var started = false

    fun file(context: Context) = File(context.applicationContext.filesDir, "latas.log")

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        val f = file(context)
        val pid = android.os.Process.myPid()
        thread(isDaemon = true, name = "latas-applog") {
            try {
                var writer = BufferedWriter(FileWriter(f, true))
                writer.write("\n===== Sesión ${Date()} (pid $pid) =====\n")
                val proc = ProcessBuilder("logcat", "-v", "threadtime", "--pid=$pid")
                    .redirectErrorStream(true)
                    .start()
                val reader = proc.inputStream.bufferedReader()
                var count = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    writer.write(line)
                    writer.newLine()
                    if (!reader.ready()) writer.flush()
                    if (++count % 300 == 0 && f.length() > MAX_BYTES) {
                        writer.flush()
                        writer.close()
                        trim(f)
                        writer = BufferedWriter(FileWriter(f, true))
                    }
                }
                writer.flush()
            } catch (_: Throwable) {
                // Logging must never crash the app.
            }
        }
    }

    private fun trim(f: File) {
        try {
            val bytes = f.readBytes()
            val start = (bytes.size - KEEP_BYTES).toInt().coerceAtLeast(0)
            f.writeBytes(bytes.copyOfRange(start, bytes.size))
        } catch (_: Throwable) {
        }
    }

    /** Last [maxChars] characters of the saved log. */
    fun readTail(context: Context, maxChars: Int): String {
        val f = file(context)
        if (!f.exists()) return "(El log está vacío todavía.)"
        val text = f.readText()
        return if (text.length > maxChars) "…\n" + text.takeLast(maxChars) else text
    }

    /** A copy of the log in the cache dir that FileProvider can share. */
    fun exportForShare(context: Context): File {
        val out = File(context.cacheDir, "latas-log.txt")
        val f = file(context)
        if (f.exists()) f.copyTo(out, overwrite = true) else out.writeText("")
        return out
    }
}
