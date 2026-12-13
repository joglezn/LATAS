// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import androidx.lifecycle.repeatOnLifecycle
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
 * Settings of the three network modes, each with its own screen: "API for computers" (key, HTTPS, examples), "Phone host" (QR code and
 * pairing code, paired phone) and "Remote client" (scan the QR code of the host). The screen is built in code (no layout file).
 */
class NetworkActivity : AppCompatActivity() {
    private lateinit var store: NetStore
    private lateinit var root: LinearLayout
    private lateinit var statusView: TextView
    private var codeDialog: androidx.appcompat.app.AlertDialog? = null
    private var askDialog: androidx.appcompat.app.AlertDialog? = null
    /** Pairs with the code the camera read; set by the "Remote client" screen. */
    private var scanned: String? = null
    /** What the pairing says ("Pairing…" or the error). Kept here, not in a view: the screen is drawn again (onResume, state changes) and a view would be lost. */
    private var pairMessage: String? = null
    private var pairing = false
    // The result can arrive before the screen is drawn again (Android may have recreated it): keep it and pair as soon as the "Remote client" screen exists.
    private val scan = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringExtra(QrScanActivity.EXTRA_TEXT)?.let { scanned = it; render() }
    }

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
        // A phone with a valid code asks to pair: the owner decides (so a leaked code is not enough to get in).
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                NetworkHost.pending.collect { p ->
                    if (p == null) { askDialog?.dismiss(); askDialog = null; return@collect }
                    codeDialog?.dismiss()
                    askDialog = MaterialAlertDialogBuilder(this@NetworkActivity).setCancelable(false)
                        .setTitle(tr("A phone wants to pair", "Un teléfono quiere emparejarse"))
                        .setMessage(tr("Name: ${p.name}\n\nFingerprint of its key:\n${p.fingerprint}\n\nAccept only if it is the phone you are pairing now. You can compare the fingerprint with the one in that phone's Network settings → Security.",
                            "Nombre: ${p.name}\n\nHuella de su clave:\n${p.fingerprint}\n\nAcepta solo si es el teléfono que estás emparejando ahora. Puedes comparar la huella con la de Ajustes de red → Seguridad de ese teléfono."))
                        .setPositiveButton(tr("Accept", "Aceptar")) { _, _ -> p.decide(true) }
                        .setNegativeButton(tr("Reject", "Rechazar")) { _, _ -> p.decide(false) }.show()
                }
            }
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
        val clip = ClipData.newPlainText(label, value)
        // marked sensitive: Android 13+ hides the preview of what was copied (a key must not show on the screen)
        if (android.os.Build.VERSION.SDK_INT >= 33) clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
        Toast.makeText(this, tr("Copied", "Copiado"), Toast.LENGTH_SHORT).show()
    }
    private fun toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) = MaterialSwitch(this).apply {
        text = label; isChecked = checked; setOnCheckedChangeListener { _, v -> onChange(v); render() }
    }

    /** One line of the security summary: a green tick (protected), an orange warning (not protected) or grey (information). */
    private fun secLine(level: Int, t: String): TextView = TextView(this).apply {
        text = (when (level) { 0 -> "🔒 "; 1 -> "⚠️ "; else -> "ℹ️ " }) + t
        textSize = 13.5f
        setTextColor(when (level) { 0 -> 0xFF2E7D32.toInt(); 1 -> 0xFFE65100.toInt(); else -> currentTextColor })
        setPadding(0, dp(3), 0, dp(3))
    }

    private fun hardwareLine(): TextView? = when (NetIdentity.hardwareBacked()) {
        true -> secLine(0, tr("This phone's private key is in secure hardware and cannot be copied out.", "La clave privada de este teléfono está en hardware seguro y no se puede copiar."))
        false -> secLine(2, tr("This phone's private key is in Android's software Keystore (this phone has no secure hardware for it): it cannot be read by other apps.", "La clave privada de este teléfono está en el Keystore por software de Android (este teléfono no tiene hardware seguro para ello): otras apps no pueden leerla."))
        null -> null
    }

    private fun card(vararg lines: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setStroke(dp(1), 0x66888888) }
        lines.forEach { if (it != null) addView(it) }
        (layoutParams as? ViewGroup.MarginLayoutParams)
    }

    /** What protects the connections right now, in plain words, with the real fingerprint to compare on the other device. */
    private fun securityCardServer(st: com.localai.latas.net.NetStatus): View {
        val v = ArrayList<View>()
        v.add(text(tr("Security", "Seguridad"), bold = true))
        if (st.running) {
            val ip = (st.apiUrl ?: st.linkAddress)?.substringAfter("://")?.substringBefore(':')
            v.add(secLine(0, tr("Listening only on $ip (your private network). Not reachable from mobile data or the internet.", "Escuchando solo en $ip (tu red privada). No es accesible desde datos móviles ni desde internet.")))
        } else v.add(secLine(2, tr("Stopped: nothing is listening.", "Parado: no escucha nada.")))
        if (mode() == "server") {
            if (store.apiHttps) v.add(secLine(0, tr("Computer API: HTTPS (TLS 1.3) and a secret key are required.", "API para ordenadores: se exige HTTPS (TLS 1.3) y una clave secreta.")))
            else v.add(secLine(1, tr("Computer API: NO encryption. Anyone on this Wi-Fi can read the key and your text.", "API para ordenadores: SIN cifrado. Cualquiera en esta Wi-Fi puede leer la clave y tu texto.")))
            v.add(secLine(0, tr("Wrong keys are slowed down and then blocked. Web pages in a browser cannot use the API.", "Las claves erróneas se frenan y luego se bloquean. Las páginas web de un navegador no pueden usar la API.")))
        }
        if (mode() == "host") v.add(secLine(0, tr("Phone link: encrypted end to end (TLS 1.3), both phones prove who they are, only paired phones get in.", "Enlace con teléfonos: cifrado de extremo a extremo (TLS 1.3), los dos teléfonos demuestran quiénes son, solo entran los emparejados.")))
        v.add(secLine(0, tr("The protection against sexual content involving minors applies to every request and cannot be turned off.", "La protección contra el contenido sexual con menores se aplica a todas las peticiones y no se puede desactivar.")))
        hardwareLine()?.let { v.add(it) }
        v.add(secLine(2, tr("Fingerprint of this phone (compare it with the other device):", "Huella de este teléfono (compárala con el otro dispositivo):")))
        v.add(text(try { NetIdentity.fingerprint() } catch (e: Exception) { "?" }, small = true, mono = true))
        v.add(secLine(2, tr("Everything runs on your devices: no server of the developer, nothing is sent to anyone else.", "Todo funciona en tus dispositivos: sin servidor del desarrollador, no se envía nada a nadie más.")))
        return card(*v.toTypedArray())
    }

    private fun securityCardRemote(rh: NetStore.RemoteHost?): View {
        val v = ArrayList<View>()
        v.add(text(tr("Security", "Seguridad"), bold = true))
        if (rh == null) v.add(secLine(2, tr("Not paired yet. Pairing checks the other phone's key and uses a code that works once for 5 minutes.", "Aún sin emparejar. El emparejamiento comprueba la clave del otro teléfono y usa un código que vale una vez durante 5 minutos.")))
        else {
            v.add(secLine(0, tr("Encrypted end to end (TLS 1.3). This phone only talks to the host whose key it checked when pairing; any other is refused.", "Cifrado de extremo a extremo (TLS 1.3). Este teléfono solo habla con el anfitrión cuya clave comprobó al emparejar; cualquier otro se rechaza.")))
            v.add(secLine(2, tr("Fingerprint of the host (must match the one shown on the host):", "Huella del anfitrión (debe coincidir con la que muestra el anfitrión):")))
            v.add(text(rh.fingerprint, small = true, mono = true))
        }
        hardwareLine()?.let { v.add(it) }
        v.add(secLine(2, tr("Nothing goes through the developer or any relay: the two phones talk directly.", "Nada pasa por el desarrollador ni por ningún relé: los dos teléfonos hablan directamente.")))
        return card(*v.toTypedArray())
    }

    // ------------------------------------------------------------------ screen
    private fun render() {
        root.removeAllViews()
        when (mode()) {
            "server" -> renderApi()
            "host" -> renderHost()
            "remote" -> renderRemote()
            else -> root.addView(text(tr("Choose \"API for computers\", \"Phone host\" or \"Remote client\" in the connection mode first.", "Elige antes «API para ordenadores», «Anfitrión de teléfono» o «Cliente remoto» en el modo de conexión.")))
        }
    }

    /** Mode "API for computers": OpenAI and Anthropic style API, key, HTTPS. Nothing about phones here. */
    private fun renderApi() {
        val st = NetworkHost.status.value
        root.addView(text(tr("API for computers", "API para ordenadores"), bold = true))
        root.addView(text(tr("Computers and tools (Open WebUI, Continue, Aider…) use the model that runs on this phone, through an OpenAI-style API (and an experimental Anthropic-style one). Nothing goes through any server of the developer: the devices talk to this phone directly, on your private network (Wi-Fi or a VPN such as Tailscale). The server never listens on mobile data.",
            "Ordenadores y herramientas (Open WebUI, Continue, Aider…) usan el modelo que funciona en este teléfono, con una API estilo OpenAI (y otra, experimental, estilo Anthropic). Nada pasa por ningún servidor del desarrollador: los dispositivos hablan directamente con este teléfono, en tu red privada (Wi-Fi o una VPN como Tailscale). El servidor nunca escucha en datos móviles."), small = true))
        root.addView(securityCardServer(st))
        serverStatus(st)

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
        root.addView(text(tr("Changes apply the next time the server starts.", "Los cambios se aplican la próxima vez que se inicie el servidor."), small = true))
    }

    private fun serverStatus(st: com.localai.latas.net.NetStatus) {
        statusView.text = when {
            st.error != null -> "❌ ${st.error}"
            st.running -> tr("● Running", "● Funcionando")
            else -> tr("○ Stopped. Use the Start button of the main screen.", "○ Parado. Usa el botón Iniciar de la pantalla principal.")
        }
        (statusView.parent as? ViewGroup)?.removeView(statusView)
        root.addView(statusView)
    }

    /** Mode "Phone host": another phone with LATAS is the chat screen. Pairing by QR code (or by the code as text). */
    private fun renderHost() {
        val st = NetworkHost.status.value
        root.addView(text(tr("Phone host", "Anfitrión de teléfono"), bold = true))
        root.addView(text(tr("Another phone with LATAS is the chat screen and uses the model that runs on this phone. The two phones talk directly on your private network (same Wi-Fi or a VPN such as Tailscale), encrypted end to end: nothing goes through any server of the developer.",
            "Otro teléfono con LATAS es la pantalla de chat y usa el modelo que funciona en este teléfono. Los dos teléfonos hablan directamente por tu red privada (la misma Wi-Fi o una VPN como Tailscale), cifrado de extremo a extremo: nada pasa por ningún servidor del desarrollador."), small = true))
        root.addView(securityCardServer(st))
        serverStatus(st)

        val pairedNow = NetworkHost.current?.book?.hasPaired() ?: store.pairedStore.load().isNotEmpty()
        if (pairedNow) {
            root.addView(text(tr("A phone is already paired. Only one phone can be paired at a time: revoke it to pair another one.", "Ya hay un teléfono emparejado. Solo puede haber uno a la vez: revócalo para emparejar otro."), small = true))
        } else {
            root.addView(text(tr("1. Start the server with the Start button of the main screen.\n2. Press \"Pair a phone\" and show the QR code.\n3. On the other phone choose \"Remote client\" and scan it.",
                "1. Inicia el servidor con el botón Iniciar de la pantalla principal.\n2. Pulsa «Emparejar un teléfono» y muestra el código QR.\n3. En el otro teléfono elige «Cliente remoto» y escanéalo."), small = true))
            root.addView(button(tr("Pair a phone", "Emparejar un teléfono")) { showPairing() })
        }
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
        root.addView(text(tr("Changes apply the next time the server starts.", "Los cambios se aplican la próxima vez que se inicie el servidor."), small = true))
    }

    /** Shows the QR code (and the same code as text, for pasting) for the other phone. Valid 5 minutes, works once. */
    private fun showPairing() {
        val code = NetworkHost.current?.pairingCode()
        if (code == null) { Toast.makeText(this, tr("Start the server first", "Inicia antes el servidor"), Toast.LENGTH_SHORT).show(); return }
        val image = android.widget.ImageView(this).apply {
            setImageBitmap(Qr.bitmap(code)); adjustViewBounds = true; setBackgroundColor(android.graphics.Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0)
            addView(text(tr("Valid 5 minutes and works once. On the other phone choose \"Remote client\" and scan this code. Show it only to that phone.",
                "Vale 5 minutos y se usa una sola vez. En el otro teléfono elige «Cliente remoto» y escanea este código. Enséñalo solo a ese teléfono."), small = true))
            addView(image)
        }
        codeDialog = MaterialAlertDialogBuilder(this).setTitle(tr("Pair a phone", "Emparejar un teléfono")).setView(body)
            .setPositiveButton(tr("Copy as text", "Copiar como texto")) { _, _ -> copy("LATAS code", code) }
            .setNegativeButton(tr("Close", "Cerrar"), null).show()
        // The QR holds the one-time secret: screenshots and screen recordings must not capture it.
        codeDialog?.window?.setFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE, android.view.WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun renderRemote() {
        root.addView(text(tr("Remote client", "Cliente remoto"), bold = true))
        root.addView(text(tr("This phone is only the chat screen: the model runs on the other phone (the host). Everything between the two phones is encrypted.",
            "Este teléfono es solo la pantalla del chat: el modelo funciona en el otro teléfono (el anfitrión). Todo lo que va entre los dos teléfonos está cifrado."), small = true))
        val rh = store.remoteHost
        root.addView(securityCardRemote(rh))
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
        fun pairWith(raw: String) {
            if (pairing) return
            val code = PairingCode.parse(raw)
            if (code == null) {
                pairMessage = tr("That is not a valid code (it must come from the host phone, on your private network).", "Ese código no es válido (debe venir del teléfono anfitrión, en tu red privada).")
                Toast.makeText(this, pairMessage, Toast.LENGTH_LONG).show(); return
            }
            pairing = true
            pairMessage = tr("Pairing… the host phone will ask you to accept this phone (keep its \"Network\" screen open).", "Emparejando… el teléfono anfitrión te pedirá aceptar este teléfono (mantén abierta su pantalla «Red»).")
            lifecycleScope.launch {
                val msg = withContext(Dispatchers.IO) {
                    try {
                        // The host waits up to 60 s for its owner to accept: wait longer than that.
                        val client = AppClient(code.host, code.port, NetIdentity.clientContext(NetIdentity.certificate(emptyList(), 3650), code.hostFingerprint))
                        val model = client.pair(code.secret, android.os.Build.MODEL ?: "phone")
                        store.remoteHost = NetStore.RemoteHost(code.host, code.port, code.hostFingerprint, model); store.remoteAfter = 0; store.remoteEpoch = 0
                        null
                    } catch (e: Exception) { "${e.javaClass.simpleName}${e.message?.let { m -> ": $m" } ?: ""} (${code.host}:${code.port})" }
                }
                pairing = false
                pairMessage = if (msg == null) null else tr("Could not pair: $msg. Check that both phones are on the same network and that the code is fresh.", "No se pudo emparejar: $msg. Comprueba que los dos teléfonos están en la misma red y que el código es reciente.")
                if (msg != null) Toast.makeText(this@NetworkActivity, pairMessage, Toast.LENGTH_LONG).show()
                render()
            }
        }
        scanned?.let { scanned = null; pairWith(it) }
        pairMessage?.let { root.addView(text(it, bold = true)) }
        root.addView(text(tr("Pair with the host phone: on the host choose \"Phone host\", start it and press \"Pair a phone\". Then scan its QR code here.",
            "Emparejar con el teléfono anfitrión: en el anfitrión elige «Anfitrión de teléfono», inícialo y pulsa «Emparejar un teléfono». Después escanea aquí su código QR."), small = true))
        root.addView(button(tr("Scan the QR code", "Escanear el código QR")) { scan.launch(Intent(this, QrScanActivity::class.java)) })
        root.addView(text(tr("No camera? Paste the code of the host phone instead:", "¿Sin cámara? Pega en su lugar el código del teléfono anfitrión:"), small = true))
        val et = EditText(this).apply { hint = "latas://pair?…"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; minLines = 2 }
        root.addView(et)
        root.addView(button(tr("Pair", "Emparejar")) { pairWith(et.text.toString()); render() })
    }
}
