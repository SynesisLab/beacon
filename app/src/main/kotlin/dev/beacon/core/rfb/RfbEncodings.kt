package dev.beacon.core.rfb

/**
 * B17 encoding constants — verbatim port of novnc's encodings.js.
 * Pseudo-encodings are negative i32 values on the wire.
 */
internal object RfbEncodings {
    const val ENCODING_RAW = 0
    const val ENCODING_COPY_RECT = 1
    const val ENCODING_RRE = 2
    const val ENCODING_HEXTILE = 5
    const val ENCODING_ZLIB = 6
    const val ENCODING_TIGHT = 7
    const val ENCODING_ZRLE = 16
    const val ENCODING_TIGHT_PNG = -260
    const val ENCODING_JPEG = 21
    const val ENCODING_H264 = 50

    const val PSEUDO_QUALITY_LEVEL0 = -32
    const val PSEUDO_DESKTOP_SIZE = -223
    const val PSEUDO_LAST_RECT = -224
    const val PSEUDO_CURSOR = -239
    const val PSEUDO_QEMU_EXTENDED_KEY_EVENT = -258
    const val PSEUDO_QEMU_LED_EVENT = -261
    const val PSEUDO_DESKTOP_NAME = -307
    const val PSEUDO_EXTENDED_DESKTOP_SIZE = -308
    const val PSEUDO_XVP = -309
    const val PSEUDO_FENCE = -312
    const val PSEUDO_CONTINUOUS_UPDATES = -313
    const val PSEUDO_EXTENDED_MOUSE_BUTTONS = -316
    const val PSEUDO_COMPRESS_LEVEL0 = -256
    const val PSEUDO_VMWARE_CURSOR = 0x574d5664
    const val PSEUDO_EXTENDED_CLIPBOARD: Int = 0xc0a1e5ce.toInt()

    // Extended clipboard (rfb.js:75-88)
    const val CLIPBOARD_FORMAT_TEXT = 1
    const val CLIPBOARD_ACTION_CAPS = 1 shl 24
    const val CLIPBOARD_ACTION_REQUEST = 1 shl 25
    const val CLIPBOARD_ACTION_PEEK = 1 shl 26
    const val CLIPBOARD_ACTION_NOTIFY = 1 shl 27
    const val CLIPBOARD_ACTION_PROVIDE = 1 shl 28

    // Security types (rfb.js:59-72) — Beacon supports None + VNCAuth only.
    const val SECURITY_NONE = 1
    const val SECURITY_VNC_AUTH = 2
}