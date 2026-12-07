package com.foldlink.app.adb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Native Kotlin ADB-over-USB-Host client.
 * Communicates directly with any Android phone over USB-C using Android's UsbManager
 * bulk endpoints, supporting full stream multiplexing (scrcpy video + audio + control + shell)
 * and sharing the RSA keypair with Wi-Fi ADB.
 */
class UsbAdbClient private constructor(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val endpointIn: UsbEndpoint,
    private val endpointOut: UsbEndpoint,
    private val maxPayload: Int,
    override val endpointLabel: String
) : AdbClient {

    override val transportType: AdbTransportType = AdbTransportType.USB

    private val closed = AtomicBoolean(false)
    private val nextLocalId = AtomicInteger(1)
    private val streams = ConcurrentHashMap<Int, UsbAdbChannel>()
    private val writeLock = Any()

    override val isConnected: Boolean
        get() = !closed.get()

    private val readerThread = Thread({
        readLoop()
    }, "FoldLink-UsbAdbReader").apply {
        isDaemon = true
        start()
    }

    private fun readLoop() {
        try {
            while (!closed.get()) {
                val packet = readPacket(connection, endpointIn, timeoutMs = 1500) ?: continue
                handleIncomingPacket(packet)
            }
        } catch (e: Exception) {
            if (!closed.get()) {
                Log.w(TAG, "USB ADB reader terminated: ${e.message}")
            }
        } finally {
            closeInternal()
        }
    }

    private fun handleIncomingPacket(packet: AdbPacket) {
        when (packet.command) {
            CMD_OKAY -> {
                val localId = packet.arg1
                val remoteId = packet.arg0
                streams[localId]?.onOkay(remoteId)
            }

            CMD_WRTE -> {
                val localId = packet.arg1
                val remoteId = packet.arg0
                val stream = streams[localId]
                if (stream != null) {
                    stream.onWrite(packet.payload)
                    sendPacketSafe(CMD_OKAY, localId, remoteId, EMPTY_BYTES)
                } else {
                    sendPacketSafe(CMD_CLSE, localId, remoteId, EMPTY_BYTES)
                }
            }

            CMD_CLSE -> {
                val localId = packet.arg1
                val remoteId = packet.arg0
                val stream = streams.remove(localId)
                if (stream != null) {
                    stream.onRemoteClose()
                    if (remoteId != 0) {
                        sendPacketSafe(CMD_CLSE, localId, remoteId, EMPTY_BYTES)
                    }
                }
            }
        }
    }

    @Throws(IOException::class)
    override fun openStream(service: String): AdbChannel {
        if (closed.get()) throw IOException("USB ADB connection is closed")
        val localId = nextLocalId.getAndIncrement()
        val channel = UsbAdbChannel(localId)
        streams[localId] = channel
        val destBytes = (service + "\u0000").toByteArray(StandardCharsets.UTF_8)
        sendPacket(CMD_OPEN, localId, 0, destBytes)

        if (!channel.awaitOpen(10_000L)) {
            streams.remove(localId)
            channel.forceClose()
            throw IOException("Timeout opening USB ADB service '$service'")
        }
        if (channel.isClosed) {
            streams.remove(localId)
            throw IOException("Device refused USB ADB service '$service'")
        }
        return channel
    }

    private fun sendPacketSafe(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        try {
            sendPacket(command, arg0, arg1, payload)
        } catch (_: Exception) {
        }
    }

    @Throws(IOException::class)
    private fun sendPacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        if (closed.get()) throw IOException("USB ADB connection closed")
        synchronized(writeLock) {
            writePacketLocked(connection, endpointOut, command, arg0, arg1, payload)
        }
    }

    override fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        if (!closed.compareAndSet(false, true)) return
        streams.values.forEach { it.forceClose() }
        streams.clear()
        try {
            connection.releaseInterface(usbInterface)
        } catch (_: Exception) {
        }
        try {
            connection.close()
        } catch (_: Exception) {
        }
    }

    private inner class UsbAdbChannel(private val localId: Int) : AdbChannel {
        @Volatile
        private var remoteId: Int = 0
        private val openLatch = CountDownLatch(1)
        private val writeAckLock = Object()
        @Volatile
        private var writeReady = false
        private val streamClosed = AtomicBoolean(false)
        private val incomingQueue = LinkedBlockingQueue<ByteArray>()

        override val isClosed: Boolean
            get() = streamClosed.get()

        fun awaitOpen(timeoutMs: Long): Boolean {
            return openLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        }

        fun onOkay(remote: Int) {
            if (remoteId == 0) {
                remoteId = remote
                synchronized(writeAckLock) {
                    writeReady = true
                    writeAckLock.notifyAll()
                }
                openLatch.countDown()
            } else {
                synchronized(writeAckLock) {
                    writeReady = true
                    writeAckLock.notifyAll()
                }
            }
        }

        fun onWrite(data: ByteArray) {
            if (!streamClosed.get() && data.isNotEmpty()) {
                incomingQueue.offer(data)
            }
        }

        fun onRemoteClose() {
            forceClose()
        }

        fun forceClose() {
            if (streamClosed.compareAndSet(false, true)) {
                incomingQueue.offer(EOF_MARKER)
                synchronized(writeAckLock) {
                    writeAckLock.notifyAll()
                }
                openLatch.countDown()
            }
        }

        override val inputStream: InputStream = object : InputStream() {
            private var currentChunk: ByteArray? = null
            private var offset = 0
            private var eof = false

            override fun read(): Int {
                val single = ByteArray(1)
                val n = read(single, 0, 1)
                return if (n < 0) -1 else single[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (eof) return -1
                while (currentChunk == null || offset >= currentChunk!!.size) {
                    val next = try {
                        incomingQueue.take()
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Interrupted reading USB ADB stream", e)
                    }
                    if (next === EOF_MARKER) {
                        eof = true
                        return -1
                    }
                    currentChunk = next
                    offset = 0
                }
                val chunk = currentChunk!!
                val available = chunk.size - offset
                val toCopy = minOf(len, available)
                System.arraycopy(chunk, offset, b, off, toCopy)
                offset += toCopy
                return toCopy
            }

            override fun available(): Int {
                val rem = currentChunk?.let { it.size - offset } ?: 0
                return rem
            }

            override fun close() {
                this@UsbAdbChannel.close()
            }
        }

        override val outputStream: OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                write(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len <= 0) return
                var pos = off
                val end = off + len
                val chunkLimit = maxPayload.coerceIn(4096, 65536)
                while (pos < end) {
                    if (streamClosed.get() || closed.get()) {
                        throw IOException("USB ADB stream closed")
                    }
                    synchronized(writeAckLock) {
                        while (!writeReady && !streamClosed.get() && !closed.get()) {
                            try {
                                writeAckLock.wait(5000L)
                            } catch (e: InterruptedException) {
                                Thread.currentThread().interrupt()
                                throw IOException("Interrupted waiting for USB ADB OKAY", e)
                            }
                        }
                        if (streamClosed.get() || closed.get()) {
                            throw IOException("USB ADB stream closed")
                        }
                        writeReady = false
                    }
                    val size = minOf(chunkLimit, end - pos)
                    val slice = b.copyOfRange(pos, pos + size)
                    sendPacket(CMD_WRTE, localId, remoteId, slice)
                    pos += size
                }
            }

            override fun close() {
                this@UsbAdbChannel.close()
            }
        }

        override fun close() {
            val rid = remoteId
            streams.remove(localId)
            if (streamClosed.compareAndSet(false, true)) {
                incomingQueue.offer(EOF_MARKER)
                synchronized(writeAckLock) {
                    writeAckLock.notifyAll()
                }
                if (rid != 0 && !closed.get()) {
                    sendPacketSafe(CMD_CLSE, localId, rid, EMPTY_BYTES)
                }
            }
        }
    }

    private data class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray
    )

    companion object {
        private const val TAG = "UsbAdbClient"

        private const val ADB_CLASS = 0xFF
        private const val ADB_SUBCLASS = 0x42
        private const val ADB_PROTOCOL = 0x01

        private const val CMD_CNXN = 0x4e584e43
        private const val CMD_AUTH = 0x48545541
        private const val CMD_OPEN = 0x4e45504f
        private const val CMD_OKAY = 0x59414b4f
        private const val CMD_CLSE = 0x45534c43
        private const val CMD_WRTE = 0x45545257

        private const val ADB_VERSION = 0x01000000
        private const val MAX_DATA_REQUEST = 256 * 1024

        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3

        private val EMPTY_BYTES = ByteArray(0)
        private val EOF_MARKER = ByteArray(0)

        fun findAdbInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == ADB_CLASS &&
                    iface.interfaceSubclass == ADB_SUBCLASS &&
                    iface.interfaceProtocol == ADB_PROTOCOL
                ) {
                    return iface
                }
            }
            return null
        }

        @Throws(IOException::class)
        fun connect(
            usbManager: UsbManager,
            device: UsbDevice,
            keyManager: AdbKeyManager
        ): UsbAdbClient {
            keyManager.ensureLoaded()
            val adbIface = findAdbInterface(device)
                ?: throw IOException("El dispositivo USB no expone interfaz ADB. Activa Depuración USB en el teléfono.")

            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null
            for (i in 0 until adbIface.endpointCount) {
                val ep = adbIface.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep
                    else if (ep.direction == UsbConstants.USB_DIR_OUT) epOut = ep
                }
            }
            if (epIn == null || epOut == null) {
                throw IOException("No se encontraron endpoints USB bulk para ADB")
            }

            val conn = usbManager.openDevice(device)
                ?: throw IOException("Sin permiso USB para abrir ${device.productName ?: device.deviceName}")

            if (!conn.claimInterface(adbIface, true)) {
                conn.close()
                throw IOException("No se pudo reclamar la interfaz USB ADB (¿otra app la está usando?)")
            }

            try {
                // Drain any stale buffered packets
                val drainBuf = ByteArray(epIn.maxPacketSize.coerceAtLeast(512))
                for (i in 0 until 4) {
                    val n = conn.bulkTransfer(epIn, drainBuf, drainBuf.size, 40)
                    if (n <= 0) break
                }

                // Send CNXN handshake
                val hostIdentity = "host::\u0000".toByteArray(StandardCharsets.UTF_8)
                writePacketLocked(conn, epOut, CMD_CNXN, ADB_VERSION, MAX_DATA_REQUEST, hostIdentity)

                var sentSignature = false
                var sentPublicKey = false
                val deadline = System.currentTimeMillis() + 35_000L

                while (System.currentTimeMillis() < deadline) {
                    val packet = readPacket(conn, epIn, timeoutMs = 2000) ?: continue
                    when (packet.command) {
                        CMD_CNXN -> {
                            val negotiatedMax = packet.arg1.coerceIn(4096, 1024 * 1024)
                            val label = device.productName?.takeIf { it.isNotBlank() }
                                ?: "USB ${device.deviceName}"
                            return UsbAdbClient(conn, adbIface, epIn, epOut, negotiatedMax, label)
                        }

                        CMD_AUTH -> {
                            if (packet.arg0 == AUTH_TOKEN) {
                                if (!sentSignature) {
                                    sentSignature = true
                                    val signature = keyManager.signToken(packet.payload)
                                    writePacketLocked(conn, epOut, CMD_AUTH, AUTH_SIGNATURE, 0, signature)
                                } else if (!sentPublicKey) {
                                    sentPublicKey = true
                                    val pubKey = keyManager.getAdbEncodedPublicKey()
                                    writePacketLocked(conn, epOut, CMD_AUTH, AUTH_RSAPUBLICKEY, 0, pubKey)
                                }
                            }
                        }
                    }
                }
                throw IOException("Tiempo de espera agotado. Acepta el diálogo «Permitir depuración USB» en tu teléfono.")
            } catch (e: Exception) {
                try {
                    conn.releaseInterface(adbIface)
                } catch (_: Exception) {
                }
                try {
                    conn.close()
                } catch (_: Exception) {
                }
                if (e is IOException) throw e
                throw IOException("Error en handshake USB ADB: ${e.message}", e)
            }
        }

        private fun checksum(payload: ByteArray): Int {
            var sum = 0
            for (b in payload) {
                sum += (b.toInt() and 0xFF)
            }
            return sum
        }

        @Throws(IOException::class)
        private fun writePacketLocked(
            conn: UsbDeviceConnection,
            epOut: UsbEndpoint,
            command: Int,
            arg0: Int,
            arg1: Int,
            payload: ByteArray
        ) {
            val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            header.putInt(command)
            header.putInt(arg0)
            header.putInt(arg1)
            header.putInt(payload.size)
            header.putInt(checksum(payload))
            header.putInt(command xor -1)
            val headerBytes = header.array()

            bulkWriteFully(conn, epOut, headerBytes, headerBytes.size)
            if (payload.isNotEmpty()) {
                bulkWriteFully(conn, epOut, payload, payload.size)
                // USB ZLP when payload is an exact multiple of maxPacketSize
                if (epOut.maxPacketSize > 0 && payload.size % epOut.maxPacketSize == 0) {
                    conn.bulkTransfer(epOut, EMPTY_BYTES, 0, 1000)
                }
            }
        }

        @Throws(IOException::class)
        private fun bulkWriteFully(
            conn: UsbDeviceConnection,
            epOut: UsbEndpoint,
            data: ByteArray,
            length: Int
        ) {
            var offset = 0
            while (offset < length) {
                val chunk = minOf(16384, length - offset)
                var written = -1
                var attempts = 0
                while (attempts < 3) {
                    written = conn.bulkTransfer(epOut, data, offset, chunk, 5000)
                    if (written >= 0) break
                    attempts++
                    try {
                        Thread.sleep(60L * attempts)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                if (written < 0) {
                    throw IOException(
                        "USB bulk write failed (code $written). Si tienes adb abierto en la terminal Linux o el cable ocupado, cierra adb o usa Depuración inalámbrica Wi-Fi."
                    )
                }
                offset += written
            }
        }

        @Throws(IOException::class)
        private fun readPacket(
            conn: UsbDeviceConnection,
            epIn: UsbEndpoint,
            timeoutMs: Int
        ): AdbPacket? {
            val headerBytes = ByteArray(24)
            val headerRead = conn.bulkTransfer(epIn, headerBytes, 24, timeoutMs)
            if (headerRead < 0) {
                // Normal timeout while idle
                return null
            }
            if (headerRead == 0) {
                return null
            }
            if (headerRead < 24) {
                var off = headerRead
                while (off < 24) {
                    val n = conn.bulkTransfer(epIn, headerBytes, off, 24 - off, 3000)
                    if (n <= 0) throw IOException("Truncated USB ADB header ($off/24)")
                    off += n
                }
            }

            val bb = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
            val command = bb.int
            val arg0 = bb.int
            val arg1 = bb.int
            val dataLen = bb.int
            bb.int // checksum
            val magic = bb.int

            if (magic != (command xor -1)) {
                throw IOException("Invalid USB ADB magic for command 0x${command.toString(16)}")
            }
            if (dataLen < 0 || dataLen > 2 * 1024 * 1024) {
                throw IOException("Invalid USB ADB payload length: $dataLen")
            }

            val payload = ByteArray(dataLen)
            var off = 0
            while (off < dataLen) {
                val chunk = minOf(16384, dataLen - off)
                val n = conn.bulkTransfer(epIn, payload, off, chunk, 5000)
                if (n < 0) throw IOException("USB bulk payload read failed ($off/$dataLen)")
                if (n == 0) continue
                off += n
            }
            return AdbPacket(command, arg0, arg1, payload)
        }
    }
}
