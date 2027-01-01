// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
//
// Test of the meaning search on a PC (no Android): the stored form of a vector, the dot-product search and the fusion with BM25.
// Run: tools/test_dense.sh

import com.localai.latas.knowledge.Bm25Index
import com.localai.latas.knowledge.DenseIndex
import kotlin.math.sqrt

private var failures = 0
private fun check(ok: Boolean, what: String) { if (!ok) { failures++; println("FAIL: $what") } else println("ok:   $what") }

private fun unit(rnd: java.util.Random, dim: Int): FloatArray {
    val v = FloatArray(dim) { rnd.nextGaussian().toFloat() }
    val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
    for (i in v.indices) v[i] /= n
    return v
}

fun main() {
    val dim = 768
    val rnd = java.util.Random(7)
    val vecs = List(400) { unit(rnd, dim) }
    val b = DenseIndex.Builder(dim)
    vecs.forEachIndexed { i, v -> b.add(100L + i, DenseIndex.encode(v)) }
    check(!b.add(999L, null), "a missing vector is refused")
    check(!b.add(999L, ByteArray(5 + dim)), "a vector of another format (first byte 0) is refused")
    check(!b.add(999L, ByteArray(10) { 1 }), "a vector of another length is refused")
    val dense = b.build()
    check(dense.size == 400, "400 vectors kept")

    // A question close to piece 123 (its vector plus a little noise) must find it first, with a similarity close to the exact one.
    val q = unit(rnd, dim).let { n -> FloatArray(dim) { vecs[23][it] * 0.9f + n[it] * 0.1f } }
    val qn = sqrt(q.sumOf { (it * it).toDouble() }).toFloat(); for (i in q.indices) q[i] /= qn
    val exact = vecs.mapIndexed { i, v -> (100L + i) to v.indices.sumOf { (v[it] * q[it]).toDouble() }.toFloat() }.sortedByDescending { it.second }
    val got = dense.top(q, 5, 0f)
    check(got.first().first == exact.first().first, "nearest piece is the exact nearest (${got.first().first})")
    check(Math.abs(got.first().second - exact.first().second) < 0.02f, "similarity within 0.02 of the exact one (${got.first().second} vs ${exact.first().second})")
    check(got.map { it.first }.toSet().intersect(exact.take(5).map { it.first }.toSet()).size >= 4, "at least 4 of the exact top 5")
    check(got.zipWithNext().all { (a, c) -> a.second >= c.second }, "best first")
    check(dense.top(q, 5, 0.999f).isEmpty(), "nothing above 0.999")
    check(dense.top(q, 5, 0f) { it != got.first().first }.none { it.first == got.first().first }, "a filter removes a piece (topic)")

    // Fusion: BM25 likes piece 1 (words), meaning likes piece 2 (no common word) and piece 3 is only liked by meaning.
    val ix = Bm25Index.Builder()
    ix.addDoc(1L, "manual.txt", ""); ix.addDoc(2L, "otro.txt", "")
    ix.addChunk(1L, 1, 11L, 60, "bomba presion valvula alivio seguridad")
    ix.addChunk(1L, 2, 12L, 60, "motor aceite filtro cambio mantenimiento")
    ix.addChunk(2L, 1, 21L, 60, "cocina receta harina horno pan")
    val bm = ix.build()
    val ranked = bm.search("valvula de seguridad de la bomba", 5, 10_000, minCoverage = 0.25)
    check(ranked.isNotEmpty() && ranked.first().chunkId == 11L, "BM25 finds the piece with the words")
    val fusedA = bm.fuse(ranked, listOf(12L to 0.8f, 21L to 0.75f), 3, 10_000)
    check(fusedA.map { it.chunkId }.toSet() == setOf(11L, 12L, 21L), "fusion keeps pieces only the meaning search found (${fusedA.map { it.chunkId }})")
    val fusedB = bm.fuse(ranked, listOf(11L to 0.9f, 12L to 0.8f), 3, 10_000)
    check(fusedB.first().chunkId == 11L, "a piece both searches like goes first")
    val fusedC = bm.fuse(emptyList(), listOf(21L to 0.8f), 3, 10_000)
    check(fusedC.size == 1 && fusedC[0].chunkId == 21L, "with no word match the meaning match alone is returned")
    val fusedD = bm.fuse(ranked, listOf(12L to 0.8f, 21L to 0.75f), 1, 10_000)
    check(fusedD.size == 1, "the limit of pieces is respected")
    val fusedE = bm.fuse(emptyList(), listOf(11L to 0.8f, 12L to 0.79f, 21L to 0.78f), 3, 100)
    check(fusedE.size == 1, "the character budget is respected (60 + 60 > 100: only the first fits)")
    check(bm.indexOfChunk(21L) == 2 && bm.indexOfChunk(5L) == -1, "piece position by id")
    check(bm.inTopic(0, null) && !bm.inTopic(0, "x"), "topic filter")
    println(if (failures == 0) "ALL OK" else "$failures FAILED")
    if (failures > 0) System.exit(1)
}
