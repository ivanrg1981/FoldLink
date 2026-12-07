package com.foldlink.app.scrcpy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class ScrcpyProtocolTest {

    @Test
    fun parsesV5SessionResizeHeaderWithoutPayload() {
        val bb = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        // PACKET_FLAG_SESSION >> 32 = 0x80000000, plus isClientResize=1
        bb.putInt(Int.MIN_VALUE or 1)
        bb.putInt(1856)
        bb.putInt(1408)

        val event = ScrcpyProtocol.readNextVideoEvent(ByteArrayInputStream(bb.array()))
        assertTrue(event is ScrcpyProtocol.VideoStreamEvent.SessionResize)
        val resize = event as ScrcpyProtocol.VideoStreamEvent.SessionResize
        assertEquals(1856, resize.width)
        assertEquals(1408, resize.height)
        assertTrue(resize.isClientResize)
    }

    @Test
    fun parsesV5VideoKeyframeAndConfigPackets() {
        val payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42)
        val bb = ByteBuffer.allocate(12 + payload.size).order(ByteOrder.BIG_ENDIAN)
        bb.putLong(ScrcpyProtocol.PACKET_FLAG_CONFIG)
        bb.putInt(payload.size)
        bb.put(payload)

        val cfg = ScrcpyProtocol.readNextVideoEvent(ByteArrayInputStream(bb.array()))
        assertTrue(cfg is ScrcpyProtocol.VideoStreamEvent.MediaPacket)
        val pkt = cfg as ScrcpyProtocol.VideoStreamEvent.MediaPacket
        assertTrue(pkt.isConfig)
        assertFalse(pkt.isKeyFrame)
        assertArrayEquals(payload, pkt.data)

        val keyPayload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65)
        val bb2 = ByteBuffer.allocate(12 + keyPayload.size).order(ByteOrder.BIG_ENDIAN)
        bb2.putLong(ScrcpyProtocol.PACKET_FLAG_KEY_FRAME or 123_456L)
        bb2.putInt(keyPayload.size)
        bb2.put(keyPayload)

        val kf = ScrcpyProtocol.readNextVideoEvent(ByteArrayInputStream(bb2.array())) as ScrcpyProtocol.VideoStreamEvent.MediaPacket
        assertFalse(kf.isConfig)
        assertTrue(kf.isKeyFrame)
        assertEquals(123_456L, kf.ptsUs)
        assertArrayEquals(keyPayload, kf.data)
    }

    @Test
    fun encodesStartAppAndResizeDisplayAccordingToV5Spec() {
        val start = ScrcpyProtocol.encodeStartApp("com.whatsapp")
        assertEquals(ScrcpyProtocol.TYPE_START_APP.toByte(), start[0])
        assertEquals(12.toByte(), start[1])
        assertEquals("com.whatsapp", String(start, 2, 12, StandardCharsets.UTF_8))

        val resize = ScrcpyProtocol.encodeResizeDisplay(1920, 1080)
        assertEquals(5, resize.size)
        val bb = ByteBuffer.wrap(resize).order(ByteOrder.BIG_ENDIAN)
        assertEquals(ScrcpyProtocol.TYPE_RESIZE_DISPLAY.toByte(), bb.get())
        assertEquals(1920, bb.short.toInt() and 0xFFFF)
        assertEquals(1080, bb.short.toInt() and 0xFFFF)
    }

    @Test
    fun encodesAndDecodesClipboardMessages() {
        val setClip = ScrcpyProtocol.encodeSetClipboard(42L, "Hola España €", paste = true)
        val bb = ByteBuffer.wrap(setClip).order(ByteOrder.BIG_ENDIAN)
        assertEquals(ScrcpyProtocol.TYPE_SET_CLIPBOARD.toByte(), bb.get())
        assertEquals(42L, bb.long)
        assertEquals(1.toByte(), bb.get())
        val len = bb.int
        val bytes = ByteArray(len)
        bb.get(bytes)
        assertEquals("Hola España €", String(bytes, StandardCharsets.UTF_8))

        // DeviceMessage clipboard decode
        val rawText = "Desde Z Fold 8!".toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream()
        val devBuf = ByteBuffer.allocate(5 + rawText.size).order(ByteOrder.BIG_ENDIAN)
            .put(ScrcpyProtocol.DEVICE_MSG_CLIPBOARD.toByte())
            .putInt(rawText.size)
            .put(rawText)
            .array()
        out.write(devBuf)

        val msg = ScrcpyProtocol.readDeviceMessage(DataInputStream(ByteArrayInputStream(out.toByteArray())))
        assertTrue(msg is ScrcpyProtocol.IncomingDeviceMessage.Clipboard)
        assertEquals("Desde Z Fold 8!", (msg as ScrcpyProtocol.IncomingDeviceMessage.Clipboard).text)
    }

    @Test
    fun coalescesTouchMovesAndMergesScrollBurstsWithoutDroppingClicks() {
        val down = ScrcpyProtocol.encodeInjectTouchEvent(0, -1L, 100, 100, 832, 1312, 1f, 1, 1)
        val move1 = ScrcpyProtocol.encodeInjectTouchEvent(2, -1L, 110, 120, 832, 1312, 1f, 0, 1)
        val move2 = ScrcpyProtocol.encodeInjectTouchEvent(2, -1L, 120, 140, 832, 1312, 1f, 0, 1)
        val move3 = ScrcpyProtocol.encodeInjectTouchEvent(2, -1L, 130, 160, 832, 1312, 1f, 0, 1)
        val up = ScrcpyProtocol.encodeInjectTouchEvent(1, -1L, 130, 160, 832, 1312, 0f, 1, 0)
        val scroll1 = ScrcpyProtocol.encodeInjectScrollEvent(200, 300, 832, 1312, 0f, -2f, 0)
        val scroll2 = ScrcpyProtocol.encodeInjectScrollEvent(200, 305, 832, 1312, 0f, -3f, 0)

        val out = ScrcpyProtocol.coalesceControlBatch(listOf(down, move1, move2, move3, up, scroll1, scroll2))
        // down + latest move3 + up + merged scroll = 4 packets (down from 7)
        assertEquals(4, out.size)
        assertArrayEquals(down, out[0])
        assertArrayEquals(move3, out[1])
        assertArrayEquals(up, out[2])

        val scrollBb = ByteBuffer.wrap(out[3]).order(ByteOrder.BIG_ENDIAN)
        assertEquals(ScrcpyProtocol.TYPE_INJECT_SCROLL_EVENT.toByte(), scrollBb.get())
        assertEquals(200, scrollBb.int)
        assertEquals(305, scrollBb.int)
        assertEquals(832, scrollBb.short.toInt())
        assertEquals(1312, scrollBb.short.toInt())
        assertEquals(0, scrollBb.short.toInt())
        val expectedV = ScrcpyProtocol.floatToI16FixedPoint(-5f / 16f).toInt()
        assertEquals(expectedV, scrollBb.short.toInt())
    }

    @Test
    fun coalescesConsecutiveResizeDisplayPacketsToLatestDimensions() {
        val r1 = ScrcpyProtocol.encodeResizeDisplay(640, 800)
        val r2 = ScrcpyProtocol.encodeResizeDisplay(960, 900)
        val r3 = ScrcpyProtocol.encodeResizeDisplay(1920, 1040)
        val out = ScrcpyProtocol.coalesceControlBatch(listOf(r1, r2, r3))
        assertEquals(1, out.size)
        assertArrayEquals(r3, out[0])
    }

    @Test
    fun coalescesConsecutiveHoverMovesWithoutMergingWithDragMoves() {
        val hover1 = ScrcpyProtocol.encodeInjectTouchEvent(7, -1L, 100, 100, 1920, 1200, 0f, 0, 0)
        val hover2 = ScrcpyProtocol.encodeInjectTouchEvent(7, -1L, 150, 120, 1920, 1200, 0f, 0, 0)
        val move1 = ScrcpyProtocol.encodeInjectTouchEvent(2, -1L, 160, 130, 1920, 1200, 1f, 0, 1)
        val out = ScrcpyProtocol.coalesceControlBatch(listOf(hover1, hover2, move1))
        assertEquals(2, out.size)
        assertArrayEquals(hover2, out[0])
        assertArrayEquals(move1, out[1])
    }
}
