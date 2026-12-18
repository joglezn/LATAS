// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import com.localai.latas.bot.ContentGuard
import com.localai.latas.llama.LlamaApiClient
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** The text model of the phone for the API. Runs on the connection thread; the engine itself serialises the requests. */
class LlamaBackend(private val llama: LlamaApiClient) : ApiBackend {
    override fun modelName() = llama.modelName()
    override fun contextSize() = llama.contextSize()
    override fun generate(messages: List<Pair<String, String>>, maxTokens: Int, temperature: Float, onPiece: (String) -> Boolean): String =
        generate(messages, maxTokens, temperature, null, null, onPiece)

    override fun generate(messages: List<Pair<String, String>>, maxTokens: Int, temperature: Float, topP: Float?, seed: Long?, onPiece: (String) -> Boolean): String {
        val arr = JSONArray()
        messages.forEach { (r, c) -> arr.put(JSONObject().put("role", r).put("content", c)) }
        val d = LlamaApiClient.Sampling()
        val sampling = d.copy(topP = topP ?: d.topP, seed = seed ?: d.seed)
        return runBlocking { llama.generateChatCompletionStream(arr, maxTokens, temperature, sampling, onPiece) }
    }
}

/** The content rules of the app, applied to every API request. The minors protection is always on, in both editions. */
object GuardPolicy : ApiPolicy {
    override fun refusal(userText: String): String? = ContentGuard.checkChat(userText)?.let { ContentGuard.refusal(it) }
    override fun safetyClause(): String = ContentGuard.safetyClause()
}
