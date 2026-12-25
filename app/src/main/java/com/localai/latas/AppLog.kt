// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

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

    private val TELEGRAM_TOKEN = Regex("(?:bot)?\\d{6,12}:[A-Za-z0-9_-]{30,}")

    /** The log is shared and pasted around: a Telegram bot token that slipped into a message (a URL in an error) never reaches the file. */
    internal fun redact(line: String): String = TELEGRAM_TOKEN.replace(line, "<token oculto>")

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        val f = file(context)
        val pid = android.os.Process.myPid()
        thread(isDaemon = true, name = "latas-applog") {
            try {
                var writer = BufferedWriter(FileWriter(f, true))
                writer.write("\n===== Session ${Date()} (pid $pid) =====\n")
                writer.write("CPU features: ${com.localai.latas.image.NpuSupport.cpuFeatures()} · SoC: ${com.localai.latas.image.NpuSupport.soc() ?: "?"}\n")
                // Written and flushed before logcat is started: some devices (seen on a Honor tablet) refuse the logcat process, and the exit
                // reasons of the previous run must reach the file anyway.
                writer.write(previousExitReasons(context))
                writer.flush()
                val proc = try {
                    ProcessBuilder("logcat", "-v", "threadtime", "--pid=$pid").redirectErrorStream(true).start()
                } catch (t: Throwable) {
                    writer.write("(logcat could not be started on this device: $t)\n")
                    writer.flush()
                    return@thread
                }
                val reader = proc.inputStream.bufferedReader()
                var count = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!isRelevant(line)) continue
                    val b = body(line)
                    if (b == lastBody) { repeats++; continue }
                    if (repeats > 0) { writer.write("   (… repetida $repeats veces)"); writer.newLine() }
                    lastBody = b
                    repeats = 0
                    writer.write(redact(line))
                    writer.newLine()
                    // Flush every line: a native abort kills the process, and the lines just
                    // before it are the ones that explain it.
                    writer.flush()
                    if (++count % 300 == 0 && f.length() > MAX_BYTES) {
                        writer.flush()
                        writer.close()
                        trim(f)
                        writer = BufferedWriter(FileWriter(f, true))
                    }
                }
                writer.write("(logcat ended after $count lines: no more log lines will be saved in this session)\n")
                writer.flush()
            } catch (_: Throwable) {
                // Logging must never crash the app.
            }
        }
    }

    // logcat -v threadtime: "MM-DD HH:MM:SS.mmm  PID  TID L TAG: message"
    private val LINE = Regex("^\\S+\\s+\\S+\\s+\\d+\\s+\\d+\\s+([VDIWEFA])\\s+(.+?)\\s*: ")

    private val LLAMA_KEEP = Regex(
        "Loading GGUF model|loaded successfully|mmproj|opencl|adreno|gpu|generate_text|Generated \\d+ tokens|" +
            "model params|file size|n_ctx +=|n_batch +=|n_ubatch +=|KV buffer size|compute buffer size|" +
            "model buffer size = +[1-9]\\d*\\.|n_threads|flash_attn +=|" +
            // Device choice and NPU diagnostics: which backend ran the model, and why not.
            "Backend:|ggml device|ggml-hex|\\bHTP\\d*\\b|\\bNPU\\b|Self-test|Quantization:|offloaded|llama_prepare_model_devices|" +
            "Memory (before|after)|memory estimate|CPU state|threads pinned|thread pool|CPU threads|CPU busy|CPU free|llama_kv_cache: size|KV cache failed",
        RegexOption.IGNORE_CASE
    )

    /** Known harmless chatter (graphics stack, a missing optional vendor lib, tokenizer notes). Dropped even if it is a warning or an error. */
    private val NOISE = Regex(
        "libpenguin|BufferQueueProducer|ViewRootImpl|InputDispatcher|OpenGLRenderer|Choreographer|" +
            "control-looking token|avc: +denied|Skipped \\d+ frames|Unable to open lib(?!Qnn|ggml|cdsprpc)|" +
            "hiddenapi|Compat change id|chatty|Davey|nativeloader.*not found",
        RegexOption.IGNORE_CASE
    )

    /** Errors from other tags are kept only for these (the rest of the system's errors say nothing about this app). */
    private val ERROR_TAGS = Regex("^(m\\.localai\\.latas|AndroidRuntime|DEBUG|libc|art|.*adsprpc.*|.*fastrpc.*|.*cdsp.*)$", RegexOption.IGNORE_CASE)

    private val KEEP_TAGS = setOf(
        "TelegramLlamaService", "ImageGenerator", "AndroidRuntime", "DEBUG", "ActivityManager"
    )

    /**
     * Keeps only what helps diagnose the app: our own tags (LATAS_*), errors from any
     * tag, and native crash lines. Window/input/render chatter from the system UI stack
     * would otherwise bury the useful lines.
     */
    private fun isRelevant(line: String): Boolean {
        if (line.startsWith("---")) return false
        if (NOISE.containsMatchIn(line)) return false
        val m = LINE.find(line) ?: return true // continuation lines (stack traces, etc.)
        val level = m.groupValues[1]
        val tag = m.groupValues[2]
        if (tag == "LATAS_LLAMA") {
            // llama.cpp prints hundreds of model-loader lines (kv, tensors, "." progress...):
            // keep warnings/errors and the few lines that explain speed and memory.
            if (level == "W" || level == "E" || level == "F") return true
            return LLAMA_KEEP.containsMatchIn(line.substring(m.range.last + 1))
        }
        if (tag.startsWith("LATAS")) return true
        if (tag in KEEP_TAGS) return true
        if (tag == "libc" && (line.contains("Fatal signal") || line.contains("abort"))) return true
        return (level == "E" || level == "F") && ERROR_TAGS.matches(tag)
    }

    // The same message repeated back to back (a warning every token, say) is written once.
    private var lastBody = ""
    private var repeats = 0

    /** Message without the timestamp/pid prefix, to spot immediate repeats. */
    private fun body(line: String): String = LINE.find(line)?.let { line.substring(it.range.first).substringAfter(": ").trim() } ?: line.trim()

    /**
     * Why did the previous process die? (API 30+). A native abort shows as a signal
     * (e.g. SIGABRT from a GGML_ASSERT), an out-of-memory kill as "low memory".
     */
    private fun previousExitReasons(context: Context): String {
        if (android.os.Build.VERSION.SDK_INT < 30) return ""
        return try {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            val sb = StringBuilder(tr("--- Previous process exits (most recent first) ---\n", "--- Salidas anteriores del proceso (más reciente primero) ---\n"))
            am.getHistoricalProcessExitReasons(context.packageName, 0, 4).forEach { e ->
                sb.append(Date(e.timestamp)).append(tr(" · reason=", " · motivo=")).append(reasonName(e.reason))
                    .append(tr(" · status=", " · estado=")).append(e.status)
                    .append(" · ").append(e.description ?: "").append('\n')
            }
            sb.toString()
        } catch (t: Throwable) {
            ""
        }
    }

    /**
     * One line on how the previous process ended (reason, status, the system's description) and, for a native crash, the readable strings of its
     * tombstone (signal, abort message, the first frames). Empty when unknown. Shown next to the NPU switch, so the cause can be read on the screen
     * and also goes into the log.
     */
    fun lastExitSummary(context: Context): String {
        if (android.os.Build.VERSION.SDK_INT < 30) return ""
        return try {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            val e = am.getHistoricalProcessExitReasons(context.packageName, 0, 3).firstOrNull { it.pid != android.os.Process.myPid() } ?: return ""
            val sb = StringBuilder("${reasonName(e.reason)} · ${tr("status", "estado")} ${e.status} · ${e.description ?: ""}")
            if (e.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) {
                try {
                    e.traceInputStream?.use { ins ->
                        val bytes = ByteArray(200_000)
                        var n = 0
                        while (n < bytes.size) { val r = ins.read(bytes, n, bytes.size - n); if (r <= 0) break; n += r }
                        // Tombstone (protobuf on API 31+, text before): keep the runs of printable characters, which hold the signal, the abort message and the frames.
                        val strings = Regex("[ -~]{6,}").findAll(String(bytes, 0, n, Charsets.ISO_8859_1)).map { it.value.trim() }
                            .filter { it.contains("signal", true) || it.contains("abort", true) || it.contains("ggml", true) || it.contains("hex", true) ||
                                it.contains("fastrpc", true) || it.contains("assert", true) || it.contains("libc", true) || it.contains("Cause", true) || it.contains("llama", true) }
                            .distinct().take(14).joinToString(" | ")
                        if (strings.isNotEmpty()) sb.append(" · ").append(strings.take(1200))
                    }
                } catch (_: Throwable) {}
            }
            sb.toString()
        } catch (_: Throwable) { "" }
    }

    private fun reasonName(r: Int) = when (r) {
        android.app.ApplicationExitInfo.REASON_CRASH -> tr("CRASH (Java exception)", "CRASH (excepción Java)")
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> tr("CRASH_NATIVE (C++ code failure)", "CRASH_NATIVE (fallo en código C++)")
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> tr("LOW_MEMORY (out of RAM)", "LOW_MEMORY (sin RAM)")
        android.app.ApplicationExitInfo.REASON_SIGNALED -> tr("SIGNALED (killed by the system with a signal; status 9 = SIGKILL, the description says who)", "SIGNALED (el sistema la mató con una señal; estado 9 = SIGKILL, la descripción dice quién)")
        android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        else -> tr("code $r", "código $r")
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
        if (!f.exists()) return tr("(The log is still empty.)", "(El log está vacío todavía.)")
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
