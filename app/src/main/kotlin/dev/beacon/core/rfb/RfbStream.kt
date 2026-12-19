package dev.beacon.core.rfb

/**
 * B17 RFB byte accumulator — the Kotlin counterpart of noVNC's recv queue
 * (`rQwait`/`rQshift8/16/32/Bytes`, sock.js). The whole protocol here is
 * BIG-ENDIAN on the wire (novnc rQshift16/32 read MSB first).
 *
 * Resume semantics mirror novnc exactly: a handler calls [need] before
 * reading; when it returns false the handler bails out WITHOUT consuming
 * what it already parsed, and the next [append] re-invokes the handler which
 * continues from its own state (stateful decoders keep partial-rect state —
 * this is what makes byte-split frames and split UTF-8 equivalent torture
 * cases pass, the same contract as the SSE frame scanner).
 */
internal class RfbStream {

    private var buf = ByteArray(0)
    private var pos = 0

    /** Appends a WS binary frame; compacts consumed bytes first. */
    fun append(bytes: ByteArray) {
        if (pos > 0) {
            buf = buf.copyOfRange(pos, buf.size)
            pos = 0
        }
        if (bytes.isEmpty()) return
        buf += bytes
    }

    fun available(): Int = buf.size - pos

    /** True when at least [n] unconsumed bytes are buffered — the INVERSE of
     *  novnc's rQwait (which is true while waiting); callers write
     *  `if (!stream.need(n)) return false`. */
    fun need(n: Int): Boolean = available() >= n

    fun u8(): Int {
        val v = buf[pos].toInt() and 0xFF
        pos++
        return v
    }

    fun u16(): Int {
        val v = (buf[pos].toInt() and 0xFF shl 8) or (buf[pos + 1].toInt() and 0xFF)
        pos += 2
        return v
    }

    fun u32(): Int {
        val v = (buf[pos].toInt() and 0xFF shl 24) or
                (buf[pos + 1].toInt() and 0xFF shl 16) or
                (buf[pos + 2].toInt() and 0xFF shl 8) or
                (buf[pos + 3].toInt() and 0xFF)
        pos += 4
        return v
    }

    /** Signed 32-bit (ServerCutText length may be negative). */
    fun i32(): Int = u32()

    /** Consumes and copies [n] bytes. */
    fun take(n: Int): ByteArray {
        val out = buf.copyOfRange(pos, pos + n)
        pos += n
        return out
    }

    /** Copies every unconsumed byte WITHOUT consuming (novnc rQpeekBytes). */
    fun peekAll(): ByteArray = buf.copyOfRange(pos, buf.size)

    /** Reads byte at [offset] ahead of the read position WITHOUT consuming. */
    fun peekByteAt(offset: Int): Int {
        val v = buf[pos + offset].toInt() and 0xFF
        return v
    }

    /** Un-consumes the last [n] bytes (novnc rQwait goback). */
    fun rewind(n: Int) {
        pos -= n
    }

    fun skip(n: Int) {
        pos += n
    }

    companion object {
        /** First index >= [from] whose byte is 0xFF, else -1 (JPEG scan scan). */
        fun indexOfMarker(bytes: ByteArray, from: Int): Int {
            for (i in from until bytes.size) {
                if (bytes[i] == 0xFF.toByte()) return i
            }
            return -1
        }
    }
}