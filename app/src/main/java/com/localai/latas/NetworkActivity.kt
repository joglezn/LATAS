// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.localai.latas.net.AppClient
import com.localai.latas.net.NetIdentity
import com.localai.latas.net.NetStore
import com.localai.latas.net.NetworkHost
import com.localai.latas.net.PairingCode
import com.localai.latas.net.RemoteBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings of the two network modes. "Network server": the API for computers (key, HTTPS, examples) and the link with other phones
 * (pairing code, paired phones). "Remote client": paste the pairing code of the host phone. The screen is built in code (no layout file).
 */
class NetworkActivity : AppCompatActivity() {
    private lateinit var store: NetStore
    private lateinit var root: LinearLayout
    private lateinit var statusView: TextView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun mode() = getSharedPreferences("latas_prefs", Context.MODE_PRIVATE).getString("CONNECTION_MODE", "inapp")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = NetStore(getSharedPreferences("latas_prefs", Context.MODE_PRIVATE))
        title = tr("Network", "Red")
        val scroll = ScrollView(this)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(32)) }
        scroll.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)
        statusView = text("", bold = true)
        lifecycleScope.launch {
            NetworkHost.status.collect { render() }
        }
        lifecycleScope.launch {
            RemoteBridge.state.collect { if (mode() == "remote") render() }
        }
    }

    override fun onResume() { super.onResume(); render() }

    // ------------------------------------------------------------------ small view helpers
    private fun text(t: String, bold: Boolean = false, small: Boolean = false, mono: Boolean = false): TextView = TextView(this).apply {
        this.text = t
        textSize = if (small) 13f else 15f
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        if (mono) { typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true) }
        setPadding(0, dp(6), 0, dp(2))
    }
    private fun button(t: String, onClick: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { onClick() } }
    private fun copy(label: String, value: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, tr("Copied", "Copiado"), Toast.LENGTH_SHORT).show()
    }
    private fun toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) = MaterialSwitch(this).apply {
        text = label; isChecked = checked; setOnCheckedChangeListener { _, v -> onChange(v); render() }
    }

    // ------------------------------------------------------------------ screen
    private fun render() {
        root.removeAllViews()
        when (mode()) {
            "server" -> renderServer()
            "remote" -> renderRemote()
            else -> root.addView(text(tr("Choose \"Network server\" or \"Remote client\" in the connection mode first.", "Elige antes «Servidor de red» o «Cliente remoto» en el modo de conexión.")))
        }
    }

    private fun renderServer() {
        val st = NetworkHost.status.value
        root.addView(text(tr("Network server", "Servidor de red"), bold = true))
        root.addView(text(tr("Other devices use the model that runs on this phone. Nothing goes through any server of the developer: the devices talk to this phone directly, on your private network (Wi-Fi or a VPN such as Tailscale). The server never listens on mobile data.",
            "Otros dispositivos usan el modelo que funciona en este teléfono. Nada pasa por ningún servidor del desarrollador: los dispositivos hablan directamente con este teléfono, en tu red privada (Wi-Fi o una VPN como Tailscale). El servidor nunca escucha en datos móviles."), small = true))
        statusView.text = when {
            st.error != null -> "❌ ${st.error}"
            st.running -> tr("● Running", "● Funcionando")
            else -> tr("○ Stopped. Use the Start button of the main screen.", "○ Parado. Usa el botón Iniciar de la pantalla principal.")
        }
        (statusView.parent as? ViewGroup)?.removeView(statusView)
        root.addView(statusView)

        // ---- computers
        root.addView(text(tr("1. API for computers (OpenAI and Anthropic style)", "1. API para ordenadores (estilo OpenAI y Anthropic)"), bold = true))
        root.addView(toggle(tr("Enable the API", "Activar la API"), store.apiEnabled) { store.apiEnabled = it })
        if (store.apiEnabled) {
            root.addView(toggle(tr("HTTPS (recommended)", "HTTPS (recomendado)"), store.apiHttps) { store.apiHttps = it })
            if (!store.apiHttps) root.addView(text(tr("⚠️ Without HTTPS the key and the text travel unencrypted: anyone on the same Wi-Fi can read them. Use it only on a network you fully trust.",
                "⚠️ Sin HTTPS la clave y el texto viajan sin cifrar: cualquiera en la misma Wi-Fi puede leerlos. Úsalo solo en una red de total confianza."), small = true))
            root.addView(text(tr("Port", "Puerto"), small = true))
            root.addView(EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER; setText(store.apiPort.toString())
                setOnFocusChangeListener { _, f -> if (!f) store.apiPort = text.toString().toIntOrNull() ?: NetStore.DEFAULT_API_PORT }
            })
            val key = try { store.apiKey() } catch (e: Exception) { null }
            if (key == null) root.addView(text(tr("⚠️ This phone cannot keep the key safely (Android Keystore unavailable), so the API is off.", "⚠️ Este teléfono no puede guardar la clave de forma segura (Android Keystore no disponible), así que la API no se activa."), small = true))
            else {
                root.addView(text(tr("API key (secret: whoever has it can use the model)", "Clave de la API (secreta: quien la tenga puede usar el modelo)"), small = true))
                root.addView(button(tr("Copy the key", "Copiar la clave")) { copy("LATAS key", key) })
                root.addView(button(tr("New key (disconnects everyone)", "Nueva clave (desconecta a todos)")) {
                    MaterialAlertDialogBuilder(this).setMessage(tr("The old key stops working at once. Continue?", "La clave anterior deja de funcionar en el acto. ¿Continuar?"))
                        .setPositiveButton(tr("New key", "Nueva clave")) { _, _ -> store.regenerateApiKey(); render() }.setNegativeButton(tr("Cancel", "Cancelar"), null).show()
                })
                val url = st.apiUrl ?: "${if (store.apiHttps) "https" else "http"}://<${tr("phone IP", "IP del teléfono")}>:${store.apiPort}"
                val cert = if (store.apiHttps) " --cacert latas.pem" else ""
                root.addView(text(tr("Examples (replace KEY with the key):", "Ejemplos (cambia KEY por la clave):"), small = true))
                root.addView(text(
                    "curl$cert $url/v1/chat/completions \\\n  -H \"Authorization: Bearer KEY\" -H \"Content-Type: application/json\" \\\n  -d '{\"messages\":[{\"role\":\"user\",\"content\":\"Hello\"}]}'\n\n" +
                        "# OpenAI clients (Open WebUI, Continue, Aider…)\nOPENAI_BASE_URL=$url/v1\nOPENAI_API_KEY=KEY\n\n" +
                        "# Claude Code (experimental)\nANTHROPIC_BASE_URL=$url\nANTHROPIC_API_KEY=KEY" + (if (store.apiHttps) "\nNODE_EXTRA_CA_CERTS=latas.pem" else ""),
                    small = true, mono = true))
                if (store.apiHttps) {
                    root.addView(text(tr("The phone makes its own certificate. Save it as latas.pem on the computer (it changes if the phone's IP changes):", "El teléfono crea su propio certificado. Guárdalo como latas.pem en el ordenador (cambia si cambia la IP del teléfono):"), small = true))
                    root.addView(button(tr("Copy the certificate (PEM)", "Copiar el certificado (PEM)")) {
                        val nh = NetworkHost.current
                        if (nh == null) Toast.makeText(this, tr("Start the server first", "Inicia antes el servidor"), Toast.LENGTH_SHORT).show() else copy("LATAS certificate", nh.apiCertificatePem())
                    })
                }
                root.addView(text(tr("Honest limits: one request at a time; the phone's model has a small context, so very large prompts (such as Claude Code's) may be refused or take minutes. Works best with light clients on small tasks.",
                    "Límites reales: una petición a la vez; el modelo del teléfono tiene un contexto pequeño, así que los prompts muy grandes (como los de Claude Code) pueden rechazarse o tardar minutos. Funciona mejor con clientes ligeros y tareas pequeñas."), small = true))
            }
        }

        // ---- phones
        root.addView(text(tr("2. Other phones with LATAS (the other phone is the screen)", "2. Otros teléfonos con LATAS (el otro teléfono es la pantalla)"), bold = true))
        root.addView(toggle(tr("Enable the link with phones", "Activar el enlace con teléfonos"), store.linkEnabled) { store.linkEnabled = it })
        if (store.linkEnabled) {
            root.addView(text(tr("Encrypted end to end (TLS 1.3, both phones prove who they are with a key that never leaves the phone). Only phones you pair can connect.",
                "Cifrado de extremo a extremo (TLS 1.3, los dos teléfonos demuestran quiénes son con una clave que no sale del teléfono). Solo se conectan los teléfonos que emparejes."), small = true))
            root.addView(button(tr("Pair a phone", "Emparejar un teléfono")) {
                val code = NetworkHost.current?.pairingCode()
                if (code == null) Toast.makeText(this, tr("Start the server first", "Inicia antes el servidor"), Toast.LENGTH_SHORT).show()
                else MaterialAlertDialogBuilder(this).setTitle(tr("Pairing code", "Código de emparejamiento"))
                    .setMessage(tr("Valid 5 minutes, works once. On the other phone choose \"Remote client\" and paste it. Share it only with that phone.", "Vale 5 minutos y se usa una sola vez. En el otro teléfono elige «Cliente remoto» y pégalo. Compártelo solo con ese teléfono.") + "\n\n" + code)
                    .setPositiveButton(tr("Copy", "Copiar")) { _, _ -> copy("LATAS code", code) }.setNegativeButton(tr("Close", "Cerrar"), null).show()
            })
            val paired = NetworkHost.current?.book?.list() ?: store.pairedStore.load()
            root.addView(text(if (paired.isEmpty()) tr("No phones paired.", "Ningún teléfono emparejado.") else tr("Paired phones:", "Teléfonos emparejados:"), small = true))
            paired.forEach { d ->
                root.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(TextView(context).apply { text = d.name; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
                    addView(button(tr("Revoke", "Revocar")) {
                        NetworkHost.current?.book?.revoke(d.fingerprint) ?: store.pairedStore.save(store.pairedStore.load().filter { it.fingerprint != d.fingerprint }); render()
                    })
                })
            }
        }
        root.addView(text(tr("Changes apply the next time the server starts.", "Los cambios se aplican la próxima vez que se inicie el servidor."), small = true))
    }

    private fun renderRemote() {
        root.addView(text(tr("Remote client", "Cliente remoto"), bold = true))
        root.addView(text(tr("This phone is only the chat screen: the model runs on the other phone (the host). Everything between the two phones is encrypted.",
            "Este teléfono es solo la pantalla del chat: el modelo funciona en el otro teléfono (el anfitrión). Todo lo que va entre los dos teléfonos está cifrado."), small = true))
        val rh = store.remoteHost
        if (rh != null) {
            root.addView(text(tr("Paired with ${rh.host}:${rh.port}${if (rh.model.isNotEmpty()) " (${rh.model})" else ""}", "Emparejado con ${rh.host}:${rh.port}${if (rh.model.isNotEmpty()) " (${rh.model})" else ""}"), bold = true))
            root.addView(text(RemoteBridge.state.value.ifEmpty { tr("Use the Start button of the main screen to connect.", "Usa el botón Iniciar de la pantalla principal para conectar.") }, small = true))
            root.addView(button(tr("Unpair", "Desemparejar")) {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        try { AppClient(rh.host, rh.port, NetIdentity.clientContext(NetIdentity.certificate(emptyList(), 3650), rh.fingerprint)).unpair() } catch (_: Exception) {}
                    }
                    store.remoteHost = null; store.remoteAfter = 0; render()
                }
            })
        }
        root.addView(text(tr("Pairing code of the host phone:", "Código de emparejamiento del teléfono anfitrión:"), small = true))
        val et = EditText(this).apply { hint = "latas://pair?…"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; minLines = 2 }
        root.addView(et)
        val result = text("", small = true)
        root.addView(button(tr("Pair", "Emparejar")) {
            val code = PairingCode.parse(et.text.toString())
            if (code == null) { result.text = tr("That is not a valid code (it must come from the host phone, on your private network).", "Ese código no es válido (debe venir del teléfono anfitrión, en tu red privada)."); return@button }
            result.text = tr("Pairing…", "Emparejando…")
            lifecycleScope.launch {
                val msg = withContext(Dispatchers.IO) {
                    try {
                        val client = AppClient(code.host, code.port, NetIdentity.clientContext(NetIdentity.certificate(emptyList(), 3650), code.hostFingerprint))
                        val model = client.pair(code.secret, android.os.Build.MODEL ?: "phone")
                        store.remoteHost = NetStore.RemoteHost(code.host, code.port, code.hostFingerprint, model); store.remoteAfter = 0; store.remoteEpoch = 0
                        null
                    } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                }
                if (msg == null) render() else result.text = tr("Could not pair: $msg. Check that both phones are on the same network and that the code is fresh.", "No se pudo emparejar: $msg. Comprueba que los dos teléfonos están en la misma red y que el código es reciente.")
            }
        })
        root.addView(result)
    }
}
