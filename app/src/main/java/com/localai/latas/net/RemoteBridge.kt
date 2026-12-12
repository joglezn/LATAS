// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import android.content.Context
import com.localai.latas.bot.InAppChat
import com.localai.latas.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * The "Remote client" mode: this phone is only the chat screen of another phone that runs the model. The chat screen is the usual one
 * ([InAppChat]); this bridge sends what the user writes to the host and puts what the host says into the chat, over the encrypted link.
 */
class RemoteBridge(private val context: Context, private val store: NetStore) {
    companion object {
        private val _state = MutableStateFlow("")
        /** A line for the screen ("Connected to the model X", "Reconnecting…"). */
        val state: StateFlow<String> = _state
    }

    private var job: Job? = null
    private val localId = HashMap<Int, Int>()   // host message id -> id in this phone's chat

    fun start(scope: CoroutineScope) {
        InAppChat.init(context)
        job?.cancel()
        job = scope.launch(Dispatchers.IO) {
            var wait = 2000L
            var unreachable = 0       // failures in a row that look like "the host is not at this address"
            var lastSearch = 0L
            var searches = 0          // searches in a row that found nothing: the pause grows (1, 5, then 30 minutes)
            while (isActive) {
                val rh = store.remoteHost
                if (rh == null) { _state.value = tr("Not paired: use the pairing code of the other phone.", "Sin emparejar: usa el código de emparejamiento del otro teléfono."); return@launch }
                try {
                    _state.value = tr("Connecting…", "Conectando…")
                    val cert = NetIdentity.certificate(emptyList(), 3650)
                    val client = AppClient(rh.host, rh.port, NetIdentity.clientContext(cert, rh.fingerprint))
                    val model = client.status()
                    if (client.hostEpoch != store.remoteEpoch) { store.remoteEpoch = client.hostEpoch; store.remoteAfter = 0 }
                    _state.value = tr("Connected to ${model.ifEmpty { "the other phone" }}", "Conectado a ${model.ifEmpty { "el otro teléfono" }}")
                    wait = 2000L; searches = 0; unreachable = 0
                    val sender = launch { sendLoop(client) }
                    try {
                        while (isActive) {
                            val (events, last) = client.events(store.remoteAfter, 20)
                            for (e in events) handle(client, e)
                            if (last != store.remoteAfter) store.remoteAfter = last
                        }
                    } finally { sender.cancel() }
                } catch (e: Exception) {
                    if (!isActive) break
                    _state.value = tr("Reconnecting… (${e.message ?: e.javaClass.simpleName})", "Reconectando… (${e.message ?: e.javaClass.simpleName})")
                    // The router may have given the host another address: look for the phone with the pinned key in this network (at most once a minute).
                    val gone = e is java.net.ConnectException || e is java.net.SocketTimeoutException || e is java.net.NoRouteToHostException || e is javax.net.ssl.SSLException
                    unreachable = if (gone) unreachable + 1 else 0
                    if (unreachable >= 2 && System.currentTimeMillis() - lastSearch > (listOf(60_000L, 300_000L, 1_800_000L)[minOf(searches, 2)])) {
                        lastSearch = System.currentTimeMillis()
                        _state.value = tr("Looking for the other phone on this network…", "Buscando el otro teléfono en esta red…")
                        val cur = store.remoteHost
                        val ip = if (cur == null) null else try {
                            // Only the network the host was last seen in (same /24 as its saved address), over Wi-Fi or Ethernet; cancelling the bridge stops the probes.
                            kotlinx.coroutines.runInterruptible {
                                HostFinder.find(HostFinder.candidates(NetStore.privateAddresses(lanOnly = true), around = cur.host), cur.port,
                                    NetIdentity.clientContext(NetIdentity.certificate(emptyList(), 3650), cur.fingerprint), skip = cur.host)
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
                        if (cur != null && ip != null) {
                            store.remoteHost = NetStore.RemoteHost(ip, cur.port, cur.fingerprint, cur.model)
                            unreachable = 0; wait = 2000L; searches = 0
                            continue
                        }
                        searches++
                    }
                    delay(wait); wait = minOf(wait * 2, 30_000L)
                }
            }
        }
    }

    fun stop() { job?.cancel(); job = null; _state.value = "" }

    private suspend fun sendLoop(client: AppClient) {
        while (true) {
            val u = InAppChat.incoming.receive()
            try {
                val m = u.getJSONObject("message")
                val photo = m.optJSONArray("photo")?.getJSONObject(0)?.optString("file_id")
                if (photo != null) client.send(m.optString("caption"), client.upload(File(photo))) else client.send(m.optString("text"))
            } catch (e: Exception) {
                InAppChat.addBot(tr("⚠️ The message could not be sent to the other phone (${e.message ?: e.javaClass.simpleName}). Try again when it is connected.",
                    "⚠️ No se pudo enviar el mensaje al otro teléfono (${e.message ?: e.javaClass.simpleName}). Inténtalo de nuevo cuando esté conectado."))
            }
        }
    }

    private fun handle(client: AppClient, e: Map<String, Any?>) {
        val mid = (e["mid"] as? Long)?.toInt()
        when (e["t"]) {
            "text" -> InAppChat.addBot(e["text"] as? String ?: "").also { if (mid != null) localId[mid] = it }
            "html" -> InAppChat.addBot(e["text"] as? String ?: "", html = true).also { if (mid != null) localId[mid] = it }
            "edit" -> mid?.let { id -> localId[id]?.let { InAppChat.edit(it, e["text"] as? String ?: "") } }
            "media" -> {
                val kind = when (e["kind"]) { "video" -> InAppChat.Kind.VIDEO; "document" -> InAppChat.Kind.DOCUMENT; else -> InAppChat.Kind.PHOTO }
                val name = (e["name"] as? String ?: "file").replace(Regex("[^A-Za-z0-9._-]"), "_")
                val f = File(context.cacheDir, "remote_${System.nanoTime()}_$name")
                if (client.download(e["file"] as? String ?: "", f)) {
                    InAppChat.addBotMedia(kind, f, e["caption"] as? String ?: "").also { if (mid != null) localId[mid] = it }
                    f.delete()
                } else InAppChat.addBot(tr("⚠️ A file from the other phone could not be downloaded.", "⚠️ No se pudo descargar un archivo del otro teléfono."))
            }
        }
        if (localId.size > 2000) localId.clear()
    }
}
