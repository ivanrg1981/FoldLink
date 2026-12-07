package com.foldlink.app.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

class AdbClientShellTest {

    @Test
    fun shellTreatsLibadbStreamClosedAsNormalEofWhenConnected() {
        val payload = "MFG=samsung\nMODEL=SM-F971B\nREL=17\n".toByteArray(StandardCharsets.UTF_8)
        val fakeClient = object : AdbClient {
            override val transportType = AdbTransportType.WIFI_TLS
            override val endpointLabel = "192.168.0.77:42157"
            override val isConnected = true

            override fun openStream(service: String): AdbChannel {
                return object : AdbChannel {
                    private var sent = false
                    override var isClosed = false
                    override val inputStream: InputStream = object : InputStream() {
                        override fun read(): Int = -1
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (!sent) {
                                sent = true
                                System.arraycopy(payload, 0, b, off, payload.size)
                                return payload.size
                            }
                            isClosed = true
                            throw IOException("Stream closed.")
                        }
                    }
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun close() {
                        isClosed = true
                    }
                }
            }

            override fun close() {}
        }

        val result = fakeClient.shell("getprop")
        assertEquals("MFG=samsung\nMODEL=SM-F971B\nREL=17\n", result)
    }

    @Test
    fun shellPropagatesIoExceptionWhenConnectionDropped() {
        val disconnectedClient = object : AdbClient {
            override val transportType = AdbTransportType.WIFI_TLS
            override val endpointLabel = "192.168.0.77:42157"
            override val isConnected = false

            override fun openStream(service: String): AdbChannel {
                return object : AdbChannel {
                    override val isClosed = true
                    override val inputStream: InputStream = object : InputStream() {
                        override fun read(): Int = throw IOException("Stream closed.")
                        override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("Stream closed.")
                    }
                    override val outputStream: OutputStream = ByteArrayOutputStream()
                    override fun close() {}
                }
            }

            override fun close() {}
        }

        assertThrows(IOException::class.java) {
            disconnectedClient.shell("echo FOLDLINK_OK")
        }
    }
}
