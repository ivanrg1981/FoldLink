package com.foldlink.app.adb

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

enum class AdbTransportType(val label: String) {
    USB("USB-C"),
    WIFI_TLS("Wi-Fi TLS"),
    WIFI_TCP("Wi-Fi TCP")
}

interface AdbChannel : Closeable {
    val inputStream: InputStream
    val outputStream: OutputStream
    val isClosed: Boolean
}

interface AdbClient : Closeable {
    val transportType: AdbTransportType
    val endpointLabel: String
    val isConnected: Boolean

    @Throws(IOException::class)
    fun openStream(service: String): AdbChannel

    @Throws(IOException::class)
    fun shell(command: String): String {
        openStream("shell:$command").use { ch ->
            return readStreamUntilEof(ch)
        }
    }

    @Throws(IOException::class)
    fun pushFile(data: ByteArray, remotePath: String, mode: Int = 0b100100100) {
        AdbSyncHelper.pushBytes(this, data, remotePath, mode)
    }

    @Throws(IOException::class)
    fun enableTcpIp(port: Int = 5555): String {
        openStream("tcpip:$port").use { ch ->
            return readStreamUntilEof(ch).trim()
        }
    }

    @Throws(IOException::class)
    private fun readStreamUntilEof(ch: AdbChannel): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = try {
                ch.inputStream.read(buf)
            } catch (e: IOException) {
                val msg = e.message.orEmpty()
                // libadb-android throws IOException("Stream closed.") on normal ADB CLSE EOF
                if ((ch.isClosed || msg.contains("Stream closed", ignoreCase = true)) && isConnected) {
                    break
                }
                throw e
            }
            if (n < 0) break
            if (n > 0) out.write(buf, 0, n)
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }
}

/**
 * Standard ADB SYNC protocol helper (SEND / DATA / DONE / OKAY) operating over any AdbClient.
 * Works identically over USB-C and Wi-Fi ADB connections.
 */
object AdbSyncHelper {
    private const val MAX_CHUNK_SIZE = 64 * 1024
    private const val S_IFREG = 0x8000 // Octal 0100000 regular file

    @Throws(IOException::class)
    fun pushBytes(client: AdbClient, data: ByteArray, remotePath: String, mode: Int = 0b100100100) {
        client.openStream("sync:").use { channel ->
            val out = channel.outputStream
            val input = channel.inputStream

            val fullMode = S_IFREG or (mode and 0x0FFF)
            val pathAndMode = "$remotePath,$fullMode".toByteArray(StandardCharsets.UTF_8)
            writeSyncRequest(out, "SEND", pathAndMode.size)
            out.write(pathAndMode)

            var offset = 0
            while (offset < data.size) {
                val chunk = minOf(MAX_CHUNK_SIZE, data.size - offset)
                writeSyncRequest(out, "DATA", chunk)
                out.write(data, offset, chunk)
                offset += chunk
            }

            val mtimeSeconds = (System.currentTimeMillis() / 1000L).toInt()
            writeSyncRequest(out, "DONE", mtimeSeconds)
            out.flush()

            val respHeader = ByteArray(8)
            readFully(input, respHeader)
            val id = String(respHeader, 0, 4, StandardCharsets.US_ASCII)
            val len = ByteBuffer.wrap(respHeader, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (id == "FAIL") {
                val msg = if (len in 1..4096) {
                    ByteArray(len).also { readFully(input, it) }.toString(StandardCharsets.UTF_8)
                } else {
                    "Unknown sync failure"
                }
                throw IOException("ADB sync push failed for $remotePath: $msg")
            }
            if (id != "OKAY") {
                throw IOException("Unexpected ADB sync response '$id' pushing $remotePath")
            }
        }
    }

    private fun writeSyncRequest(out: OutputStream, id: String, arg: Int) {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(id.toByteArray(StandardCharsets.US_ASCII))
        buf.putInt(arg)
        out.write(buf.array())
    }

    private fun readFully(input: InputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val read = input.read(dest, offset, dest.size - offset)
            if (read < 0) throw EOFException("Unexpected EOF in ADB sync stream")
            offset += read
        }
    }
}
