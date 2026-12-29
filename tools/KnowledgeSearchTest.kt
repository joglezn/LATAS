// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
// Runs the knowledge search (Tokenizer, Chunker, Bm25) on a PC: tools/test_knowledge.sh
import com.localai.latas.knowledge.*

private var failed = 0
private fun check(name: String, ok: Boolean) { println((if (ok) "ok   " else "FAIL ") + name); if (!ok) failed++ }

// Pages of the KTM 125 Duke manual (shortened): the cover names the model, the answer is on page 177, which never repeats the model name.
private fun ktmPages(): List<String> {
    val pages = ArrayList<String>()
    pages.add("MANUAL DE INSTRUCCIONES 2020\n125 Duke\nN.° art. 3214118es\n\nESTIMADO CLIENTE DE KTM:\nEn primer lugar, permítanos felicitarle por su decisión de adquirir una motocicleta KTM. Ahora es propietario de un vehículo moderno y deportivo que, con el debido cuidado, le producirá satisfacción durante mucho tiempo.\n\nEste documento es válido para los siguientes modelos:\n125 Duke EU (F4003T1, F4003T2)\n125 Duke B.D. EU (F4003T3, F4003T4)")
    pages.add("ÍNDICE\n14 RUEDAS, NEUMÁTICOS ... 161\n14.6 Comprobar el estado de los neumáticos ... 174\n14.7 Comprobar la presión de los neumáticos ... 176\n22.6 Neumáticos ... 245")
    for (i in 3..130) pages.add("$i Información sobre el mantenimiento de la motocicleta número $i. Revise el aceite del motor, la cadena de transmisión y los frenos según el programa de servicio. Cambie el filtro de aceite y limpie el tamiz de aceite. Pares de apriete del chasis y del motor en tornillos M6 y M8. Líquido refrigerante y batería de 12 V.")
    pages.add("13 EQUIPO DE FRENOS\nAdvertencia\nPeligro de accidente Las modificaciones en el vehículo afectan al funcionamiento del ABS.\n– Utilice únicamente neumáticos/ruedas homologados y recomendados por KTM con el índice de velocidad correspondiente.\n– Respete la presión de los neumáticos prescrita.\n– Asegúrese de que el mantenimiento y las reparaciones se realicen correctamente. (Su taller especializado autorizado KTM estará encantado de ayudarle.)")
    for (i in 132..173) pages.add("$i Trabajo de mantenimiento del chasis y de las ruedas número $i. Desmontar la rueda, comprobar el rodamiento y montar la tuerca del eje con el par de apriete prescrito. Cadena, corona y piñón.")
    pages.add("14.6 Comprobar el estado de los neumáticos\nAdvertencia\nPeligro de accidente El uso de neumáticos/ruedas que no se hayan autorizado o recomendado afecta al comportamiento durante la conducción.\n– Utilizar únicamente neumáticos/ruedas homologados y recomendados por KTM con el índice de velocidad correspondiente.\nProfundidad mínima del perfil ≥ 2 mm. KTM recomienda sustituir los neumáticos como muy tarde cada 5 años.")
    pages.add("14.7 Comprobar la presión de los neumáticos\nInformación\nSi se circula con una presión de los neumáticos insuficiente, se produce un desgaste anormal y se recalientan los neumáticos.\nUna presión de los neumáticos correcta garantiza un confort óptimo y la vida útil máxima de los neumáticos.\n\n– Comprobar la presión de los neumáticos siempre con los neumáticos fríos.\nPresión de los neumáticos con conductor solo\nDelante 2,0 bar (29 psi)\nDetrás 2,0 bar (29 psi)\nPresión de los neumáticos con acompañante/carga útil completa\nDelante 2,0 bar (29 psi)\nDetrás 2,2 bar (32 psi)")
    for (i in 178..260) pages.add("$i Sistema eléctrico, refrigeración, motor y datos técnicos número $i. Fusibles, faro, batería y cantidades de llenado de aceite del motor y líquido refrigerante.")
    return pages
}

private fun build(precise: Boolean): InMemoryIndex {
    val chunks = Chunker.chunk(ktmPages(), precise).map { p ->
        val t = Tokenizer.terms(p.text)
        SearchChunk(1, "20_3214118_es_OM.pdf", "", p.page, p.text, (if (precise) t + Tokenizer.bigrams(t) else t).joinToString(" "))
    }
    // A second, unrelated document, so the question has something to compete with.
    val other = Chunker.chunk(listOf("Manual de la bomba de agua. La válvula de seguridad se abre a 3 bar. Presión máxima de trabajo 6 bar. Sustituya la junta cada año."), precise).map { p ->
        SearchChunk(2, "bomba.pdf", "", p.page, p.text, Tokenizer.terms(p.text).joinToString(" "))
    }
    return InMemoryIndex(chunks + other)
}

private fun washerPages(): List<String> {
    val washer = ArrayList<String>()
    washer.add("Manual de instrucciones\nLavadora Bosch WAG28\nSerie 6, carga frontal. Lea este manual antes de usar el aparato.")
    for (i in 2..39) washer.add("$i Instrucciones de seguridad, instalación y limpieza del filtro de la bomba. No use el aparato con el cable dañado. Limpie el cajón del detergente cada mes y deje la puerta abierta tras el lavado.")
    washer.add("Programas\nEco 40-60: temperatura 40 °C o 60 °C, carga 8 kg, consumo de agua 49 litros, duración 3 h 30 min.\nAlgodón: consumo de agua 62 litros, duración 2 h 10 min.\nRápido 15 min: consumo de agua 28 litros.")
    for (i in 41..60) washer.add("$i Averías frecuentes: la lavadora no centrifuga, el agua no se vacía, error E18. Revise la manguera de desagüe y el filtro.")
    return washer
}

private fun leasePages(): List<String> {
    val lease = ArrayList<String>()
    lease.add("CONTRATO DE ARRENDAMIENTO DE VIVIENDA\nentre don Luis Pérez y doña Ana García\nEn Madrid, a 1 de marzo de 2024.")
    for (i in 2..5) lease.add("$i Cláusula $i. El arrendatario cuidará la vivienda con la diligencia debida, no realizará obras sin permiso y permitirá las visitas de revisión. Los gastos de comunidad corresponden al propietario.")
    lease.add("Cláusula sexta. Fianza. A la firma el arrendatario entregará dos mensualidades de renta en concepto de fianza, que serán devueltas al término del contrato si la vivienda está en buen estado.")
    for (i in 7..12) lease.add("$i Cláusula $i. Duración de cinco años, prórroga anual y resolución por impago. Jurisdicción de los tribunales de Madrid.")
    return lease
}

/** Other kinds of documents: the question names the subject (a product, a contract), the page with the answer does not. */
private fun otherDocs(precise: Boolean): InMemoryIndex {
    fun doc(id: Long, name: String, pages: List<String>) = Chunker.chunk(pages, precise).map { p ->
        val t = Tokenizer.terms(p.text)
        SearchChunk(id, name, "", p.page, p.text, (if (precise) t + Tokenizer.bigrams(t) else t).joinToString(" "))
    }
    val washer = washerPages()
    val lease = leasePages()
    return InMemoryIndex(doc(10, "manual_lavadora.pdf", washer) + doc(11, "contrato.pdf", lease) + doc(12, "otro.pdf", listOf("Receta de lentejas. Cocer 40 minutos con agua y sal. Añadir chorizo y laurel.")))
}

private fun withSynonyms(idx: InMemoryIndex, syn: Synonyms, q: String, limit: Int, maxChars: Int): List<Hit> =
    idx.search(q, limit, maxChars, "", null, Bm25Index.COVERAGE_PRIORITY, Bm25Index.minTerms, if (System.getenv("NOSYN") != null) "" else syn.expand(q, known = idx::hasTerm))


/**
 * Recall on paraphrased questions over real articles: tools/rag_eval (questions.tsv + fetch_corpus.py).
 * A question counts as found when one of the returned pieces contains its gold phrase.
 */
private fun ragEval(corpusDir: String, questionsFile: String, dumpFile: String?, chunksFile: String? = null) {
    val syn = Synonyms.load(android.content.Context())
    val files = java.io.File(corpusDir).listFiles { f -> f.name.endsWith(".txt") }!!.sortedBy { it.name }
    val questions = java.io.File(questionsFile).readLines().filter { it.isNotBlank() }.map { it.split("\t") }
    for (precise in listOf(false, true)) {
        val chunks = ArrayList<SearchChunk>()
        files.forEachIndexed { i, f ->
            // Pseudo-pages of about 3000 characters, cut at paragraph ends, like the pages of a PDF.
            val pages = ArrayList<String>(); val cur = StringBuilder()
            for (para in f.readText().split("\n")) {
                if (cur.length + para.length > 3000 && cur.isNotEmpty()) { pages.add(cur.toString()); cur.setLength(0) }
                cur.append(para).append('\n')
            }
            if (cur.isNotBlank()) pages.add(cur.toString())
            for (p in Chunker.chunk(pages, precise)) {
                val t = Tokenizer.terms(p.text)
                chunks.add(SearchChunk((i + 1).toLong(), f.name, "", p.page, p.text, (if (precise) t + Tokenizer.bigrams(t) else t).joinToString(" ")))
            }
        }
        val idx = InMemoryIndex(chunks)
        println("[${if (precise) "precise" else "standard"}] ${files.size} documents, ${chunks.size} pieces, ${questions.size} questions")
        val line = StringBuilder("  recall:")
        for ((limit, chars) in listOf(2 to 1200, 3 to 2400, 5 to 4500)) {
            var found = 0; var answered = 0
            for (q in questions) { val h = withSynonyms(idx, syn, q[1], limit, chars); if (h.isNotEmpty()) answered++; if (h.any { it.text.contains(q[2]) }) found++ }
            line.append("  limit $limit/$chars chars: found $found/${questions.size}, returned something for $answered")
        }
        println(line)
        if (chunksFile != null && !precise) {
            // Every piece of the index as one JSON string per line, for tools/rag_eval/dense.py (embeddings of the whole index).
            java.io.File(chunksFile).printWriter(Charsets.UTF_8).use { w ->
                for (c in chunks) w.println("[" + "\"" + c.docName.replace("\"", "") + "\",\"" + c.text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "").replace("\t", " ") + "\"]")
            }
        }
        if (dumpFile != null && !precise) {
            // Top 30 pieces per question with the same gates as the app, for the embeddings prototype (tools/rag_eval/rerank.py).
            fun js(x: String) = "\"" + x.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "").replace("\t", " ") + "\""
            val out = java.io.File(dumpFile).printWriter(Charsets.UTF_8)
            for (q in questions) {
                val hits = idx.search(q[1], 30, 1_000_000, "", null, Bm25Index.COVERAGE_PRIORITY, Bm25Index.minTerms, syn.expand(q[1], known = idx::hasTerm))
                out.println("{\"q\":${js(q[1])},\"gold\":${js(q[2])},\"c\":[" + hits.joinToString(",") { js(it.text) } + "]}")
            }
            out.close()
            // What the app's own search (its normal gates) returns for each question.
            val real = java.io.File("$dumpFile.real").printWriter(Charsets.UTF_8)
            for (q in questions) {
                val hits = withSynonyms(idx, syn, q[1], 3, 2400)
                real.println("{\"q\":${js(q[1])},\"hits\":[" + hits.joinToString(",") { "[${js(it.docName)},${it.page},${js("%.2f".format(it.coverage))},${js(it.text.take(160))}]" } + "]}")
            }
            real.close()
        }
    }
}

fun main(args: Array<String>) {
    if (args.isNotEmpty() && args[0] == "writesyn") {
        // The documents of the other tests as text files (the KTM manual, a washing machine manual, a lease), to put next to the articles.
        java.io.File(args[1], "syn_ktm_manual.txt").writeText(ktmPages().joinToString("\n"))
        java.io.File(args[1], "syn_lavadora_bosch.txt").writeText(washerPages().joinToString("\n"))
        java.io.File(args[1], "syn_contrato.txt").writeText(leasePages().joinToString("\n"))
        return
    }
    if (args.isNotEmpty() && args[0] == "rag") { ragEval(args[1], args[2], args.getOrNull(3), args.getOrNull(4)); return }
    if (args.isNotEmpty() && args[0] == "syn") {
        val syn = Synonyms.load(android.content.Context())
        println("synonyms of the question: " + syn.expand("Cual es la presion recomendada de neumaticos ktm duke 125"))
        for (precise in listOf(false, true)) {
            val idx = build(precise)
            for (q in listOf("Cual es la presion recomendada de neumaticos ktm duke 125", "presión de los neumáticos de la KTM 125 Duke")) {
                for (limit in listOf(2, 3, 5)) {
                    val hits = withSynonyms(idx, syn, q, limit, 3000)
                    println("[${if (precise) "precise" else "standard"}] limit $limit '$q' -> ${hits.map { it.page }} table=${hits.any { it.text.contains("2,2 bar") }}")
                }
            }
        }
        return
    }
    if (args.isNotEmpty()) { val idx = build(args[0]=="p"); for (h in idx.search(args[1], 8, 40000, "", null, Bm25Index.COVERAGE_PRIORITY)) println("p${h.page} score=${"%.2f".format(h.score)} cov=${"%.2f".format(h.coverage)} ${h.text.take(400).replace("\n"," ")}"); return }
    for (precise in listOf(false, true)) {
        val idx = build(precise)
        val tag = if (precise) "precise" else "standard"
        for (q in listOf("Cual es la presion recomendada de neumaticos ktm duke 125", "presión de los neumáticos de la KTM 125 Duke", "que presion de neumaticos lleva la ktm duke 125 con acompañante")) {
            // Limit 8, not 3: here a warning that repeats "recomendados por KTM" still outscores the table (the question says "recomendada", the manual
            // says "prescrita"); with the words that name the manual no longer required in the page, the table is among the first eight instead of missing.
            val hits = idx.search(q, 8, 12000, "", null, Bm25Index.COVERAGE_PRIORITY)
            check("[$tag] '$q' finds the pressure table: ${hits.map { it.page }}", hits.any { it.text.contains("2,2 bar") })
        }
        // Questions that are not about the manual must still find nothing.
        for (q in listOf("cual es la capital de francia", "como se hace una tortilla de patatas", "ktm duke 125 precio de lanzamiento en 2030")) {
            val hits = idx.search(q, 3, 3000, "", null, Bm25Index.COVERAGE_PRIORITY)
            check("[$tag] '$q' finds nothing useful: ${hits.map { it.page }}", hits.none { it.text.contains("2,2 bar") })
        }
    }
    for (precise in listOf(false, true)) {
        val idx = otherDocs(precise)
        val tag = if (precise) "precise" else "standard"
        for ((q, expect) in listOf(
            "cuanta agua gasta la lavadora bosch wag28 en el programa eco" to "49 litros",
            "consumo de agua de la bosch wag28 programa eco 40-60" to "49 litros",
            "cual es la fianza del contrato de luis perez y ana garcia" to "dos mensualidades",
            "fianza del contrato perez garcia de arrendamiento" to "dos mensualidades")) {
            val hits = idx.search(q, 3, 3000, "", null, Bm25Index.COVERAGE_PRIORITY)
            check("[$tag] '$q' finds '$expect': ${hits.map { it.docName + " p" + it.page }}", hits.any { it.text.contains(expect) })
        }
        for (q in listOf("como cambiar una rueda pinchada de un coche", "bosch wag28 precio en tiendas")) {
            val hits = idx.search(q, 3, 3000, "", null, Bm25Index.COVERAGE_PRIORITY)
            check("[$tag] '$q' finds nothing from the answers: ${hits.map { it.docName + " p" + it.page }}", hits.none { it.text.contains("49 litros") || it.text.contains("dos mensualidades") })
        }
    }
    // Text against citation: figures and quotations the answer shows must be in the pieces it was given.
    run {
        val h = listOf(Hit("contrato.pdf", 1, "La fianza es de dos mensualidades (1.200 euros). El plazo es de 12 meses; la renta sube un 2,5 % al año. \"El arrendatario avisará con treinta días de antelación\".", 1.0, 1, 7))
        check("grounding: a right answer has nothing unsupported", SourceFooter.unsupported(h, "La fianza son 1200 euros y el plazo de 12 meses. La renta sube 2,5%.").isEmpty())
        check("grounding: an invented figure is flagged", SourceFooter.unsupported(h, "La fianza son 3000 euros.") == listOf("3000"))
        check("grounding: a verbatim quote passes", SourceFooter.unsupported(h, "Dice: «El arrendatario avisará con treinta días de antelación».").isEmpty())
        check("grounding: an altered quote is flagged", SourceFooter.unsupported(h, "Dice: \"El arrendatario avisará con sesenta días de antelación\".").size == 1)
        check("grounding: small numbers and no pieces are ignored", SourceFooter.unsupported(h, "Hay 3 pasos.").isEmpty() && SourceFooter.unsupported(emptyList(), "99999").isEmpty())
        check("grounding: the footer carries the warning", SourceFooter.build(h, "La fianza son 3000 euros.").contains("3000"))
        check("grounding: no warning for a supported answer", !SourceFooter.build(h, "El plazo es de 12 meses.").contains("⚠️"))
    }
    println(if (failed == 0) "ALL OK" else "$failed FAILED")
    if (failed > 0) System.exit(1)
}
