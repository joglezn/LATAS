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

fun main(args: Array<String>) {
    if (args.isNotEmpty()) { val idx = build(args[0]=="p"); for (h in idx.search(args[1], 10, 20000, "", null, Bm25Index.COVERAGE_PRIORITY)) println("p${h.page} score=${"%.2f".format(h.score)} cov=${"%.2f".format(h.coverage)} ${h.text.take(400).replace("\n"," ")}"); return }
    for (precise in listOf(false, true)) {
        val idx = build(precise)
        val tag = if (precise) "precise" else "standard"
        for (q in listOf("Cual es la presion recomendada de neumaticos ktm duke 125", "presión de los neumáticos de la KTM 125 Duke", "que presion de neumaticos lleva la ktm duke 125 con acompañante")) {
            val hits = idx.search(q, 3, 3000, "", null, Bm25Index.COVERAGE_PRIORITY)
            check("[$tag] '$q' finds the pressure table: ${hits.map { it.page }}", hits.any { it.text.contains("2,2 bar") })
        }
        // Questions that are not about the manual must still find nothing.
        for (q in listOf("cual es la capital de francia", "como se hace una tortilla de patatas", "ktm duke 125 precio de lanzamiento en 2030")) {
            val hits = idx.search(q, 3, 3000, "", null, Bm25Index.COVERAGE_PRIORITY)
            check("[$tag] '$q' finds nothing useful: ${hits.map { it.page }}", hits.none { it.text.contains("2,2 bar") })
        }
    }
    println(if (failed == 0) "ALL OK" else "$failed FAILED")
    if (failed > 0) System.exit(1)
}
