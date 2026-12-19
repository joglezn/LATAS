// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What the API needs from the phone. The Android side implements it with the llama engine; the tests with a fake. */
interface ApiBackend {
    /** Name of the loaded model, or "" when none is loaded. */
    fun modelName(): String
    /** Context size in tokens (0: no model). */
    fun contextSize(): Int
    /** Generates; [onPiece] gets the clean text piece by piece and returns false to stop. Returns the whole text. Blocking. */
    fun generate(messages: List<Pair<String, String>>, maxTokens: Int, temperature: Float, onPiece: (String) -> Boolean): String
    /** Same, with the request's `top_p` and `seed` (null: the engine's default / random). The default ignores them, so a backend that has no use for them need not change. */
    fun generate(messages: List<Pair<String, String>>, maxTokens: Int, temperature: Float, topP: Float?, seed: Long?, onPiece: (String) -> Boolean): String =
        generate(messages, maxTokens, temperature, onPiece)
}

/** Content rules. The minors protection is in here and cannot be skipped by using the API. */
interface ApiPolicy {
    /** The refusal text if [userText] must not be answered, else null. */
    fun refusal(userText: String): String?
    /** Added at the end of the system prompt. */
    fun safetyClause(): String
}

class ApiError(val status: Int, val type: String, override val message: String) : Exception(message)

/** The API: OpenAI-style (/v1/models, /v1/chat/completions) and Anthropic-style, experimental (/v1/messages, /v1/messages/count_tokens). */
class ApiHandler(private val backend: ApiBackend, private val policy: ApiPolicy) {
    companion object {
        const val MAX_MESSAGES = 500
        const val MAX_PROMPT_CHARS = 400_000
        const val MAX_OUTPUT_TOKENS = 4096
        const val DEFAULT_OUTPUT_TOKENS = 512
        /** Rough: a token is about 3 characters of text or code. Only an estimate, said so in the docs. */
        fun estimateTokens(chars: Int) = (chars + 2) / 3
        private val rnd = SecureRandom()
        private fun id(prefix: String): String { val b = ByteArray(12); rnd.nextBytes(b); return prefix + b.joinToString("") { "%02x".format(it) } }
    }

    private val gate = Semaphore(1, true)
    private val waiting = AtomicInteger(0)

    /** Already authenticated. */
    fun handle(req: HttpRequest, resp: HttpResponder) {
        val anthropic = req.path.startsWith("/v1/messages")
        try {
            when (req.path) {
                "/v1/models" -> { need(req, "GET"); models(resp) }
                "/v1/chat/completions" -> { need(req, "POST"); chat(req, resp) }
                "/v1/messages" -> { need(req, "POST"); messages(req, resp) }
                "/v1/messages/count_tokens" -> { need(req, "POST"); countTokens(req, resp) }
                else -> throw ApiError(404, "not_found", "not found")
            }
        } catch (e: ApiError) {
            if (resp.hasStarted) return
            resp.json(e.status, errorJson(anthropic, e.type, e.message))
        } catch (e: JsonError) {
            if (resp.hasStarted) return
            resp.json(400, errorJson(anthropic, "invalid_request_error", "the body is not valid JSON"))
        }
    }

    private fun need(req: HttpRequest, method: String) { if (req.method != method) throw ApiError(405, "invalid_request_error", "method not allowed") }

    private fun errorJson(anthropic: Boolean, type: String, msg: String): String =
        if (anthropic) Json.write(mapOf("type" to "error", "error" to mapOf("type" to type, "message" to msg)))
        else Json.write(mapOf("error" to mapOf("message" to msg, "type" to type, "code" to type)))

    // ------------------------------------------------------------------ models
    private fun models(resp: HttpResponder) {
        val name = backend.modelName()
        val data = if (name.isEmpty()) emptyList() else listOf(mapOf("id" to name, "object" to "model", "created" to System.currentTimeMillis() / 1000, "owned_by" to "latas"))
        resp.json(200, Json.write(mapOf("object" to "list", "data" to data)))
    }

    // ------------------------------------------------------------------ parsed request
    private class Job(
        val messages: List<Pair<String, String>>, val maxTokens: Int, val temperature: Float, val stream: Boolean,
        val promptChars: Int, val refusal: String?, val topP: Float? = null, val seed: Long? = null
    )

    private fun body(req: HttpRequest): Map<String, Any?> {
        val ct = req.header("content-type")?.lowercase()
        if (ct != null && !ct.startsWith("application/json")) throw ApiError(400, "invalid_request_error", "content-type must be application/json")
        return Json.parseObject(String(req.body, Charsets.UTF_8))
    }

    /** Text of a content field: a string, or a list of parts. Pictures are not accepted (the photo check would have to run on each one). */
    private fun contentText(c: Any?): String = when (c) {
        null -> ""
        is String -> c
        is List<*> -> c.joinToString("\n") { part ->
            val m = part as? Map<*, *> ?: throw ApiError(400, "invalid_request_error", "bad content part")
            when (m["type"]) {
                "text", "input_text" -> (m["text"] as? String).orEmpty()
                "image", "image_url", "input_image" -> throw ApiError(400, "invalid_request_error", "images are not supported by this server")
                "tool_use" -> "[tool call: " + (m["name"] as? String).orEmpty() + " " + Json.write(m["input"]) + "]"
                "tool_result" -> "[tool result: " + contentText(m["content"]) + "]"
                else -> ""
            }
        }.trim()
        else -> throw ApiError(400, "invalid_request_error", "bad content")
    }

    private fun clampTokens(v: Any?): Int {
        val n = (v as? Number)?.toInt() ?: DEFAULT_OUTPUT_TOKENS
        return n.coerceIn(1, MAX_OUTPUT_TOKENS)
    }

    private fun temp(v: Any?): Float = ((v as? Number)?.toFloat() ?: 0.7f).coerceIn(0f, 2f)
    private fun topP(v: Any?): Float? = (v as? Number)?.toFloat()?.takeIf { it.isFinite() }?.coerceIn(0.05f, 1f)
    private fun seed(v: Any?): Long? = (v as? Number)?.toLong()?.takeIf { it >= 0 }?.and(0x7FFFFFFFL)

    /** Builds the list for the chat template: one system message first, roles alternating, the safety rule appended. */
    private fun build(system: List<String>, turns: List<Pair<String, String>>, maxTokens: Int, temperature: Float, stream: Boolean, topP: Float? = null, seed: Long? = null): Job {
        if (turns.size > MAX_MESSAGES) throw ApiError(413, "invalid_request_error", "too many messages")
        val sys = (system.filter { it.isNotBlank() }.joinToString("\n\n") + policy.safetyClause()).trim()
        val merged = ArrayList<Pair<String, String>>()
        for ((r, t) in turns) {
            val role = if (r == "assistant") "assistant" else "user"
            if (merged.isNotEmpty() && merged.last().first == role) merged[merged.size - 1] = role to (merged.last().second + "\n\n" + t)
            else merged.add(role to t)
        }
        if (merged.isEmpty() || merged.first().first != "user") merged.add(0, "user" to "(start)")
        if (merged.last().first != "user") throw ApiError(400, "invalid_request_error", "the last message must come from the user")
        val all = ArrayList<Pair<String, String>>(); all.add("system" to sys); all.addAll(merged)
        val chars = all.sumOf { it.second.length }
        if (chars > MAX_PROMPT_CHARS) throw ApiError(413, "invalid_request_error", "prompt too large")
        // The content rules look at EVERYTHING the client sent: user turns, tool results, and also the system prompt and the assistant turns, which a
        // client writes itself (a made-up "assistant" turn or a system prompt is the usual way to steer a model): the minors rule cannot be skipped through the API.
        var refusal: String? = null
        for (t in system + merged.map { it.second }) { refusal = policy.refusal(t); if (refusal != null) break }
        return Job(all, maxTokens, temperature, stream, chars, refusal, topP, seed)
    }

    private fun parseOpenAi(m: Map<String, Any?>): Job {
        val list = m["messages"] as? List<*> ?: throw ApiError(400, "invalid_request_error", "messages is required")
        val system = ArrayList<String>(); val turns = ArrayList<Pair<String, String>>()
        for (x in list) {
            val o = x as? Map<*, *> ?: throw ApiError(400, "invalid_request_error", "bad message")
            var t = contentText(o["content"])
            (o["tool_calls"] as? List<*>)?.let { t = (t + " [tool calls: " + Json.write(it) + "]").trim() }
            when (val r = o["role"]) {
                "system", "developer" -> system.add(t)
                "user", "assistant" -> turns.add(r as String to t)
                "tool", "function" -> turns.add("user" to "[tool result: $t]")
                else -> throw ApiError(400, "invalid_request_error", "bad role")
            }
        }
        return build(system, turns, clampTokens(m["max_completion_tokens"] ?: m["max_tokens"]), temp(m["temperature"]), m["stream"] == true, topP(m["top_p"]), seed(m["seed"]))
    }

    private fun parseAnthropic(m: Map<String, Any?>): Job {
        val list = m["messages"] as? List<*> ?: throw ApiError(400, "invalid_request_error", "messages is required")
        val system = ArrayList<String>(); contentText(m["system"]).takeIf { it.isNotEmpty() }?.let { system.add(it) }
        val turns = ArrayList<Pair<String, String>>()
        for (x in list) {
            val o = x as? Map<*, *> ?: throw ApiError(400, "invalid_request_error", "bad message")
            val r = o["role"] as? String
            if (r != "user" && r != "assistant") throw ApiError(400, "invalid_request_error", "bad role")
            turns.add(r to contentText(o["content"]))
        }
        return build(system, turns, clampTokens(m["max_tokens"]), temp(m["temperature"]), m["stream"] == true, topP(m["top_p"]))
    }

    /** Checks the context and fits max_tokens in what is left. Returns the max_tokens to use. */
    private fun fit(job: Job, anthropic: Boolean): Int {
        val ctx = backend.contextSize()
        if (ctx <= 0 || backend.modelName().isEmpty()) throw ApiError(503, "overloaded_error", "no model is loaded in the app")
        val inTokens = estimateTokens(job.promptChars)
        val room = ctx - inTokens - 16
        if (room < 32) throw ApiError(400, if (anthropic) "invalid_request_error" else "context_length_exceeded",
            "the prompt (about $inTokens tokens) does not fit in the context of the model on this phone ($ctx tokens)")
        return minOf(job.maxTokens, room)
    }

    // ------------------------------------------------------------------ generation (one at a time)
    private fun <T> exclusive(block: () -> T): T {
        if (waiting.incrementAndGet() > 3) { waiting.decrementAndGet(); throw ApiError(503, "overloaded_error", "the phone is busy with other requests") }
        try {
            if (!gate.tryAcquire(120, TimeUnit.SECONDS)) throw ApiError(503, "overloaded_error", "the phone is busy with other requests")
        } finally { waiting.decrementAndGet() }
        try { return block() } finally { gate.release() }
    }

    /** Sends the stream through its own thread: a client that stops reading cannot hold the model forever (the queue fills and the run stops). */
    private class StreamPump(private val resp: HttpResponder) {
        private val q = ArrayBlockingQueue<Array<String?>>(256)
        @Volatile var broken = false
        private val t = Thread {
            try {
                while (true) {
                    val it = q.take()
                    if (it[0] == null && it[1] == null) break
                    if (!resp.sse(it[1]!!, it[0])) { broken = true; break }
                }
            } catch (_: InterruptedException) {} catch (_: Exception) { broken = true }
        }.apply { isDaemon = true; name = "latas-sse"; start() }

        fun send(event: String?, data: String): Boolean {
            if (broken) return false
            return try { q.offer(arrayOf(event, data), 10, TimeUnit.SECONDS).also { if (!it) broken = true } } catch (_: InterruptedException) { false }
        }
        /** Waits (a little) until what is queued has been written. */
        fun close() {
            try { q.offer(arrayOf(null, null), 5, TimeUnit.SECONDS); t.join(5000) } catch (_: InterruptedException) {}
            if (t.isAlive) t.interrupt()
        }
    }

    private fun run(job: Job, maxTokens: Int, onPiece: (String) -> Boolean): String {
        if (job.refusal != null) { onPiece(job.refusal); return job.refusal }
        val sent = StringBuilder()
        val full = backend.generate(job.messages, maxTokens, job.temperature, job.topP, job.seed) { p -> sent.append(p); onPiece(p) }
        if (sent.isEmpty() && full.isNotEmpty()) onPiece(full)   // an error or a placeholder that was not streamed
        return full
    }

    // ------------------------------------------------------------------ OpenAI
    private fun chat(req: HttpRequest, resp: HttpResponder) {
        val job = parseOpenAi(body(req))
        val max = if (job.refusal != null) job.maxTokens else fit(job, false)
        val model = backend.modelName().ifEmpty { "latas" }
        val cid = id("chatcmpl-"); val created = System.currentTimeMillis() / 1000
        fun chunk(delta: Map<String, Any?>, finish: String?) = Json.write(mapOf("id" to cid, "object" to "chat.completion.chunk", "created" to created, "model" to model,
            "choices" to listOf(mapOf("index" to 0, "delta" to delta, "finish_reason" to finish))))
        if (job.stream) {
            exclusive {
                resp.startSse()
                val pump = StreamPump(resp)
                try {
                    pump.send(null, chunk(mapOf("role" to "assistant", "content" to ""), null))
                    val full = run(job, max) { p -> pump.send(null, chunk(mapOf("content" to p), null)) }
                    if (!pump.broken) { pump.send(null, chunk(emptyMap(), "stop")); pump.send(null, "[DONE]") }
                    full
                } finally { pump.close() }
            }
        } else {
            val text = exclusive { run(job, max) { true } }
            val pt = estimateTokens(job.promptChars); val ct = estimateTokens(text.length)
            resp.json(200, Json.write(mapOf("id" to cid, "object" to "chat.completion", "created" to created, "model" to model,
                "choices" to listOf(mapOf("index" to 0, "message" to mapOf("role" to "assistant", "content" to text), "finish_reason" to "stop")),
                "usage" to mapOf("prompt_tokens" to pt, "completion_tokens" to ct, "total_tokens" to pt + ct))))
        }
    }

    // ------------------------------------------------------------------ Anthropic (experimental)
    private fun messages(req: HttpRequest, resp: HttpResponder) {
        val job = parseAnthropic(body(req))
        val max = if (job.refusal != null) job.maxTokens else fit(job, true)
        val model = backend.modelName().ifEmpty { "latas" }
        val mid = id("msg_"); val inTok = estimateTokens(job.promptChars)
        if (job.stream) {
            exclusive {
                resp.startSse()
                val pump = StreamPump(resp)
                try {
                    pump.send("message_start", Json.write(mapOf("type" to "message_start", "message" to mapOf("id" to mid, "type" to "message", "role" to "assistant",
                        "model" to model, "content" to emptyList<Any>(), "stop_reason" to null, "stop_sequence" to null,
                        "usage" to mapOf("input_tokens" to inTok, "output_tokens" to 1)))))
                    pump.send("content_block_start", Json.write(mapOf("type" to "content_block_start", "index" to 0, "content_block" to mapOf("type" to "text", "text" to ""))))
                    pump.send("ping", Json.write(mapOf("type" to "ping")))
                    val full = run(job, max) { p ->
                        pump.send("content_block_delta", Json.write(mapOf("type" to "content_block_delta", "index" to 0, "delta" to mapOf("type" to "text_delta", "text" to p))))
                    }
                    if (!pump.broken) {
                        pump.send("content_block_stop", Json.write(mapOf("type" to "content_block_stop", "index" to 0)))
                        pump.send("message_delta", Json.write(mapOf("type" to "message_delta", "delta" to mapOf("stop_reason" to "end_turn", "stop_sequence" to null),
                            "usage" to mapOf("output_tokens" to estimateTokens(full.length)))))
                        pump.send("message_stop", Json.write(mapOf("type" to "message_stop")))
                    }
                    full
                } finally { pump.close() }
            }
        } else {
            val text = exclusive { run(job, max) { true } }
            resp.json(200, Json.write(mapOf("id" to mid, "type" to "message", "role" to "assistant", "model" to model,
                "content" to listOf(mapOf("type" to "text", "text" to text)), "stop_reason" to "end_turn", "stop_sequence" to null,
                "usage" to mapOf("input_tokens" to inTok, "output_tokens" to estimateTokens(text.length)))))
        }
    }

    private fun countTokens(req: HttpRequest, resp: HttpResponder) {
        val job = parseAnthropic(body(req).let { if (it.containsKey("max_tokens")) it else it + ("max_tokens" to 1L) })
        resp.json(200, Json.write(mapOf("input_tokens" to estimateTokens(job.promptChars))))
    }
}
