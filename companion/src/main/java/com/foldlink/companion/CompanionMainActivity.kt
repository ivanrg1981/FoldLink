package com.foldlink.companion

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Companion app installed on the Galaxy Z Fold 8 (or any Android phone):
 * - Official PackageManager app icons
 * - Answer / Hang up / Speakerphone call control from Googlebook OS
 * - Mobile handoff ("Relevo con el móvil")
 */
class CompanionMainActivity : ComponentActivity() {

    private var resumeTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
        startBridgeService()
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF8AB4F8),
                    background = Color(0xFF12151B),
                    surface = Color(0xFF1C2029)
                )
            ) {
                val tick = resumeTick
                val s = remember(tick) { CompanionI18n.current() }
                val running by CompanionBridgeService.serviceRunning.collectAsState()
                val clients by CompanionBridgeService.connectedClientsCount.collectAsState()
                val callGranted = remember(tick) { isCallControlGranted() }
                val usageGranted = remember(tick) { isUsageAccessEnabled() }
                val ip = remember(tick) { getLocalIpv4(s.wifiNotDetected) }

                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalLayoutDirection provides
                        if (s.isRtl) androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr
                ) {
                    CompanionUi(
                        strings = s,
                        deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
                        ipAddress = ip,
                        running = running,
                        connectedClients = clients,
                        callGranted = callGranted,
                        usageGranted = usageGranted,
                        onStartStop = {
                            if (running) stopService(Intent(this, CompanionBridgeService::class.java))
                            else startBridgeService()
                        },
                        onRequestCallPermissions = {
                            requestPermissions(
                                arrayOf(
                                    Manifest.permission.READ_PHONE_STATE,
                                    Manifest.permission.ANSWER_PHONE_CALLS
                                ),
                                1002
                            )
                        },
                        onOpenUsageSettings = {
                            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        },
                        onOpenDevOptions = {
                            try {
                                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                            } catch (_: Exception) {
                            }
                        },
                        onPreviewAod = {
                            val aodIntent = Intent(this, CastAodActivity::class.java).apply {
                                putExtra(CastAodActivity.EXTRA_HOST_NAME, "FoldLink")
                                putExtra(CastAodActivity.EXTRA_STATUS_LINE, s.previewStatusLine)
                            }
                            startActivity(aodIntent)
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
        startBridgeService()
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        resumeTick++
        startBridgeService()
    }

    private fun startBridgeService() {
        val intent = Intent(this, CompanionBridgeService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun isCallControlGranted(): Boolean {
        val read = checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val answer = checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        return read && answer
    }

    @Suppress("DEPRECATION")
    private fun isUsageAccessEnabled(): Boolean {
        return try {
            val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
            } else {
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    private fun getLocalIpv4(fallback: String): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: continue
                    }
                }
            }
        } catch (_: Exception) {
        }
        return fallback
    }
}

@Composable
private fun CompanionUi(
    strings: CompanionStrings,
    deviceName: String,
    ipAddress: String,
    running: Boolean,
    connectedClients: Int,
    callGranted: Boolean,
    usageGranted: Boolean,
    onStartStop: () -> Unit,
    onRequestCallPermissions: () -> Unit,
    onOpenUsageSettings: () -> Unit,
    onOpenDevOptions: () -> Unit,
    onPreviewAod: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF12151B))
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Spacer(modifier = Modifier.height(12.dp))
        Text(strings.title, color = Color(0xFFE8EAED), fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text(
            "$deviceName • $ipAddress:${CompanionBridgeService.PORT}",
            color = Color(0xFF8AB4F8),
            fontSize = 13.sp
        )

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFF1C2029),
            border = BorderStroke(1.dp, if (connectedClients > 0) Color(0xFF34D399) else Color(0xFF343B4B)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = when {
                        connectedClients > 0 -> "${strings.connectedToHost} ($connectedClients)"
                        running -> strings.waitingConnection
                        else -> strings.serviceStopped
                    },
                    color = Color(0xFFE8EAED),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
                Button(onClick = onStartStop, modifier = Modifier.fillMaxWidth()) {
                    Text(if (running) strings.stopBridge else strings.startBridge)
                }
            }
        }

        PermissionCard(
            title = strings.callPermTitle,
            subtitle = strings.callPermSubtitle,
            granted = callGranted,
            actionLabel = if (callGranted) strings.enabledOk else strings.allowCallControl,
            onClick = onRequestCallPermissions
        )

        PermissionCard(
            title = strings.handoffTitle,
            subtitle = strings.handoffSubtitle,
            granted = usageGranted,
            actionLabel = if (usageGranted) strings.enabledOk else strings.enableUsageAccess,
            onClick = onOpenUsageSettings
        )

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFF1C2029),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(strings.aodSectionTitle, color = Color(0xFFE8EAED), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(
                    strings.aodSectionBody,
                    color = Color(0xFF9AA0A6),
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onPreviewAod) {
                        Text(strings.previewAod)
                    }
                    OutlinedButton(onClick = onOpenDevOptions) {
                        Text(strings.devOptions)
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionCard(
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF1C2029),
        border = BorderStroke(1.dp, if (granted) Color(0xFF34D399).copy(alpha = 0.5f) else Color(0xFF343B4B)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text(title, color = Color(0xFFE8EAED), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
            Text(subtitle, color = Color(0xFF9AA0A6), fontSize = 12.sp)
            OutlinedButton(onClick = onClick) {
                Text(actionLabel)
            }
        }
    }
}
