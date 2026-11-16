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
                writer.write(previousExitReasons(context))
                val reader = proc.inputStream.bufferedReader()
                var count = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (NOISE.containsMatchIn(line) || line.contains(" D LATAS_LLAMA: ")) continue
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

    /** Window/input/render chatter from the system UI stack that buries the useful lines. */
    private val NOISE = Regex(
        " [VDI] (VRI\\[|InsetsController|InsetsSourceConsumer|ImeFocusController|InputMethodManager|" +
            "InputTransport|BLASTBufferQueue|BufferQueueProducer|SurfaceComposerClient|HWUI|ViewRootImpl|" +
            "WindowManager|WindowOnBackDispatcher|DecorView|AutofillManager|ScrollView|Dialog |BBA2|" +
            "InputMethodManagerUtils|NativeCustomFrequencyManager|AssistStructure)"
    )

    /**
     * Why did the previous process die? (API 30+). A native abort shows as a signal
     * (e.g. SIGABRT from a GGML_ASSERT), an out-of-memory kill as "low memory".
     */
    private fun previousExitReasons(context: Context): String {
        if (android.os.Build.VERSION.SDK_INT < 30) return ""
        return try {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            val sb = StringBuilder("--- Salidas anteriores del proceso (más reciente primero) ---\n")
            am.getHistoricalProcessExitReasons(context.packageName, 0, 4).forEach { e ->
                sb.append(Date(e.timestamp)).append(" · motivo=").append(reasonName(e.reason))
                    .append(" · estado=").append(e.status)
                    .append(" · ").append(e.description ?: "").append('\n')
            }
            sb.toString()
        } catch (t: Throwable) {
            ""
        }
    }

    private fun reasonName(r: Int) = when (r) {
        android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH (excepción Java)"
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE (fallo en código C++)"
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY (sin RAM)"
        android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        else -> "código $r"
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
