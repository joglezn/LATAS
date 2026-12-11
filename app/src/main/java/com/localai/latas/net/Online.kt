// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.InetAddress

/**
 * Whether this phone has a working internet connection right now. Android's own check ("validated") is trusted when it says yes; when it says no
 * (a Wi-Fi without internet, a login page, but also phones that cannot reach Google's check) a quick look-up of a well-known name decides,
 * so a working connection is never taken for a broken one just because Android could not validate it. Call it off the main thread.
 */
object Online {
    fun isAvailable(context: Context): Boolean {
        return try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) || resolves("duckduckgo.com", 2000)
        } catch (_: Exception) {
            true   // cannot tell: do not block the search
        }
    }

    /** True if [host] resolves within [timeoutMs] (the look-up runs in its own thread so it can be abandoned). */
    private fun resolves(host: String, timeoutMs: Long): Boolean {
        var ok = false
        val t = Thread { ok = try { InetAddress.getByName(host); true } catch (_: Exception) { false } }
        t.isDaemon = true; t.start(); t.join(timeoutMs)
        return ok && !t.isAlive
    }
}
