package com.foldlink.app.scrcpy

import android.content.Context
import com.foldlink.app.adb.AdbClient
import java.io.IOException

object ScrcpyServerDeployer {
    const val SERVER_VERSION = "5.0.1"
    const val ASSET_NAME = "scrcpy-server"
    const val REMOTE_SERVER_PATH = "/data/local/tmp/scrcpy-server-foldlink-$SERVER_VERSION.jar"

    const val AGENT_ASSET_NAME = "foldlink-agent.jar"
    const val REMOTE_AGENT_PATH = "/data/local/tmp/foldlink-agent-v5.jar"

    private const val MODE_READ_ONLY = 0b100100100 // 0444 (required by Android 14–17 ART Safer DCL)

    @Volatile
    private var cachedServerBytes: ByteArray? = null

    @Volatile
    private var cachedAgentBytes: ByteArray? = null

    private fun loadAsset(
        context: Context,
        name: String,
        cache: ByteArray?,
        setCache: (ByteArray) -> Unit
    ): ByteArray {
        cache?.let { return it }
        val bytes = context.assets.open(name).use { it.readBytes() }
        setCache(bytes)
        return bytes
    }

    @Throws(IOException::class)
    fun ensureDeployed(context: Context, client: AdbClient) {
        val bytes = loadAsset(context, ASSET_NAME, cachedServerBytes) { cachedServerBytes = it }
        ensureRemoteFile(client, bytes, REMOTE_SERVER_PATH)
    }

    /**
     * Copies the deployed master scrcpy-server jar to a per-session read-only path so each
     * concurrent window can safely run with `cleanup=true` (restoring display power & stay_awake
     * on abrupt disconnect while unlinking only its own temp jar).
     */
    @Throws(IOException::class)
    fun prepareSessionServer(context: Context, client: AdbClient, scidHex: String): String {
        ensureDeployed(context, client)
        val sessionPath = "/data/local/tmp/scrcpy-run-$scidHex.jar"
        return try {
            client.shell("cp $REMOTE_SERVER_PATH $sessionPath && chmod 444 $sessionPath")
            sessionPath
        } catch (_: Exception) {
            REMOTE_SERVER_PATH
        }
    }

    @Throws(IOException::class)
    fun ensureAgentDeployed(context: Context, client: AdbClient) {
        val bytes = loadAsset(context, AGENT_ASSET_NAME, cachedAgentBytes) { cachedAgentBytes = it }
        ensureRemoteFile(client, bytes, REMOTE_AGENT_PATH)
    }

    @Throws(IOException::class)
    private fun ensureRemoteFile(client: AdbClient, bytes: ByteArray, remotePath: String) {
        val remoteSize = try {
            client.shell("stat -c %s $remotePath 2>/dev/null || ls -l $remotePath 2>/dev/null | awk '{print \$5}'")
                .trim()
                .lineSequence()
                .firstOrNull()
                ?.trim()
                ?.toIntOrNull()
        } catch (_: Exception) {
            null
        }
        if (remoteSize == bytes.size) {
            // Guarantee read-only permission even on previously pushed files (Android 14–17)
            try {
                client.shell("chmod 444 $remotePath 2>/dev/null")
            } catch (_: Exception) {
            }
            return
        }
        // Remove any prior read-only file before pushing new bytes
        try {
            client.shell("rm -f $remotePath 2>/dev/null")
        } catch (_: Exception) {
        }
        client.pushFile(bytes, remotePath, mode = MODE_READ_ONLY)
        try {
            client.shell("chmod 444 $remotePath 2>/dev/null")
        } catch (_: Exception) {
        }
    }
}
