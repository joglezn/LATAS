// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File

/**
 * Turns slide frames into an H.264 MP4 (no audio). A presentation does not need motion: each slide is held
 * for [secPerSlide] seconds at a low frame rate, with a short cross-fade between slides, so the encoder has
 * almost nothing to do and the file is small (a few hundred kB per slide).
 */
object VideoEncoder {
    private const val FPS = 10
    private const val FADE_FRAMES = 5   // half a second

    /** Encodes [frames], slide i held [secPerSlide][i] seconds (all [SlideRenderer.WIDTH] x [SlideRenderer.HEIGHT]) into [out]. [onProgress] gets 0..1. */
    fun encode(frames: List<Bitmap>, secPerSlide: List<Int>, out: File, onProgress: (Float) -> Unit = {}) {
        require(frames.isNotEmpty() && secPerSlide.size == frames.size) { "no frames" }
        val totalFrames = secPerSlide.sumOf { it * FPS }
        encodeCore(SlideRenderer.WIDTH, SlideRenderer.HEIGHT, out, totalFrames, frames.last(), onProgress) { hold, fade ->
            for ((i, slide) in frames.withIndex()) {
                val next = frames.getOrNull(i + 1)
                val holdFrames = secPerSlide[i] * FPS - if (next != null) FADE_FRAMES else 0
                repeat(holdFrames) { hold(slide) }
                if (next != null) for (f in 1..FADE_FRAMES) fade(slide, next, 255 * f / (FADE_FRAMES + 1))
            }
        }
    }

    /**
     * Encodes a clip made of [frames] (all the same size) generated at [genFps] pictures per second: each picture is
     * cross-faded into the next so that the clip plays at 10 frames per second instead of stepping, and the last
     * picture is held for one interval.
     */
    fun encodeClip(frames: List<Bitmap>, genFps: Int, out: File, onProgress: (Float) -> Unit = {}) {
        require(frames.isNotEmpty() && genFps in 1..FPS) { "no frames" }
        val perPicture = Math.round(FPS.toDouble() / genFps).toInt().coerceAtLeast(1)   // output frames per generated picture
        val w = frames[0].width and 1.inv()
        val h = frames[0].height and 1.inv()
        encodeCore(w, h, out, frames.size * perPicture, frames.last(), onProgress) { hold, fade ->
            for ((i, pic) in frames.withIndex()) {
                val next = frames.getOrNull(i + 1)
                if (next == null) { repeat(perPicture) { hold(pic) }; break }
                hold(pic)
                for (f in 1 until perPicture) fade(pic, next, 255 * f / perPicture)
            }
        }
    }

    /** The encoder and the muxer; [feed] pushes the frames in order with `hold(picture)` and `fade(from, to, alpha 0-255)`. */
    private fun encodeCore(
        w: Int, h: Int, out: File, totalFrames: Int, last: Bitmap, onProgress: (Float) -> Unit,
        feed: (hold: (Bitmap) -> Unit, fade: (Bitmap, Bitmap, Int) -> Unit) -> Unit
    ) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        out.delete()
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var muxer: MediaMuxer? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var track = -1
            val info = MediaCodec.BufferInfo()

            /** Writes whatever the encoder has ready; returns true at the end of the stream. */
            fun drain(waitUs: Long): Boolean {
                while (true) {
                    val idx = codec.dequeueOutputBuffer(info, waitUs)
                    when {
                        idx == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            track = muxer!!.addTrack(codec.outputFormat)
                            muxer!!.start()
                        }
                        idx >= 0 -> {
                            val buf = codec.getOutputBuffer(idx)
                            if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && track >= 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                muxer!!.writeSampleData(track, buf, info)
                            }
                            codec.releaseOutputBuffer(idx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true
                        }
                    }
                }
            }

            var frameNo = 0
            val blend = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val blendCanvas = Canvas(blend)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            var yuvOf: Bitmap? = null
            val yuv = Yuv(w, h)

            fun submit(bmp: Bitmap, key: Bitmap?, endOfStream: Boolean) {
                // A held slide is converted once, not for each of its frames.
                if (key == null || key !== yuvOf) { yuv.fill(bmp); yuvOf = key }  // key == null: a blend, never reused
                var inIdx: Int
                while (true) {
                    inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) break
                    drain(0)
                }
                val image = codec.getInputImage(inIdx) ?: throw IllegalStateException("el codificador no da imagen de entrada")
                yuv.copyTo(image)
                val pts = frameNo * 1_000_000L / FPS
                codec.queueInputBuffer(inIdx, 0, w * h * 3 / 2, pts, if (endOfStream) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                frameNo++
                drain(0)
                onProgress(frameNo.toFloat() / (totalFrames + 1))
            }

            feed(
                { pic -> submit(pic, pic, endOfStream = false) },
                { from, to, alpha ->
                    blendCanvas.drawBitmap(from, null, android.graphics.Rect(0, 0, w, h), null)
                    paint.alpha = alpha
                    blendCanvas.drawBitmap(to, null, android.graphics.Rect(0, 0, w, h), paint)
                    submit(blend, null, endOfStream = false)
                }
            )
            // The last frame again, flagged as the end of the stream.
            submit(last, last, endOfStream = true)
            while (!drain(10_000)) { /* wait for the end of the stream */ }
            blend.recycle()
        } finally {
            try { codec.stop() } catch (_: Throwable) {}
            codec.release()
            try { muxer?.stop() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
        }
    }

    /** One frame as planar Y, U, V (4:2:0), kept so it can be copied into the encoder's buffers many times. */
    private class Yuv(val w: Int, val h: Int) {
        val y = ByteArray(w * h)
        val u = ByteArray(w * h / 4)
        val v = ByteArray(w * h / 4)

        fun fill(bmp: Bitmap) {
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            for (j in 0 until h) for (i in 0 until w) {
                val p = px[j * w + i]
                val r = (p shr 16) and 0xff; val g = (p shr 8) and 0xff; val b = p and 0xff
                y[j * w + i] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
            }
            for (j in 0 until h / 2) for (i in 0 until w / 2) {
                var r = 0; var g = 0; var b = 0
                for (dj in 0..1) for (di in 0..1) {
                    val p = px[(2 * j + dj) * w + 2 * i + di]
                    r += (p shr 16) and 0xff; g += (p shr 8) and 0xff; b += p and 0xff
                }
                r = r shr 2; g = g shr 2; b = b shr 2
                u[j * (w / 2) + i] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()
                v[j * (w / 2) + i] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()
            }
        }

        /** Copies into [image] honouring each plane's row and pixel strides (devices differ: planar or semi-planar). */
        fun copyTo(image: Image) {
            val planes = image.planes
            copyPlane(planes[0], y, w, h)
            copyPlane(planes[1], u, w / 2, h / 2)
            copyPlane(planes[2], v, w / 2, h / 2)
        }

        private fun copyPlane(plane: Image.Plane, src: ByteArray, pw: Int, ph: Int) {
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixStride = plane.pixelStride
            for (row in 0 until ph) {
                val start = row * rowStride
                if (pixStride == 1) {
                    buf.position(start)
                    buf.put(src, row * pw, pw)
                } else {
                    for (col in 0 until pw) buf.put(start + col * pixStride, src[row * pw + col])
                }
            }
        }
    }
}
