package dev.beacon.core.rfb

/**
 * B17 rect decoders — faithful Kotlin ports of novnc's decoder files.
 *
 * CONTRACT (mirrors novnc exactly): [decodeRect] returns false when the byte
 * stream ran short; the decoder keeps its partial state and the next
 * [RfbStream.append] re-invokes it, which resumes where it left off. Stateful
 * streams (Tight zlibs, ZRLE, Zlib) persist across rects; hextile keeps
 * last-background/foreground; JPEG caches quant/huffman tables across rects.
 *
 * Wire colors are 4-byte [r,g,b,x] (little-endian pixel format requested by
 * RfbClient.pixelFormat); displays receive [r,g,b,a] with alpha forced to 255
 * unless a cursor/mask says otherwise.
 */
internal interface RfbRectDecoder {
    /** Returns true when the rect is fully decoded, false when more bytes are needed. */
    fun decodeRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay, depth: Int,
    ): Boolean
}

/** novnc decoders/raw.js — per-line resume; depth 8 expands 2-bit-per-channel. */
internal class RawRectDecoder : RfbRectDecoder {
    private var lines = 0

    override fun decodeRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay, depth: Int,
    ): Boolean {
        if (width == 0 || height == 0) return true

        if (lines == 0) lines = height

        val pixelSize = if (depth == 8) 1 else 4
        val bytesPerLine = width * pixelSize

        while (lines > 0) {
            if (!stream.need(bytesPerLine)) return false

            val curY = y + (height - lines)
            val data = stream.take(bytesPerLine)

            if (depth == 8) {
                val converted = ByteArray(width * 4)
                for (i in 0 until width) {
                    val v = data[i].toInt() and 0xFF
                    // ((v >> n) & 0x3) * 255 / 3 == (v >> n) & 3 * 85 exactly
                    converted[i * 4] = (((v shr 0) and 3) * 85).toByte()
                    converted[i * 4 + 1] = (((v shr 2) and 3) * 85).toByte()
                    converted[i * 4 + 2] = (((v shr 4) and 3) * 85).toByte()
                    converted[i * 4 + 3] = 255.toByte()
                }
                // fall through: blit the converted line below
                for (i in 0 until width) converted[i * 4 + 3] = 255.toByte()
                display.blitImage(x, curY, width, 1, converted, 0)
                lines--
                continue
            }

            // Make sure the image is fully opaque
            for (i in 0 until width) data[i * 4 + 3] = 255.toByte()
            display.blitImage(x, curY, width, 1, data, 0)
            lines--
        }

        return true
    }
}

/** novnc decoders/copyrect.js — deltas are read FIRST, then skipped when empty. */
internal class CopyRectRectDecoder : RfbRectDecoder {
    override fun decodeRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay, depth: Int,
    ): Boolean {
        if (!stream.need(4)) return false

        val deltaX = stream.u16()
        val deltaY = stream.u16()

        if (width == 0 || height == 0) return true

        display.copyImage(deltaX, deltaY, x, y, width, height)
        return true
    }
}

/** novnc decoders/rre.js — background fill then subrects; count persists. */
internal class RreRectDecoder : RfbRectDecoder {
    private var subrects = 0

    override fun decodeRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay, depth: Int,
    ): Boolean {
        if (subrects == 0) {
            if (!stream.need(4 + 4)) return false

            subrects = stream.u32()

            val color = stream.take(4) // Background
            display.fillRect(x, y, width, height, RfbColors.opaque4(color, 0))
        }

        while (subrects > 0) {
            if (!stream.need(4 + 8)) return false

            val color = stream.take(4)
            val sx = stream.u16()
            val sy = stream.u16()
            val sw = stream.u16()
            val sh = stream.u16()
            display.fillRect(x + sx, y + sy, sw, sh, RfbColors.opaque4(color, 0))

            subrects--
        }

        return true
    }
}

/**
 * novnc decoders/hextile.js — 16x16 tiles; last-background/foreground persist
 * across rects; subencoding 0 (blank) fills with the last background UNLESS
 * the previous tile was RAW (ignored).
 */
internal class HextileRectDecoder : RfbRectDecoder {
    private var tiles = 0
    private var tilesX = 0
    private var totalTiles = 0
    private var lastSubencoding = 0

    private var background = ByteArray(4)
    private var foreground = ByteArray(4)

    private val tileBuffer = ByteArray(16 * 16 * 4)

    override fun decodeRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay, depth: Int,
    ): Boolean {
        if (tiles == 0) {
            tilesX = (width + 15) / 16
            val tilesY = (height + 15) / 16
            totalTiles = tilesX * tilesY
            tiles = totalTiles
        }

        while (tiles > 0) {
            var bytes = 1

            if (!stream.need(bytes)) return false

            val subencoding = stream.peekByteAt(0)
            if (subencoding > 30) { // Raw
                throw IllegalStateException(
                    "Illegal hextile subencoding (subencoding: $subencoding)")
            }

            val currTile = totalTiles - tiles
            val tileX = currTile % tilesX
            val tileY = currTile / tilesX
            val tx = x + tileX * 16
            val ty = y + tileY * 16
            val tw = minOf(16, (x + width) - tx)
            val th = minOf(16, (y + height) - ty)

            // Figure out how much we are expecting
            if (subencoding and 0x01 != 0) { // Raw
                bytes += tw * th * 4
            } else {
                if (subencoding and 0x02 != 0) { // Background
                    bytes += 4
                }
                if (subencoding and 0x04 != 0) { // Foreground
                    bytes += 4
                }
                if (subencoding and 0x08 != 0) { // AnySubrects
                    bytes++ // Since we aren't shifting it off

                    if (!stream.need(bytes)) return false

                    val subrects = stream.peekByteAt(bytes - 1)
                    if (subencoding and 0x10 != 0) { // SubrectsColoured
                        bytes += subrects * (4 + 2)
                    } else {
                        bytes += subrects * 2
                    }
                }
            }

            if (!stream.need(bytes)) return false

            // We know the encoding and have a whole tile
            stream.u8()
            if (subencoding == 0) {
                if (lastSubencoding and 0x01 != 0) {
                    // Weird: ignore blanks are RAW
                } else {
                    display.fillRect(tx, ty, tw, th, RfbColors.opaque4(background, 0))
                }
            } else if (subencoding and 0x01 != 0) { // Raw
                val pixels = tw * th
                val data = stream.take(pixels * 4)
                // Make sure the image is fully opaque
                for (i in 0 until pixels) data[i * 4 + 3] = 255.toByte()
                display.blitImage(tx, ty, tw, th, data, 0)
            } else {
                if (subencoding and 0x02 != 0) { // Background
                    background = stream.take(4)
                }
                if (subencoding and 0x04 != 0) { // Foreground
                    foreground = stream.take(4)
                }

                startTile(tx, ty, tw, th, background)
                if (subencoding and 0x08 != 0) { // AnySubrects
                    val subrects = stream.u8()

                    for (s in 0 until subrects) {
                        val color = if (subencoding and 0x10 != 0) { // SubrectsColoured
                            stream.take(4)
                        } else {
                            foreground
                        }
                        val xy = stream.u8()
                        val sx = (xy shr 4)
                        val sy = (xy and 0x0f)

                        val wh = stream.u8()
                        val sw = (wh shr 4) + 1
                        val sh = (wh and 0x0f) + 1

                        subTile(sx, sy, sw, sh, color)
                    }
                }
                finishTile(display)
            }
            lastSubencoding = subencoding
            tiles--
        }

        return true
    }

    private fun startTile(x: Int, y: Int, width: Int, height: Int, color: ByteArray) {
        tileX = x
        tileY = y
        tileW = width
        tileH = height

        val red = color[0].toInt() and 0xFF
        val green = color[1].toInt() and 0xFF
        val blue = color[2].toInt() and 0xFF

        for (i in tileBuffer.indices step 4) {
            tileBuffer[i] = red.toByte()
            tileBuffer[i + 1] = green.toByte()
            tileBuffer[i + 2] = blue.toByte()
            tileBuffer[i + 3] = 255.toByte()
        }
    }

    private fun subTile(x: Int, y: Int, w: Int, h: Int, color: ByteArray) {
        val red = color[0].toInt() and 0xFF
        val green = color[1].toInt() and 0xFF
        val blue = color[2].toInt() and 0xFF
        val xend = x + w
        val yend = y + h

        for (j in y until yend) {
            for (i in x until xend) {
                val p = (i + (j * tileW)) * 4
                tileBuffer[p] = red.toByte()
                tileBuffer[p + 1] = green.toByte()
                tileBuffer[p + 2] = blue.toByte()
                tileBuffer[p + 3] = 255.toByte()
            }
        }
    }

    private fun finishTile(display: RfbDisplay) {
        display.blitImage(tileX, tileY, tileW, tileH, tileBuffer, 0)
    }

    private var tileX = 0
    private var tileY = 0
    private var tileW = 0
    private var tileH = 0
}

/** novnc decoders/zlib.js — persistent zlib stream; length persists. */
internal class ZlibRectDecoder : RfbRectDecoder {
    private val zlib = RfbInflater()
    private var length = 0

    override fun decodeRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay, depth: Int,
    ): Boolean {
        if (width == 0 || height == 0) return true

        if (length == 0) {
            if (!stream.need(4)) return false
            length = stream.u32()
        }

        if (!stream.need(length)) return false

        val compressed = stream.take(length)
        length = 0

        zlib.setInput(compressed)
        val data = zlib.inflate(width * height * 4)
        zlib.setInput(null)

        // Make sure the image is fully opaque
        for (i in 0 until width * height) data[i * 4 + 3] = 255.toByte()

        display.blitImage(x, y, width, height, data, 0)
        return true
    }
}

/**
 * novnc decoders/tight.js — open so TightPNG can override the PNG/basic
 * branches exactly like novnc's class hierarchy. Streams persist across rects
 * (4 zlib streams reset via ctl bits 0-3).
 */
internal open class TightRectDecoder : RfbRectDecoder {
    private var ctl: Int? = null
    private var filter: Int? = null
    private var numColors = 0
    private val palette = ByteArray(1024) // 256 * 4 (max palette * max bpp)
    private var len = 0

    private val zlibs = Array(4) { RfbInflater() }

    override fun decodeRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay, depth: Int,
    ): Boolean {
        if (ctl == null) {
            if (!stream.need(1)) return false

            var raw = stream.u8()

            // Reset streams if the server requests it
            for (i in 0 until 4) {
                if ((raw shr i) and 1 != 0) {
                    zlibs[i].reset()
                }
            }

            // Figure out filter
            ctl = raw shr 4
        }

        val c = ctl!!
        val ret: Boolean

        if (c == 0x08) {
            ret = fillRect(x, y, width, height, stream, display)
        } else if (c == 0x09) {
            ret = jpegRect(x, y, width, height, stream, display)
        } else if (c == 0x0A) {
            ret = pngRect(x, y, width, height, stream, display)
        } else if ((c and 0x08) == 0) {
            ret = basicRect(c, x, y, width, height, stream, display)
        } else {
            throw IllegalStateException("Illegal tight compression received (ctl: $c)")
        }

        if (ret) {
            ctl = null
        }

        return ret
    }

    protected open fun fillRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay,
    ): Boolean {
        if (!stream.need(3)) return false

        val pixel = stream.take(3)
        display.fillRect(x, y, width, height, RfbColors.argb3(pixel, 0))
        return true
    }

    protected open fun jpegRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay,
    ): Boolean {
        val data = readData(stream) ?: return false
        display.imageRect(x, y, width, height, "image/jpeg", data)
        return true
    }

    protected open fun pngRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay,
    ): Boolean {
        throw IllegalStateException("PNG received in standard Tight rect")
    }

    protected open fun basicRect(
        ctl: Int, x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay,
    ): Boolean {
        if (filter == null) {
            if (ctl and 0x4 != 0) {
                if (!stream.need(1)) return false
                filter = stream.u8()
            } else {
                // Implicit CopyFilter
                filter = 0
            }
        }

        val streamId = ctl and 0x3
        val ret: Boolean

        when (filter) {
            0 -> ret = copyFilter(streamId, x, y, width, height, stream, display)
            1 -> ret = paletteFilter(streamId, x, y, width, height, stream, display)
            2 -> ret = gradientFilter(streamId, x, y, width, height, stream, display)
            else -> throw IllegalStateException("Illegal tight filter received (filter: $filter)")
        }

        if (ret) {
            filter = null
        }

        return ret
    }

    private fun copyFilter(
        streamId: Int, x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay,
    ): Boolean {
        val uncompressedSize = width * height * 3

        val data = inflateOrInline(streamId, uncompressedSize, width, height, stream)
            ?: return false

        val rgbx = ByteArray(width * height * 4)
        for (i in rgbx.indices step 4) {
            val j = i / 4 * 3
            rgbx[i] = data[j]
            rgbx[i + 1] = data[j + 1]
            rgbx[i + 2] = data[j + 2]
            rgbx[i + 3] = 255.toByte() // Alpha
        }

        display.blitImage(x, y, width, height, rgbx, 0)
        return true
    }

    private fun paletteFilter(
        streamId: Int, x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay,
    ): Boolean {
        if (numColors == 0) {
            if (!stream.need(1)) return false

            val colors = stream.peekByteAt(0) + 1
            val paletteSize = colors * 3

            if (!stream.need(1 + paletteSize)) return false

            numColors = colors
            stream.skip(1)
            System.arraycopy(stream.take(paletteSize), 0, palette, 0, paletteSize)
        }

        val bpp = if (numColors <= 2) 1 else 8
        val rowSize = (width * bpp + 7) / 8
        val uncompressedSize = rowSize * height

        val data = inflateOrInline(streamId, uncompressedSize, width, height, stream)
            ?: return false

        // Convert indexed (palette based) image data to RGB
        if (numColors == 2) {
            monoRect(x, y, width, height, data, display)
        } else {
            paletteToRgb(x, y, width, height, data, display)
        }

        numColors = 0
        return true
    }

    /** Shared tail of copy/palette/gradient: inline when <12 bytes else readData+zlib. */
    private fun inflateOrInline(
        streamId: Int, uncompressedSize: Int, width: Int, height: Int,
        stream: RfbStream,
    ): ByteArray? {
        if (uncompressedSize == 0) return ByteArray(0)

        if (uncompressedSize < 12) {
            if (!stream.need(uncompressedSize)) return null
            return stream.take(uncompressedSize)
        }

        val data = readData(stream) ?: return null

        val zlib = zlibs[streamId]
        zlib.setInput(data)
        val inflated = zlib.inflate(uncompressedSize)
        zlib.setInput(null)
        return inflated
    }

    private fun monoRect(
        x: Int, y: Int, width: Int, height: Int,
        data: ByteArray, display: RfbDisplay,
    ) {
        // Convert indexed (palette based) image data to RGB
        val dest = ByteArray(width * height * 4)
        val w = (width + 7) / 8
        val w1 = width / 8

        for (row in 0 until height) {
            for (col in 0 until w1) {
                for (b in 7 downTo 0) {
                    val dp = (row * width + col * 8 + 7 - b) * 4
                    val sp = ((data[row * w + col].toInt() shr b) and 1) * 3
                    dest[dp] = palette[sp]
                    dest[dp + 1] = palette[sp + 1]
                    dest[dp + 2] = palette[sp + 2]
                    dest[dp + 3] = 255.toByte()
                }
            }

            for (b in 7 downTo 8 - width % 8) {
                val dp = (row * width + w1 * 8 + 7 - b) * 4
                val sp = ((data[row * w + w1].toInt() shr b) and 1) * 3
                dest[dp] = palette[sp]
                dest[dp + 1] = palette[sp + 1]
                dest[dp + 2] = palette[sp + 2]
                dest[dp + 3] = 255.toByte()
            }
        }

        display.blitImage(x, y, width, height, dest, 0)
    }

    private fun paletteToRgb(
        x: Int, y: Int, width: Int, height: Int,
        data: ByteArray, display: RfbDisplay,
    ) {
        // Convert indexed (palette based) image data to RGB
        val dest = ByteArray(width * height * 4)
        for (i in dest.indices step 4) {
            val sp = (data[i / 4].toInt() and 0xFF) * 3
            dest[i] = palette[sp]
            dest[i + 1] = palette[sp + 1]
            dest[i + 2] = palette[sp + 2]
            dest[i + 3] = 255.toByte()
        }

        display.blitImage(x, y, width, height, dest, 0)
    }

    private fun gradientFilter(
        streamId: Int, x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay,
    ): Boolean {
        // assume the TPIXEL is 3 bytes long
        val uncompressedSize = width * height * 3

        val data = inflateOrInline(streamId, uncompressedSize, width, height, stream)
            ?: return false

        val rgbx = ByteArray(4 * width * height)

        var rgbxIndex = 0
        var dataIndex = 0
        val left = ByteArray(3)
        for (col in 0 until width) {
            for (c in 0 until 3) {
                val prediction = left[c].toInt() and 0xFF
                val value = (data[dataIndex++].toInt() and 0xFF) + prediction
                rgbx[rgbxIndex++] = value.toByte()
                left[c] = value.toByte()
            }
            rgbx[rgbxIndex++] = 255.toByte()
        }

        var upperIndex = 0
        val upper = ByteArray(3)
        val upperleft = ByteArray(3)
        for (row in 1 until height) {
            left.fill(0)
            upperleft.fill(0)
            for (col in 0 until width) {
                for (c in 0 until 3) {
                    upper[c] = rgbx[upperIndex++]
                    var prediction = (left[c].toInt() and 0xFF) +
                            (upper[c].toInt() and 0xFF) -
                            (upperleft[c].toInt() and 0xFF)
                    if (prediction < 0) {
                        prediction = 0
                    } else if (prediction > 255) {
                        prediction = 255
                    }
                    val value = (data[dataIndex++].toInt() and 0xFF) + prediction
                    rgbx[rgbxIndex++] = value.toByte()
                    upperleft[c] = upper[c]
                    left[c] = value.toByte()
                }
                rgbx[rgbxIndex++] = 255.toByte()
                upperIndex++
            }
        }

        display.blitImage(x, y, width, height, rgbx, 0)
        return true
    }

    /** novnc _readData — 3-byte varint length then payload; len persists. */
    protected fun readData(stream: RfbStream): ByteArray? {
        if (len == 0) {
            if (!stream.need(3)) return null

            var byte = stream.u8()
            len = byte and 0x7f
            if (byte and 0x80 != 0) {
                byte = stream.u8()
                len = len or ((byte and 0x7f) shl 7)
                if (byte and 0x80 != 0) {
                    byte = stream.u8()
                    len = len or (byte shl 14)
                }
            }
        }

        if (!stream.need(len)) return null

        val data = stream.take(len)
        len = 0
        return data
    }
}

/** novnc decoders/tightpng.js — PNG rect via readData; basic rect illegal. */
internal class TightPngRectDecoder : TightRectDecoder() {
    override fun pngRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay,
    ): Boolean {
        val data = readData(stream) ?: return false
        display.imageRect(x, y, width, height, "image/png", data)
        return true
    }

    override fun basicRect(
        ctl: Int, x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay,
    ): Boolean {
        throw IllegalStateException("BasicCompression received in TightPNG rect")
    }
}

/**
 * novnc decoders/zrle.js — 64x64 tiles over one persistent zlib stream.
 * Subencodings: 0 raw, 1 solid, 2-16 palette, 128 RLE, 130-255 RLE palette.
 */
internal class ZrleRectDecoder : RfbRectDecoder {
    private var length = 0
    private val inflator = RfbInflater()

    private val pixelBuffer = ByteArray(64 * 64 * 4)
    private val tileBuffer = ByteArray(64 * 64 * 4)

    override fun decodeRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay, depth: Int,
    ): Boolean {
        if (length == 0) {
            if (!stream.need(4)) return false
            length = stream.u32()
        }
        if (!stream.need(length)) return false

        val compressed = stream.take(length)
        inflator.setInput(compressed)

        var ty = y
        while (ty < y + height) {
            val th = minOf(64, y + height - ty)

            var tx = x
            while (tx < x + width) {
                val tw = minOf(64, x + width - tx)

                val tileSize = tw * th
                val subencoding = inflator.inflate(1)[0].toInt() and 0xFF
                when {
                    subencoding == 0 -> {
                        // raw data
                        val data = readPixels(tileSize)
                        display.blitImage(tx, ty, tw, th, data, 0)
                    }
                    subencoding == 1 -> {
                        // solid
                        val background = readPixels(1)
                        display.fillRect(tx, ty, tw, th,
                            RfbColors.opaque4(background, 0))
                    }
                    subencoding in 2..16 -> {
                        val data = decodePaletteTile(subencoding, tileSize, tw, th)
                        display.blitImage(tx, ty, tw, th, data, 0)
                    }
                    subencoding == 128 -> {
                        val data = decodeRleTile(tileSize)
                        display.blitImage(tx, ty, tw, th, data, 0)
                    }
                    subencoding in 130..255 -> {
                        val data = decodeRlePaletteTile(subencoding - 128, tileSize)
                        display.blitImage(tx, ty, tw, th, data, 0)
                    }
                    else -> throw IllegalStateException("Unknown subencoding: $subencoding")
                }

                tx += 64
            }

            ty += 64
        }
        length = 0
        return true
    }

    private fun bitsPerPixelInPalette(paletteSize: Int): Int {
        return when {
            paletteSize <= 2 -> 1
            paletteSize <= 4 -> 2
            else -> 4
        }
    }

    private fun readPixels(pixels: Int): ByteArray {
        val data = pixelBuffer
        val buffer = inflator.inflate(3 * pixels)
        for (i in data.indices step 4) {
            val j = i / 4 * 3
            data[i] = buffer[j]
            data[i + 1] = buffer[j + 1]
            data[i + 2] = buffer[j + 2]
            data[i + 3] = 255.toByte() // Add the Alpha
        }
        return data
    }

    private fun decodePaletteTile(paletteSize: Int, tileSize: Int, tilew: Int, tileh: Int): ByteArray {
        val data = tileBuffer
        val palette = readPixels(paletteSize)
        val bpp = bitsPerPixelInPalette(paletteSize)
        val mask = (1 shl bpp) - 1

        var offset = 0
        var encoded = inflator.inflate(1)[0].toInt() and 0xFF

        for (y in 0 until tileh) {
            var shift = 8 - bpp
            for (x in 0 until tilew) {
                if (shift < 0) {
                    shift = 8 - bpp
                    encoded = inflator.inflate(1)[0].toInt() and 0xFF
                }
                val indexInPalette = (encoded shr shift) and mask

                data[offset] = palette[indexInPalette * 4]
                data[offset + 1] = palette[indexInPalette * 4 + 1]
                data[offset + 2] = palette[indexInPalette * 4 + 2]
                data[offset + 3] = palette[indexInPalette * 4 + 3]
                offset += 4
                shift -= bpp
            }
            if (shift < 8 - bpp && y < tileh - 1) {
                encoded = inflator.inflate(1)[0].toInt() and 0xFF
            }
        }
        return data
    }

    private fun decodeRleTile(tileSize: Int): ByteArray {
        val data = tileBuffer
        var i = 0
        while (i < tileSize) {
            val pixel = readPixels(1)
            val length = readRleLength()
            for (j in 0 until length) {
                data[i * 4] = pixel[0]
                data[i * 4 + 1] = pixel[1]
                data[i * 4 + 2] = pixel[2]
                data[i * 4 + 3] = pixel[3]
                i++
            }
        }
        return data
    }

    private fun decodeRlePaletteTile(paletteSize: Int, tileSize: Int): ByteArray {
        val data = tileBuffer

        // palette
        val palette = readPixels(paletteSize)

        var offset = 0
        while (offset < tileSize) {
            var indexInPalette = inflator.inflate(1)[0].toInt() and 0xFF
            var length = 1
            if (indexInPalette >= 128) {
                indexInPalette -= 128
                length = readRleLength()
            }
            if (indexInPalette > paletteSize) {
                throw IllegalStateException(
                    "Too big index in palette: $indexInPalette, palette size: $paletteSize")
            }
            if (offset + length > tileSize) {
                throw IllegalStateException(
                    "Too big rle length in palette mode: $length, allowed length is: ${tileSize - offset}")
            }

            for (j in 0 until length) {
                data[offset * 4] = palette[indexInPalette * 4]
                data[offset * 4 + 1] = palette[indexInPalette * 4 + 1]
                data[offset * 4 + 2] = palette[indexInPalette * 4 + 2]
                data[offset * 4 + 3] = palette[indexInPalette * 4 + 3]
                offset++
            }
        }
        return data
    }

    private fun readRleLength(): Int {
        var length = 0
        var current: Int
        do {
            current = inflator.inflate(1)[0].toInt() and 0xFF
            length += current
        } while (current == 255)
        return length + 1
    }
}

/**
 * novnc decoders/jpeg.js — a rect of JPEG encoding is a sequence of JPEG
 * segments concatenated into one file; quant/huffman tables are cached ACROSS
 * rects (RealVNC reuses them) and spliced after the SOF when a rect omits
 * them. goback rewinds mirror novnc's rQwait(name, num, goback).
 */
internal class JpegRectDecoder : RfbRectDecoder {
    private val cachedQuantTables = ArrayList<ByteArray>()
    private val cachedHuffmanTables = ArrayList<ByteArray>()
    private val segments = ArrayList<ByteArray>()

    override fun decodeRect(
        x: Int, y: Int, width: Int, height: Int,
        stream: RfbStream, display: RfbDisplay, depth: Int,
    ): Boolean {
        // A rect of JPEG encodings is simply a JPEG file
        while (true) {
            val segment = readSegment(stream) ?: return false
            segments.add(segment)
            // End of image?
            if (segment[1] == 0xD9.toByte()) break
        }

        val huffmanTables = ArrayList<ByteArray>()
        val quantTables = ArrayList<ByteArray>()
        for (segment in segments) {
            val type = segment[1].toInt() and 0xFF
            if (type == 0xC4) {
                huffmanTables.add(segment)
            } else if (type == 0xDB) {
                quantTables.add(segment)
            }
        }

        var sofIndex = -1
        for (i in segments.indices) {
            val t = segments[i][1].toInt() and 0xFF
            if (t == 0xC0 || t == 0xC2) {
                sofIndex = i
                break
            }
        }
        if (sofIndex == -1) {
            throw IllegalStateException("Illegal JPEG image without SOF")
        }

        if (quantTables.isEmpty()) {
            insertAfterSof(quantTables)
        }
        if (huffmanTables.isEmpty()) {
            insertAfterSof(cachedHuffmanTables)
        }

        var length = 0
        for (segment in segments) length += segment.size

        val data = ByteArray(length)
        length = 0
        for (segment in segments) {
            System.arraycopy(segment, 0, data, length, segment.size)
            length += segment.size
        }

        display.imageRect(x, y, width, height, "image/jpeg", data)

        if (huffmanTables.isNotEmpty()) {
            cachedHuffmanTables.clear()
            cachedHuffmanTables.addAll(huffmanTables)
        }
        if (quantTables.isNotEmpty()) {
            cachedQuantTables.clear()
            cachedQuantTables.addAll(quantTables)
        }

        segments.clear()
        return true
    }

    private fun insertAfterSof(tables: List<ByteArray>) {
        val sofIndex = segments.indexOfFirst {
            val t = it[1].toInt() and 0xFF
            t == 0xC0 || t == 0xC2
        }
        for (i in tables.indices) {
            segments.add(sofIndex + 1 + i, tables[i])
        }
    }

    /** novnc _readSegment — returns null when more bytes are needed (rewound). */
    private fun readSegment(stream: RfbStream): ByteArray? {
        if (!stream.need(2)) return null

        val marker = stream.u8()
        if (marker != 0xFF) {
            throw IllegalStateException(
                "Illegal JPEG marker received (byte: ${marker.toInt() and 0xFF})")
        }
        val type = stream.u8()
        val typeInt = type.toInt() and 0xFF
        if ((typeInt >= 0xD0 && typeInt <= 0xD9) || typeInt == 0x01) {
            // No length after marker
            return byteArrayOf(marker.toByte(), type.toByte())
        }

        if (!stream.need(2)) {
            stream.rewind(2)
            return null
        }

        val length = stream.u16()
        if (length < 2) {
            throw IllegalStateException("Illegal JPEG length received (length: $length)")
        }

        if (!stream.need(length - 2)) {
            stream.rewind(4)
            return null
        }

        var extra = 0
        if (typeInt == 0xDA) {
            // start of scan
            if (!stream.need(length - 2 + 2)) {
                stream.rewind(4)
                return null
            }

            val len = stream.available()
            val data = stream.peekAll()

            while (true) {
                val idx = RfbStream.indexOfMarker(data, length - 2 + extra)
                if (idx == -1) {
                    stream.rewind(4)
                    return null
                }

                if (idx == len - 1) {
                    stream.rewind(4)
                    return null
                }

                val next = data[idx + 1].toInt() and 0xFF
                if (next == 0x00 || (next >= 0xD0 && next <= 0xD7)) {
                    extra = idx + 2 - (length - 2)
                    continue
                }

                extra = idx - (length - 2)
                break
            }
        }

        val segment = ByteArray(2 + length + extra)
        segment[0] = 0xFF.toByte()
        segment[1] = type.toByte()
        segment[2] = (length shr 8).toByte()
        segment[3] = length.toByte()
        System.arraycopy(stream.take(length - 2 + extra), 0, segment, 4, length - 2 + extra)

        return segment
    }
}