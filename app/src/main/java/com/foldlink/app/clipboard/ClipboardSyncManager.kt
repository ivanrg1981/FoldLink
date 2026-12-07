package com.foldlink.app.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ClipboardDirection(val label: String) {
    HOST_TO_PHONE("Host → Phone"),
    PHONE_TO_HOST("Phone → Host")
}

enum class ClipboardStatusKind {
    READY,
    SENT,
    SENT_AND_PASTED,
    RECEIVED,
    COPIED_TO_HOST
}

data class ClipboardHistoryItem(
    val id: Long,
    val text: String,
    val direction: ClipboardDirection,
    val timestampMs: Long
)

/**
 * Real-time bidirectional clipboard synchronizer between the host device and the connected Android phone.
 * Prevents echo loops and retains a 25-item local history for 1-click copy/paste.
 */
class ClipboardSyncManager(
    context: Context,
    private val onSendToPhone: (text: String, paste: Boolean) -> Unit
) {
    private val clipboardManager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    @Volatile
    var autoSyncEnabled: Boolean = true

    @Volatile
    private var lastSyncedText: String? = null

    @Volatile
    private var ignoreNextHostChange = false

    private var nextItemId = 1L

    private val _history = MutableStateFlow<List<ClipboardHistoryItem>>(emptyList())
    val history: StateFlow<List<ClipboardHistoryItem>> = _history.asStateFlow()

    private val _statusKind = MutableStateFlow(ClipboardStatusKind.READY)
    val statusKind: StateFlow<ClipboardStatusKind> = _statusKind.asStateFlow()

    private val _lastSyncStatus = MutableStateFlow<String>("Ready to sync")
    val lastSyncStatus: StateFlow<String> = _lastSyncStatus.asStateFlow()

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        if (!autoSyncEnabled) return@OnPrimaryClipChangedListener
        if (ignoreNextHostChange) {
            ignoreNextHostChange = false
            return@OnPrimaryClipChangedListener
        }
        val text = readHostClipboardText() ?: return@OnPrimaryClipChangedListener
        if (text == lastSyncedText) return@OnPrimaryClipChangedListener
        lastSyncedText = text
        recordHistory(text, ClipboardDirection.HOST_TO_PHONE)
        onSendToPhone(text, false)
        _statusKind.value = ClipboardStatusKind.SENT
        _lastSyncStatus.value = "Sent to phone"
    }

    private var registered = false

    fun start() {
        if (registered) return
        clipboardManager.addPrimaryClipChangedListener(listener)
        registered = true
    }

    fun stop() {
        if (!registered) return
        clipboardManager.removePrimaryClipChangedListener(listener)
        registered = false
    }

    fun readHostClipboardText(): String? {
        return try {
            val clip = clipboardManager.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            clip.getItemAt(0).text?.toString()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    fun onRemoteClipboardReceived(text: String) {
        if (text.isEmpty() || text == lastSyncedText) return
        lastSyncedText = text
        recordHistory(text, ClipboardDirection.PHONE_TO_HOST)
        if (autoSyncEnabled) {
            writeHostClipboardInternal(text)
            _statusKind.value = ClipboardStatusKind.RECEIVED
            _lastSyncStatus.value = "Received from phone"
        }
    }

    fun writeHostClipboard(text: String) {
        lastSyncedText = text
        writeHostClipboardInternal(text)
        _statusKind.value = ClipboardStatusKind.COPIED_TO_HOST
        _lastSyncStatus.value = "Copied to host clipboard"
    }

    fun pushTextToPhone(text: String, paste: Boolean) {
        if (text.isEmpty()) return
        lastSyncedText = text
        recordHistory(text, ClipboardDirection.HOST_TO_PHONE)
        onSendToPhone(text, paste)
        _statusKind.value = if (paste) ClipboardStatusKind.SENT_AND_PASTED else ClipboardStatusKind.SENT
        _lastSyncStatus.value = if (paste) "Sent & pasted on phone" else "Sent to phone"
    }

    fun pushCurrentHostClipboard(paste: Boolean = false): Boolean {
        val text = readHostClipboardText() ?: return false
        pushTextToPhone(text, paste)
        return true
    }

    fun clearHistory() {
        _history.value = emptyList()
    }

    private fun writeHostClipboardInternal(text: String) {
        try {
            ignoreNextHostChange = true
            clipboardManager.setPrimaryClip(ClipData.newPlainText("FoldLink", text))
        } catch (_: Exception) {
            ignoreNextHostChange = false
        }
    }

    private fun recordHistory(text: String, direction: ClipboardDirection) {
        val current = _history.value.filterNot { it.text == text && it.direction == direction }.toMutableList()
        current.add(
            0,
            ClipboardHistoryItem(
                id = nextItemId++,
                text = text,
                direction = direction,
                timestampMs = System.currentTimeMillis()
            )
        )
        _history.value = current.take(25)
    }
}
