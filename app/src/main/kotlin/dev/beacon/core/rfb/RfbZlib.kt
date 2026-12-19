package dev.beacon.core.rfb

import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * B17 inflate/deflate for the Zlib (6), ZRLE (16), Tight (7) encodings and
 * the extended clipboard. novnc wraps pako ([Inflator] in novnc's
 * core/inflator.js: setInput replaces the input buffer while the zlib state
 * PERSISTS across calls; inflate(expected) fills exactly [expected] bytes or
 * throws "Incomplete zlib block"; reset() re-inits expecting a fresh zlib
 * header). [RfbInflater] below is the faithful counterpart — the Zlib/ZRLE/
 * Tight decoders keep one stream alive across rects (the server compresses a
 * continuous deflate stream and only resets it via the Tight ctl bits).
 *
 * The wire format per rfbproto is a ZLIB stream (2-byte header + adler32).
 * One-shot consumers additionally tolerate bare DEFLATE (some upstreams send
 * it); the persistent streams match novnc exactly and stay zlib-wrapped.
 */
internal object RfbZlib {

    /**
     * Inflates [data] to exactly [expected] bytes, tolerating a raw-DEFLATE
     * stream when the zlib-wrapped attempt fails (one-shot use only).
     */
    fun inflate(data: ByteArray, expected: Int): ByteArray {
        if (expected == 0) return ByteArray(0)
        val zlib = tryInflate(data, expected, nowrap = false)
        if (zlib != null) return zlib
        val raw = tryInflate(data, expected, nowrap = true)
            ?: error("zlib stream produced $expected bytes but stream ended early")
        return raw
    }

    private fun tryInflate(data: ByteArray, expected: Int, nowrap: Boolean): ByteArray? {
        return try {
            val inflater = Inflater(nowrap)
            inflater.setInput(data)
            val out = ByteArray(expected)
            var total = 0
            while (total < expected) {
                val n = inflater.inflate(out, total, expected - total)
                if (n == 0) return null // stream ended before producing [expected]
                total += n
            }
            inflater.end()
            out
        } catch (_: Exception) {
            null
        }
    }

    /** Zlib-deflates [data] (zlib-wrapped, matching novnc's pako.deflate). */
    fun deflate(data: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(data)
        deflater.finish()
        val buffer = ByteArray(256)
        val out = java.io.ByteArrayOutputStream()
        while (!deflater.finished()) {
            val n = deflater.deflate(buffer)
            if (n > 0) out.write(buffer, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }
}

/**
 * Persistent zlib stream — the Kotlin counterpart of novnc's
 * core/inflator.js Inflate class. [setInput] replaces the input buffer but
 * the decompression state persists (continuous deflate streams across
 * rects); [inflate] must produce exactly [expected] bytes or throws;
 * [reset] re-initializes expecting a fresh zlib header (Tight stream reset).
 */
internal class RfbInflater {
    private val inflater = Inflater()

    fun setInput(data: ByteArray?) {
        if (data == null) {
            inflater.setInput(EMPTY, 0, 0)
        } else {
            inflater.setInput(data, 0, data.size)
        }
    }

    fun inflate(expected: Int): ByteArray {
        if (expected == 0) return ByteArray(0)
        val out = ByteArray(expected)
        var total = 0
        while (total < expected) {
            val n = inflater.inflate(out, total, expected - total)
            if (n == 0) throw IllegalStateException("Incomplete zlib block")
            total += n
        }
        return out
    }

    fun reset() {
        inflater.reset()
    }

    fun end() {
        inflater.end()
    }

    companion object {
        private val EMPTY = ByteArray(0)
    }
}