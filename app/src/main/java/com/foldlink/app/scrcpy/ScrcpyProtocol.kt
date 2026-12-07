package com.foldlink.app.scrcpy

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Byte-exact scrcpy v5.0.1 wire protocol implementation:
 * - Video/Audio Streamer framing (including v5 PACKET_FLAG_SESSION dynamic resize)
 * - ControlMessage binary serialization (touch, scroll, keyboard, clipboard, startApp, resizeDisplay)
 * - DeviceMessage binary deserialization (clipboard sync & acks)
 */
object ScrcpyProtocol {

    // Video/Audio packet flags (scrcpy v5.0.1 Streamer.java)
    const val PACKET_FLAG_SESSION: Long = 1L shl 63
    const val PACKET_FLAG_CONFIG: Long = 1L shl 62
    const val PACKET_FLAG_KEY_FRAME: Long = 1L shl 61
    const val PTS_MASK: Long = 0x1FFF_FFFF_FFFF_FFFFL

    // Codec IDs (4-byte ASCII big-endian)
    const val CODEC_H264: Int = 0x68_32_36_34
    const val CODEC_H265: Int = 0x68_32_36_35
    const val CODEC_AV1: Int = 0x00_61_76_31
    const val CODEC_RAW_AUDIO: Int = 0x00_72_61_77
    const val CODEC_OPUS: Int = 0x6f_70_75_73
    const val CODEC_AAC: Int = 0x00_61_61_63

    // Control message types (scrcpy v5.0.1 ControlMessage.java)
    const val TYPE_INJECT_KEYCODE = 0
    const val TYPE_INJECT_TEXT = 1
    const val TYPE_INJECT_TOUCH_EVENT = 2
    const val TYPE_INJECT_SCROLL_EVENT = 3
    const val TYPE_BACK_OR_SCREEN_ON = 4
    const val TYPE_EXPAND_NOTIFICATION_PANEL = 5
    const val TYPE_EXPAND_SETTINGS_PANEL = 6
    const val TYPE_COLLAPSE_PANELS = 7
    const val TYPE_GET_CLIPBOARD = 8
    const val TYPE_SET_CLIPBOARD = 9
    const val TYPE_SET_DISPLAY_POWER = 10
    const val TYPE_ROTATE_DEVICE = 11
    const val TYPE_START_APP = 16
    const val TYPE_RESET_VIDEO = 17
    const val TYPE_RESIZE_DISPLAY = 21

    const val COPY_KEY_NONE = 0
    const val COPY_KEY_COPY = 1
    const val COPY_KEY_CUT = 2

    // Device message types (scrcpy v5.0.1 DeviceMessage.java)
    const val DEVICE_MSG_CLIPBOARD = 0
    const val DEVICE_MSG_ACK_CLIPBOARD = 1
    const val DEVICE_MSG_UHID_OUTPUT = 2

    const val POINTER_ID_MOUSE: Long = -1L
    const val POINTER_ID_GENERIC_FINGER: Long = -2L

    const val DEVICE_NAME_LENGTH = 64
    private const val CLIPBOARD_MAX_BYTES = (1 shl 18) - 14
    private const val INJECT_TEXT_MAX_BYTES = 300

    sealed class VideoStreamEvent {
        data class SessionResize(
            val width: Int,
            val height: Int,
            val isClientResize: Boolean
        ) : VideoStreamEvent()

        data class MediaPacket(
            val ptsUs: Long,
            val isConfig: Boolean,
            val isKeyFrame: Boolean,
            val data: ByteArray
        ) : VideoStreamEvent()
    }

    sealed class IncomingDeviceMessage {
        data class Clipboard(val text: String) : IncomingDeviceMessage()
        data class AckClipboard(val sequence: Long) : IncomingDeviceMessage()
        data class UhidOutput(val id: Int, val data: ByteArray) : IncomingDeviceMessage()
    }

    @Throws(IOException::class)
    fun readFully(input: InputStream, buffer: ByteArray, offset: Int = 0, length: Int = buffer.size) {
        var readTotal = 0
        while (readTotal < length) {
            val n = input.read(buffer, offset + readTotal, length - readTotal)
            if (n < 0) throw EOFException("Stream closed after $readTotal/$length bytes")
            readTotal += n
        }
    }

    @Throws(IOException::class)
    fun readDeviceName(input: InputStream): String {
        val buf = ByteArray(DEVICE_NAME_LENGTH)
        readFully(input, buf)
        val zeroIdx = buf.indexOf(0)
        val len = if (zeroIdx >= 0) zeroIdx else buf.size
        return String(buf, 0, len, StandardCharsets.UTF_8).trim()
    }

    @Throws(IOException::class)
    fun readIntBE(input: InputStream): Int {
        val b = ByteArray(4)
        readFully(input, b)
        return ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN).int
    }

    /**
     * Reads one v5.0.1 video stream frame or session-resize header.
     */
    @Throws(IOException::class)
    fun readNextVideoEvent(input: InputStream, header: ByteArray = ByteArray(12)): VideoStreamEvent {
        readFully(input, header, 0, 12)
        val w0 = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        val w1 = ((header[4].toInt() and 0xFF) shl 24) or
            ((header[5].toInt() and 0xFF) shl 16) or
            ((header[6].toInt() and 0xFF) shl 8) or
            (header[7].toInt() and 0xFF)
        val w2 = ((header[8].toInt() and 0xFF) shl 24) or
            ((header[9].toInt() and 0xFF) shl 16) or
            ((header[10].toInt() and 0xFF) shl 8) or
            (header[11].toInt() and 0xFF)

        if ((w0 and Int.MIN_VALUE) != 0) {
            val isClientResize = (w0 and 1) != 0
            return VideoStreamEvent.SessionResize(
                width = w1,
                height = w2,
                isClientResize = isClientResize
            )
        }

        val ptsAndFlags = ((w0.toLong() and 0xFFFFFFFFL) shl 32) or (w1.toLong() and 0xFFFFFFFFL)
        val isConfig = (ptsAndFlags and PACKET_FLAG_CONFIG) != 0L
        val isKeyFrame = (ptsAndFlags and PACKET_FLAG_KEY_FRAME) != 0L
        val ptsUs = ptsAndFlags and PTS_MASK
        if (w2 < 0 || w2 > 32 * 1024 * 1024) {
            throw IOException("Invalid scrcpy video packet size: $w2")
        }
        val payload = ByteArray(w2)
        if (w2 > 0) {
            readFully(input, payload)
        }
        return VideoStreamEvent.MediaPacket(ptsUs, isConfig, isKeyFrame, payload)
    }

    @Throws(IOException::class)
    fun readNextAudioPacket(input: InputStream): VideoStreamEvent.MediaPacket {
        val header = ByteArray(12)
        readFully(input, header)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val ptsAndFlags = bb.long
        val size = bb.int
        val isConfig = (ptsAndFlags and PACKET_FLAG_CONFIG) != 0L
        val isKeyFrame = (ptsAndFlags and PACKET_FLAG_KEY_FRAME) != 0L
        val ptsUs = ptsAndFlags and PTS_MASK
        if (size < 0 || size > 4 * 1024 * 1024) {
            throw IOException("Invalid scrcpy audio packet size: $size")
        }
        val payload = ByteArray(size)
        if (size > 0) {
            readFully(input, payload)
        }
        return VideoStreamEvent.MediaPacket(ptsUs, isConfig, isKeyFrame, payload)
    }

    @Throws(IOException::class)
    fun readDeviceMessage(dis: DataInputStream): IncomingDeviceMessage {
        val type = dis.readUnsignedByte()
        return when (type) {
            DEVICE_MSG_CLIPBOARD -> {
                val len = dis.readInt()
                if (len < 0 || len > (1 shl 19)) {
                    throw IOException("Invalid clipboard length: $len")
                }
                val bytes = ByteArray(len)
                dis.readFully(bytes)
                IncomingDeviceMessage.Clipboard(String(bytes, StandardCharsets.UTF_8))
            }

            DEVICE_MSG_ACK_CLIPBOARD -> {
                val seq = dis.readLong()
                IncomingDeviceMessage.AckClipboard(seq)
            }

            DEVICE_MSG_UHID_OUTPUT -> {
                val id = dis.readUnsignedShort()
                val size = dis.readUnsignedShort()
                val data = ByteArray(size)
                dis.readFully(data)
                IncomingDeviceMessage.UhidOutput(id, data)
            }

            else -> throw IOException("Unknown scrcpy device message type: $type")
        }
    }

    // ---- ControlMessage Encoders ----

    fun encodeInjectKeycode(action: Int, keycode: Int, repeat: Int, metaState: Int): ByteArray {
        return ByteBuffer.allocate(14).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_INJECT_KEYCODE.toByte())
            .put(action.toByte())
            .putInt(keycode)
            .putInt(repeat)
            .putInt(metaState)
            .array()
    }

    fun encodeInjectText(text: String): ByteArray {
        val raw = truncateUtf8(text, INJECT_TEXT_MAX_BYTES)
        return ByteBuffer.allocate(5 + raw.size).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_INJECT_TEXT.toByte())
            .putInt(raw.size)
            .put(raw)
            .array()
    }

    fun encodeInjectTouchEvent(
        action: Int,
        pointerId: Long,
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        pressure: Float,
        actionButton: Int,
        buttons: Int
    ): ByteArray {
        return ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_INJECT_TOUCH_EVENT.toByte())
            .put(action.toByte())
            .putLong(pointerId)
            .putInt(x)
            .putInt(y)
            .putShort(screenWidth.toShort())
            .putShort(screenHeight.toShort())
            .putShort(floatToU16FixedPoint(pressure))
            .putInt(actionButton)
            .putInt(buttons)
            .array()
    }

    fun encodeInjectScrollEvent(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        hScroll: Float,
        vScroll: Float,
        buttons: Int
    ): ByteArray {
        return ByteBuffer.allocate(21).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_INJECT_SCROLL_EVENT.toByte())
            .putInt(x)
            .putInt(y)
            .putShort(screenWidth.toShort())
            .putShort(screenHeight.toShort())
            .putShort(floatToI16FixedPoint((hScroll / 16f).coerceIn(-1f, 1f)))
            .putShort(floatToI16FixedPoint((vScroll / 16f).coerceIn(-1f, 1f)))
            .putInt(buttons)
            .array()
    }

    fun encodeBackOrScreenOn(action: Int): ByteArray {
        return byteArrayOf(TYPE_BACK_OR_SCREEN_ON.toByte(), action.toByte())
    }

    fun encodeEmpty(type: Int): ByteArray = byteArrayOf(type.toByte())

    fun encodeGetClipboard(copyKey: Int = COPY_KEY_NONE): ByteArray {
        return byteArrayOf(TYPE_GET_CLIPBOARD.toByte(), copyKey.toByte())
    }

    fun encodeSetClipboard(sequence: Long, text: String, paste: Boolean): ByteArray {
        val raw = truncateUtf8(text, CLIPBOARD_MAX_BYTES)
        return ByteBuffer.allocate(14 + raw.size).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_SET_CLIPBOARD.toByte())
            .putLong(sequence)
            .put(if (paste) 1.toByte() else 0.toByte())
            .putInt(raw.size)
            .put(raw)
            .array()
    }

    fun encodeSetDisplayPower(on: Boolean): ByteArray {
        return byteArrayOf(TYPE_SET_DISPLAY_POWER.toByte(), if (on) 1.toByte() else 0.toByte())
    }

    /**
     * scrcpy v5.0.1 TYPE_START_APP: 1-byte length prefix + UTF-8 package name (or "+packageName" to force restart).
     */
    fun encodeStartApp(packageName: String): ByteArray {
        val raw = truncateUtf8(packageName, 255)
        return ByteBuffer.allocate(2 + raw.size).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_START_APP.toByte())
            .put(raw.size.toByte())
            .put(raw)
            .array()
    }

    /**
     * scrcpy v5.0.1 TYPE_RESIZE_DISPLAY: dynamically resizes a flex virtual display live!
     */
    fun encodeResizeDisplay(width: Int, height: Int): ByteArray {
        val w = width.coerceIn(320, 4096)
        val h = height.coerceIn(320, 4096)
        return ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_RESIZE_DISPLAY.toByte())
            .putShort(w.toShort())
            .putShort(h.toShort())
            .array()
    }

    fun floatToU16FixedPoint(value: Float): Short {
        val clamped = value.coerceIn(0f, 1f)
        val scaled = (clamped * 65536f).toInt().coerceAtMost(0xFFFF)
        return scaled.toShort()
    }

    fun floatToI16FixedPoint(value: Float): Short {
        val clamped = value.coerceIn(-1f, 1f)
        val scaled = (clamped * 32768f).toInt().coerceIn(-32768, 32767)
        return scaled.toShort()
    }

    fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
        val raw = text.toByteArray(StandardCharsets.UTF_8)
        if (raw.size <= maxBytes) return raw
        var len = maxBytes
        while (len > 0 && (raw[len].toInt() and 0xC0) == 0x80) {
            len--
        }
        return raw.copyOf(len)
    }

    /**
     * Zero-lag input coalescer for queued scrcpy control packets:
     * - Consecutive ACTION_MOVE (type=2, action=2) for the same pointerId -> keeps ONLY latest position.
     * - Consecutive ACTION_SCROLL (type=3) with identical button state -> sums hScroll & vScroll deltas.
     * - ACTION_DOWN, ACTION_UP, KEYCODE, TEXT, clipboard, etc. are NEVER dropped or reordered.
     */
    fun coalesceControlBatch(packets: List<ByteArray>): List<ByteArray> {
        if (packets.size <= 1) return packets
        val out = ArrayList<ByteArray>(packets.size)
        for (pkt in packets) {
            if (out.isEmpty()) {
                out.add(pkt)
                continue
            }
            val prev = out[out.lastIndex]
            if (isCoalesceableTouchMove(prev, pkt)) {
                out[out.lastIndex] = pkt
            } else if (isCoalesceableScroll(prev, pkt)) {
                out[out.lastIndex] = mergeScrollPackets(prev, pkt)
            } else if (isCoalesceableResize(prev, pkt)) {
                out[out.lastIndex] = pkt
            } else {
                out.add(pkt)
            }
        }
        return out
    }

    private fun isCoalesceableResize(a: ByteArray, b: ByteArray): Boolean {
        return a.size == 5 && b.size == 5 &&
            a[0].toInt() == TYPE_RESIZE_DISPLAY &&
            b[0].toInt() == TYPE_RESIZE_DISPLAY
    }

    private fun isCoalesceableTouchMove(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != 32 || b.size != 32) return false
        if (a[0].toInt() != TYPE_INJECT_TOUCH_EVENT || b[0].toInt() != TYPE_INJECT_TOUCH_EVENT) return false
        // MotionEvent.ACTION_MOVE == 2, MotionEvent.ACTION_HOVER_MOVE == 7
        val actionA = a[1].toInt()
        val actionB = b[1].toInt()
        if (actionA != actionB || (actionA != 2 && actionA != 7)) return false
        for (i in 2..9) {
            if (a[i] != b[i]) return false
        }
        return true
    }

    private fun isCoalesceableScroll(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != 21 || b.size != 21) return false
        if (a[0].toInt() != TYPE_INJECT_SCROLL_EVENT || b[0].toInt() != TYPE_INJECT_SCROLL_EVENT) return false
        // Match screen size and button mask
        for (i in 9..12) {
            if (a[i] != b[i]) return false
        }
        for (i in 17..20) {
            if (a[i] != b[i]) return false
        }
        return true
    }

    private fun mergeScrollPackets(earlier: ByteArray, latest: ByteArray): ByteArray {
        val merged = latest.copyOf()
        val h1 = ((earlier[13].toInt() shl 8) or (earlier[14].toInt() and 0xFF)).toShort().toInt()
        val v1 = ((earlier[15].toInt() shl 8) or (earlier[16].toInt() and 0xFF)).toShort().toInt()
        val h2 = ((latest[13].toInt() shl 8) or (latest[14].toInt() and 0xFF)).toShort().toInt()
        val v2 = ((latest[15].toInt() shl 8) or (latest[16].toInt() and 0xFF)).toShort().toInt()
        val sumH = (h1 + h2).coerceIn(-32768, 32767)
        val sumV = (v1 + v2).coerceIn(-32768, 32767)
        merged[13] = ((sumH shr 8) and 0xFF).toByte()
        merged[14] = (sumH and 0xFF).toByte()
        merged[15] = ((sumV shr 8) and 0xFF).toByte()
        merged[16] = (sumV and 0xFF).toByte()
        return merged
    }
}
