// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import com.localai.latas.tr

/**
 * The options of /img, /video and /videop as snippets to copy: each option is a `<code>` piece (in Telegram a tap copies it; in the app's chat a tap
 * puts it in the message box) and the templates are `<pre>` blocks. Sent right after the bare command (no text), so the options are in view when you need them.
 */
object OptionSnippets {
    fun img(): String = PlayText.clean(rawImg())
    private fun rawImg(): String = tr(
        """⚙️ <b>Options of /img</b> (tap one to copy it, then add it at the end of your command)
<code>--n 4</code> variants (1-10)
<code>--seed 42</code> repeat a picture
<code>--steps 6</code> sampling steps
<code>--refine x3</code> extra improvement passes (NPU)
<code>--vary</code> random angle, light, weather
<code>--x4</code> 2048 px, sent as a file
<code>--noup</code> no upscaling
<code>--free</code> without the default rules
<code>--cfg 1.5</code> guidance (CPU/GPU models)
<code>--size 768</code> size (CPU/GPU models)
<code>--gpu</code> or <code>--cpu</code> where to draw
<code>--sched ays</code> or <code>--sched uniform</code> (NPU XL)
<code>--nocache</code> (Z-Image)

📷 <b>With a photo</b> (put the command in the caption)
<code>--strength 0.6</code> how far it may depart from the photo (0.1-1)
<code>--face keep</code> or <code>--face free</code> (NPU models)
<code>--keep car</code> keep that, redraw the rest (<code>--keep main</code>: the main thing in the photo)
<code>--only body</code> change only that
<code>--raw</code> (with --keep) no colour match or shadow
<code>--scale 0.6</code> (with --keep) size of the object (0.2-1.5)
<code>--at right near</code> (with --keep) where its feet go: left, center, right, far, near, or <code>--at 0.3,0.8</code>
<code>--flip</code> (with --keep) mirror the object
<code>--view front</code> (with --keep, experimental) draw the object again from the front: front, back, left, right, 3/4, top
<code>--as "white police SUV"</code> (with --view) what the object is
<code>--ghost</code> (with --keep, experimental) blurred silhouette of the object in the start picture, so the scene forms around it
<code>--judge</code> (with --keep, experimental) the vision model says if the object is too big or small and the bot rescales it
<code>--noblend</code> (with --keep) skip the second pass that settles the object (faster); <code>--blend 0.3</code> sets its strength
Names for keep/only: person, face, hair, head, skin, body, clothes, car, bus, bicycle, motorbike, boat, aeroplane, train, cat, dog, horse, cow, sheep, bird, bottle, chair, sofa, table, plant, tv, main (or subject). Join with +.

📋 <b>Templates</b> (tap to copy)
<pre>/img red fox in the snow, 85mm photo | blurry, deformed --n 2 --seed 42</pre>
<pre>/img a red car on a mountain road at sunset --keep car --strength 0.75</pre>
<pre>/img snowy mountain road at sunset --keep main --scale 0.6 --at right near</pre>
<pre>/img snowy mountain road at sunset --keep main --view front --as "white police SUV"</pre>
<pre>/img muscular athletic body --only body --strength 0.6</pre>""",
        """⚙️ <b>Opciones de /img</b> (toca una para copiarla y añádela al final de tu orden)
<code>--n 4</code> variantes (1-10)
<code>--seed 42</code> repetir una imagen
<code>--steps 6</code> pasos de muestreo
<code>--refine x3</code> pasadas extra de mejora (NPU)
<code>--vary</code> ángulo, luz y clima al azar
<code>--x4</code> 2048 px, se envía como archivo
<code>--noup</code> sin ampliar
<code>--free</code> sin las reglas por defecto
<code>--cfg 1.5</code> guía (modelos CPU/GPU)
<code>--size 768</code> tamaño (modelos CPU/GPU)
<code>--gpu</code> o <code>--cpu</code> dónde dibujar
<code>--sched ays</code> o <code>--sched uniform</code> (NPU XL)
<code>--nocache</code> (Z-Image)

📷 <b>Con una foto</b> (pon la orden en el pie)
<code>--strength 0.6</code> cuánto puede alejarse de la foto (0.1-1)
<code>--face keep</code> o <code>--face free</code> (modelos NPU)
<code>--keep coche</code> conserva eso, redibuja el resto (<code>--keep principal</code>: lo principal de la foto; también <code>--conservar</code> y <code>--solo</code>)
<code>--only cuerpo</code> cambia solo eso
<code>--raw</code> (con --keep) sin ajuste de color ni sombra
<code>--scale 0.6</code> (con --keep) tamaño del objeto (0.2-1.5)
<code>--at derecha cerca</code> (con --keep) dónde van sus pies: izquierda, centro, derecha, lejos, cerca, o <code>--at 0.3,0.8</code>
<code>--flip</code> (con --keep) voltea el objeto
<code>--view frente</code> (con --keep, experimental) dibuja el objeto de nuevo de frente: frente, atrás, izquierda, derecha, 3/4, arriba
<code>--as "SUV de policía blanco"</code> (con --view) qué es el objeto
<code>--ghost</code> (con --keep, experimental) silueta borrosa del objeto en la imagen de partida, para que la escena se forme alrededor
<code>--judge</code> (con --keep, experimental) el modelo de visión dice si el objeto es grande o pequeño y el bot lo reescala
<code>--noblend</code> (con --keep) omite la segunda pasada que asienta el objeto (más rápido); <code>--blend 0.3</code> fija su fuerza
Nombres para keep/only: persona, cara, pelo, cabeza, piel, cuerpo, ropa, coche, autobús, bicicleta, moto, barco, avión, tren, gato, perro, caballo, vaca, oveja, pájaro, botella, silla, sofá, mesa, planta, tv, principal (o sujeto). Une con +.

📋 <b>Plantillas</b> (toca para copiar)
<pre>/img zorro rojo en la nieve, foto 85mm | borroso, deforme --n 2 --seed 42</pre>
<pre>/img un coche rojo en una carretera de montaña al atardecer --keep coche --strength 0.75</pre>
<pre>/img carretera de montaña con nieve al atardecer --keep principal --scale 0.6 --at derecha cerca</pre>
<pre>/img carretera de montaña con nieve al atardecer --keep principal --view frente --as "SUV de policía blanco"</pre>
<pre>/img cuerpo musculoso y atlético --only cuerpo --strength 0.6</pre>"""
    )

    fun video(): String = PlayText.clean(rawVideo())
    private fun rawVideo(): String = tr(
        """⚙️ <b>Options of /video</b> (tap one to copy it)
<code>--sec 6</code> seconds (2-10, default 4)
<code>--fps 3</code> pictures per second (1-4, default 2)
<code>--strength 0.4</code> how much each picture changes from the previous one (0.2-0.9, default 0.55)
With a photo and /video in the caption, the photo is the first frame.

📋 <b>Template</b> (tap to copy)
<pre>/video a boat sailing towards a storm --sec 6 --fps 2 --strength 0.55</pre>""",
        """⚙️ <b>Opciones de /video</b> (toca una para copiarla)
<code>--sec 6</code> segundos (2-10, por defecto 4)
<code>--fps 3</code> imágenes por segundo (1-4, por defecto 2)
<code>--strength 0.4</code> cuánto cambia cada imagen respecto a la anterior (0.2-0.9, por defecto 0.55)
Con una foto y /video en el pie, la foto es el primer fotograma.

📋 <b>Plantilla</b> (toca para copiar)
<pre>/video un barco que navega hacia una tormenta --sec 6 --fps 2 --strength 0.55</pre>"""
    )

    fun videop(): String = PlayText.clean(rawVideop())
    private fun rawVideop(): String = tr(
        """⚙️ <b>Options of /videop</b> (tap one to copy it)
<code>--slides 8</code> number of slides (2-12; without it the model decides, 4-10)
<code>--sec 6</code> seconds per slide (4-15; without it, as long as the text takes to read)
<code>--base</code> (with a photo, non-NPU models) the photo is the starting point of every picture

📋 <b>Templates</b> (tap to copy)
<pre>/videop how a volcano works --slides 6 --sec 8</pre>
Your own slides (the text model does not invent anything):
<pre>/videop --sec 6
GENERAL_TITLE: Coffee
VISUAL_STYLE: flat illustration, warm colors
SLIDE 1
TITLE: Origin
TEXT: Coffee was born in Ethiopia.
IMAGE: coffee plant, green hills, sunrise
SLIDE 2
TITLE: ...
TEXT: ...
IMAGE: ...</pre>""",
        """⚙️ <b>Opciones de /videop</b> (toca una para copiarla)
<code>--slides 8</code> número de diapositivas (2-12; sin esto lo decide el modelo, 4-10)
<code>--sec 6</code> segundos por diapositiva (4-15; sin esto, lo que tarda en leerse el texto)
<code>--base</code> (con foto, modelos no NPU) la foto es el punto de partida de todas las imágenes

📋 <b>Plantillas</b> (toca para copiar)
<pre>/videop cómo funciona un volcán --slides 6 --sec 8</pre>
Con tus propias diapositivas (el modelo de texto no inventa nada):
<pre>/videop --sec 6
TITULO_GENERAL: El café
ESTILO_VISUAL: flat illustration, warm colors
DIAPOSITIVA 1
TITULO: Origen
TEXTO: El café nació en Etiopía.
IMAGEN: coffee plant, green hills, sunrise
DIAPOSITIVA 2
TITULO: ...
TEXTO: ...
IMAGEN: ...</pre>"""
    )
}
