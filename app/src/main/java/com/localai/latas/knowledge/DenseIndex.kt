// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.knowledge

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The meaning search: one unit-length vector per piece, kept as 8-bit numbers (a library of 100 000 pieces takes about 77 MB with 768 values),
 * compared with a question's vector by a dot product. No Android in this file, so it can be tested on a PC.
 *
 * Stored form of a vector (database column `embedding`): `[FORMAT][scale: float32 little endian][dim × int8]`. [FORMAT] names the model and
 * the layout; a vector with another format or length is ignored (the piece counts as not yet embedded), so a change of model never mixes
 * two kinds of vectors.
 */
class DenseIndex private constructor(
    val dim: Int,
    private val ids: LongArray,
    private val scales: FloatArray,
    private val data: ByteArray
) {
    val size: Int get() = ids.size

    /**
     * The [k] pieces most similar to [q] (unit length, [dim] values) with a similarity of at least [minSim], best first, as (piece id, similarity).
     * [accept] filters by piece id (a topic).
     */
    fun top(q: FloatArray, k: Int, minSim: Float, accept: (Long) -> Boolean = { true }): List<Pair<Long, Float>> {
        if (q.size != dim || size == 0) return emptyList()
        // Small selection by a bounded sorted list: k is ~30 and the library has thousands of pieces.
        val bestId = LongArray(k); val bestSim = FloatArray(k) { Float.NEGATIVE_INFINITY }
        var worst = Float.NEGATIVE_INFINITY
        for (i in 0 until size) {
            var dot = 0f
            val base = i * dim
            for (j in 0 until dim) dot += data[base + j] * q[j]
            val sim = dot * scales[i]
            if (sim < minSim || sim <= worst || !accept(ids[i])) continue
            var p = k - 1
            while (p > 0 && bestSim[p - 1] < sim) { bestSim[p] = bestSim[p - 1]; bestId[p] = bestId[p - 1]; p-- }
            bestSim[p] = sim; bestId[p] = ids[i]
            worst = bestSim[k - 1]
        }
        return (0 until k).filter { bestSim[it] != Float.NEGATIVE_INFINITY }.map { bestId[it] to bestSim[it] }
    }

    class Builder(private val dim: Int) {
        private val ids = ArrayList<Long>()
        private val scales = ArrayList<Float>()
        private val chunks = ArrayList<ByteArray>()
        /** Adds the stored vector [blob] of piece [id]; false (and nothing added) if it is not of the current format. */
        fun add(id: Long, blob: ByteArray?): Boolean {
            if (blob == null || blob.size != 5 + dim || blob[0] != FORMAT) return false
            ids.add(id)
            scales.add(ByteBuffer.wrap(blob, 1, 4).order(ByteOrder.LITTLE_ENDIAN).float)
            chunks.add(blob)
            return true
        }
        fun build(): DenseIndex {
            val data = ByteArray(ids.size * dim)
            chunks.forEachIndexed { i, b -> System.arraycopy(b, 5, data, i * dim, dim) }
            return DenseIndex(dim, ids.toLongArray(), scales.toFloatArray(), data)
        }
    }

    companion object {
        /** Format 1: EmbeddingGemma 2 (768 values), int8 with one scale per vector. */
        const val FORMAT: Byte = 1

        /** The stored form of the unit-length [v]. */
        fun encode(v: FloatArray): ByteArray {
            var max = 0f
            for (x in v) { val a = Math.abs(x); if (a > max) max = a }
            val scale = if (max > 0f) max / 127f else 1f
            val out = ByteArray(5 + v.size)
            out[0] = FORMAT
            ByteBuffer.wrap(out, 1, 4).order(ByteOrder.LITTLE_ENDIAN).putFloat(scale)
            for (i in v.indices) out[5 + i] = Math.round(v[i] / scale).coerceIn(-127, 127).toByte()
            return out
        }
    }
}
