// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
package com.localai.latas.net

import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

/**
 * Finds the host phone again when its address changed (the router gave it another one). The remote client knows the host by the fingerprint
 * of its key, not by its address: it tries the other addresses of its own private network on the saved port, and only the phone whose key
 * has that fingerprint answers (the pinned TLS check refuses every other device, and the client sends nothing before that check).
 * No Android classes: tested on a PC (tools/AppLinkTest.kt).
 */
object HostFinder {
    /** Never more addresses than this (two /24 networks at most): 508 probes fit in the time budget. */
    private const val MAX_CANDIDATES = 508

    /**
     * The other addresses of the /24 networks of [mine] (only private IPv4 ones, as the pairing itself accepts), in text form.
     * With [around] (the last known address of the host) only the network that address belongs to: a different network is not searched.
     */
    fun candidates(mine: List<InetAddress>, around: String? = null): List<String> {
        val out = LinkedHashSet<String>()
        val prefix = around?.substringBeforeLast('.', "")
        for (a in mine) {
            val b = a.address
            if (b.size != 4 || !NetGuard.isPrivate(a)) continue
            if (prefix != null && "${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}" != prefix) continue
            val own = b[3].toInt() and 255
            for (i in 1..254) if (i != own && out.size < MAX_CANDIDATES) out.add("${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}.$i")
        }
        return out.toList()
    }

    /**
     * The first of [candidates] where the host with the key pinned in [ctx] answers on [port], or null. [skip] is the address that already failed.
     * Probes run in parallel, each with a short connection time; the whole search stops after [budgetMs].
     */
    fun find(candidates: List<String>, port: Int, ctx: SSLContext, skip: String? = null, budgetMs: Long = 12_000, connectMs: Int = 700): String? {
        val todo = candidates.filter { it != skip }
        if (todo.isEmpty()) return null
        val pool = Executors.newFixedThreadPool(minOf(32, todo.size)) { r -> Thread(r, "latas-host-finder").apply { isDaemon = true } }
        val found = CompletableFuture<String?>()
        try {
            for (ip in todo) pool.execute {
                if (found.isDone) return@execute
                try { if (AppClient(ip, port, ctx, connectMs).probe()) found.complete(ip) } catch (_: Exception) {}
            }
            return try { found.get(budgetMs, TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
        } finally { pool.shutdownNow() }
    }
}
