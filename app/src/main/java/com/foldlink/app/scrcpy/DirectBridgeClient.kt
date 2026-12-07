package com.foldlink.app.scrcpy

import android.content.Context
import com.foldlink.app.adb.AdbChannel
import com.foldlink.app.adb.AdbClient
import com.foldlink.app.util.DiagnosticLogBuffer
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Manages FoldLink's Direct LAN TCP Bridge (`foldlink-bridge.dex`) on Wi-Fi connections.
 *
 * Instead of multiplexing video, audio, and touch/scroll control over a single stop-and-wait
 * TLSv1.3 ADB socket, each scrcpy stream gets its own dedicated raw LAN TCP socket with:
 * - TCP_NODELAY (zero Nagle delay)
 * - IPTOS_LOWDELAY (Wi-Fi WMM low-latency queue)
 * - 128-bit one-time session token authentication
 * - Automatic zero-friction fallback to ADB streams if direct LAN TCP is unreachable.
 */
object DirectBridgeClient {

    private const val TAG = "DirectBridge"
    private const val ASSET_NAME = "foldlink-bridge.dex"
    private const val REMOTE_PATH = "/data/local/tmp/foldlink-bridge-v1.dex"
    private const val IPTOS_LOWDELAY = 0x10
    private val secureRandom = SecureRandom()
    private val deployLock = Any()

    class DirectTcpChannel(private val socket: Socket) : AdbChannel {
        override val inputStream: InputStream = socket.getInputStream()
        override val outputStream: OutputStream = socket.getOutputStream()
        override val isClosed: Boolean
            get() = socket.isClosed

        override fun close() {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    class DirectBridgeBundle(
        val bridgeShellChannel: AdbChannel,
        val channels: List<AdbChannel>,
        val port: Int
    ) : Closeable {
        override fun close() {
            channels.forEach {
                try {
                    it.close()
                } catch (_: Exception) {
                }
            }
            try {
                bridgeShellChannel.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Attempts to open `channelCount` direct raw LAN TCP channels to `scrcpy_<scidHex>` on the phone.
     * Channel 0 reads and verifies scrcpy's dummy byte before returning.
     * Returns null on any failure so callers seamlessly fall back to standard ADB tunneling.
     */
    fun tryOpenDirectChannels(
        context: Context,
        adbClient: AdbClient,
        phoneIp: String?,
        scidHex: String,
        channelCount: Int
    ): DirectBridgeBundle? {
        val cleanIp = phoneIp?.trim()
        if (cleanIp.isNullOrBlank() || !cleanIp.contains('.')) return null

        var shellCh: AdbChannel? = null
        val opened = mutableListOf<DirectTcpChannel>()
        try {
            ensureBridgeDeployed(context, adbClient)
            val tokenHex = generateTokenHex()
            val cmd = "CLASSPATH=$REMOTE_PATH app_process / com.foldlink.bridge.DirectBridge $scidHex $tokenHex $channelCount"
            shellCh = adbClient.openStream("shell:$cmd")

            val port = readBridgePortWithTimeout(shellCh, timeoutMs = 2_800L)
                ?: throw IOException("No se recibió puerto de DirectBridge")

            val tokenBytes = tokenHex.toByteArray(StandardCharsets.US_ASCII)
            for (idx in 0 until channelCount) {
                val sock = Socket()
                try {
                    sock.setPerformancePreferences(0, 2, 1)
                    sock.tcpNoDelay = true
                    sock.keepAlive = true
                    sock.trafficClass = IPTOS_LOWDELAY
                    if (idx == 0) {
                        sock.receiveBufferSize = 256 * 1024
                        sock.sendBufferSize = 32 * 1024
                    } else {
                        sock.receiveBufferSize = 32 * 1024
                        sock.sendBufferSize = 32 * 1024
                    }
                    sock.connect(InetSocketAddress(cleanIp, port), 1_200)
                    sock.outputStream.write(tokenBytes)
                    sock.outputStream.flush()

                    if (idx == 0) {
                        // Confirm scrcpy-server accepted channel 0 and sent dummy byte
                        sock.soTimeout = 6_500
                        val dummy = sock.inputStream.read()
                        if (dummy < 0) {
                            throw IOException("DirectBridge channel 0 closed before dummy byte")
                        }
                        sock.soTimeout = 0
                    }
                    opened.add(DirectTcpChannel(sock))
                } catch (e: Exception) {
                    try {
                        sock.close()
                    } catch (_: Exception) {
                    }
                    throw e
                }
            }

            DiagnosticLogBuffer.i(
                TAG,
                "⚡ LAN Direct TCP activo -> $cleanIp:$port ($channelCount canales, sin cuello ADB)"
            )
            return DirectBridgeBundle(shellCh, opened, port)
        } catch (e: Exception) {
            DiagnosticLogBuffer.w(TAG, "LAN Direct fallback a ADB (${e.message})")
            opened.forEach { it.close() }
            try {
                shellCh?.close()
            } catch (_: Exception) {
            }
            return null
        }
    }

    @Throws(IOException::class)
    private fun ensureBridgeDeployed(context: Context, adbClient: AdbClient) {
        synchronized(deployLock) {
            val dexBytes = context.assets.open(ASSET_NAME).use { it.readBytes() }
            val expectedSize = dexBytes.size.toString()
            val remoteCheck = try {
                adbClient.shell("stat -c %s $REMOTE_PATH 2>/dev/null || wc -c < $REMOTE_PATH 2>/dev/null").trim()
            } catch (_: Exception) {
                ""
            }
            if (remoteCheck == expectedSize) {
                return
            }
            try {
                adbClient.shell("rm -f $REMOTE_PATH 2>/dev/null")
            } catch (_: Exception) {
            }
            adbClient.pushFile(dexBytes, REMOTE_PATH, mode = 0b100100100) // 0444 read-only for Android 14–17
            try {
                adbClient.shell("chmod 0444 $REMOTE_PATH 2>/dev/null")
            } catch (_: Exception) {
            }
            DiagnosticLogBuffer.i(TAG, "DirectBridge desplegado ($expectedSize bytes, modo 0444)")
        }
    }

    private fun readBridgePortWithTimeout(shellCh: AdbChannel, timeoutMs: Long): Int? {
        val exec = Executors.newSingleThreadExecutor { r ->
            Thread(r, "FoldLink-BridgePortRead").apply { isDaemon = true }
        }
        val future = exec.submit(Callable<Int?> {
            val reader = BufferedReader(InputStreamReader(shellCh.inputStream, StandardCharsets.UTF_8))
            while (true) {
                val line = reader.readLine() ?: return@Callable null
                val trimmed = line.trim()
                if (trimmed.startsWith("FOLDLINK_BRIDGE_PORT=")) {
                    return@Callable trimmed.substringAfter("FOLDLINK_BRIDGE_PORT=").toIntOrNull()
                }
                if (trimmed.startsWith("FOLDLINK_BRIDGE_ERR=")) {
                    throw IOException(trimmed)
                }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            future.cancel(true)
            null
        } finally {
            exec.shutdownNow()
        }
    }

    private fun generateTokenHex(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }
}
