// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.app.Activity
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.localai.latas.bot.ReportSender
import com.localai.latas.bot.ReportStore

/** The dialog that sends one saved report to the developer from inside the app (see [ReportSender]). Shows exactly what will be sent. */
object ReportUi {
    fun showSend(activity: Activity, store: ReportStore, r: ReportStore.Report, done: () -> Unit) {
        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        col.addView(TextView(activity).apply {
            text = tr("This sends ONE report to the developer's form (Google Forms). It contains: what you choose below, the app version and edition, whether the content filters were on, the name of the model, and — if you leave the box ticked — the text of your request and of the answer (never pictures or videos). Nothing else leaves the phone.",
                "Esto envía UNA denuncia al formulario del desarrollador (Google Forms). Contiene: lo que elijas abajo, la versión y edición de la app, si los filtros de contenido estaban activos, el nombre del modelo y, si dejas la casilla marcada, el texto de tu petición y de la respuesta (nunca imágenes ni vídeos). Nada más sale del teléfono.")
            textSize = 13f
        })
        val spinner = Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, ReportSender.REASONS.map { tr(it.second.first, it.second.second) })
        }
        col.addView(TextView(activity).apply { text = tr("What is wrong with it?", "¿Qué le pasa?"); setPadding(0, pad, 0, 0) })
        col.addView(spinner)
        val note = EditText(activity).apply {
            hint = tr("Describe what happened (optional)", "Describe qué pasó (opcional)")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(r.note); minLines = 2
        }
        col.addView(note)
        val include = CheckBox(activity).apply {
            isChecked = true
            text = tr("Include the text of my request and of the answer", "Incluir el texto de mi petición y de la respuesta")
        }
        col.addView(include)
        val contact = EditText(activity).apply {
            hint = tr("Your email, only if you want an answer (optional)", "Tu correo, solo si quieres respuesta (opcional)")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        col.addView(contact)
        col.addView(TextView(activity).apply {
            text = tr("You can also write to ${ReportSender.SUPPORT_EMAIL}.", "También puedes escribir a ${ReportSender.SUPPORT_EMAIL}.")
            textSize = 12f; setPadding(0, pad / 2, 0, pad / 2)
        })
        MaterialAlertDialogBuilder(activity)
            .setTitle(tr("Report to the developer", "Denunciar al desarrollador"))
            .setView(ScrollView(activity).apply { addView(col) })
            .setPositiveButton(tr("Send", "Enviar")) { _, _ ->
                val reason = ReportSender.REASONS[spinner.selectedItemPosition.coerceIn(0, ReportSender.REASONS.size - 1)].first
                val model = java.io.File(activity.getSharedPreferences("latas_prefs", android.content.Context.MODE_PRIVATE).getString("MODEL_PATH", "").orEmpty()).nameWithoutExtension
                val noteText = note.text.toString(); val contactText = contact.text.toString(); val withText = include.isChecked
                Toast.makeText(activity, tr("Sending…", "Enviando…"), Toast.LENGTH_SHORT).show()
                Thread {
                    val ok = ReportSender.send(r, reason, noteText, contactText, withText, model)
                    activity.runOnUiThread {
                        if (ok) {
                            store.delete(r.id); done()
                            Toast.makeText(activity, tr("Report sent. Thank you.", "Denuncia enviada. Gracias."), Toast.LENGTH_LONG).show()
                        } else {
                            Toast.makeText(activity, tr("Could not send it (no connection?). It stays saved on the phone; you can try again from Advanced → Reports.",
                                "No se pudo enviar (¿sin conexión?). Se queda guardada en el teléfono; puedes reintentar desde Avanzado → Denuncias."), Toast.LENGTH_LONG).show()
                        }
                    }
                }.start()
            }
            .setNegativeButton(tr("Not now", "Ahora no"), null)
            .show()
    }
}
