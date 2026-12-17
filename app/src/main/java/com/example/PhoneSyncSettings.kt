package com.example

import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.text.DateFormat
import java.util.Date

/** Settings › Phone sync: pair with the Companion app on another phone and see how syncing goes. */
@Composable
fun SettingsPhoneSync(haptic: androidx.compose.ui.hapticfeedback.HapticFeedback) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { PhoneSync.start(context); PhoneSync.refreshStatus(context) }
    val st by PhoneSync.status.collectAsState()
    var scanning by remember { mutableStateOf(false) }
    val perms = arrayOf(android.Manifest.permission.READ_SMS, android.Manifest.permission.READ_CALL_LOG, android.Manifest.permission.WRITE_CALL_LOG)
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { scanning = true }
    fun missing() = perms.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }

    LazyColumn {
        item {
            if (!st.paired) {
                SettingsMenuItem("Pair with other phone (scan its QR code)", Icons.Default.ChevronRight, haptic, isFirst = true) {
                    val m = missing(); if (m.isEmpty()) scanning = true else ask.launch(m.toTypedArray())
                }
                SettingsSectionHeader("How it works")
                Note("For two phones with the same number. Install Symbian Sync (symbian-sync.apk) on the other phone and open it. It shows a QR code — choose Pair above and scan it.")
                Note("After that the other phone sends its texts and calls here whenever both phones are on the same Wi-Fi. They appear in this phone's message threads (Google Messages too), call log and Desktop Mode.")
            } else {
                SettingsMenuItem("Paired with ${st.peerName.ifBlank { "other phone" }}", null, haptic, isFirst = true) {}
                SettingsSectionHeader("Status")
                Note(if (st.running) "Listening on Wi-Fi" + (wifiIp(context)?.let { " — address $it" } ?: " — but this phone is not on Wi-Fi now. Connect both phones to the same Wi-Fi, or this one to the other's hotspot.") else "Not running — open this page again to restart it")
                Note(if (st.lastSync > 0) "Last sync: ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(st.lastSync))}" else "No sync yet — open Symbian Sync on the other phone and press Sync now")
                Note("Added so far: ${st.smsImported} texts, ${st.callsImported} calls")
                st.lastError?.let { Note(it, warn = true) }
                if (st.smsBlocked) {
                    SettingsSectionHeader("Texts need one-time setup")
                    Note("Android only lets the main texting app add messages. Connect this phone to the PC with USB and run enable-phone-sync.bat once (it gives the launcher that permission). Texts that were held back come through on the next sync.", warn = true)
                }
                if (st.callsBlocked) {
                    Note("Calls could not be added: allow Call log for the launcher in Android Settings › Apps.", warn = true)
                }
                SettingsSectionHeader("")
                SettingsMenuItem("Pair again", Icons.Default.ChevronRight, haptic) {
                    val m = missing(); if (m.isEmpty()) scanning = true else ask.launch(m.toTypedArray())
                }
                SettingsMenuItem("Unpair", Icons.Default.ChevronRight, haptic) { PhoneSync.unpair(context) }
            }
        }
    }

    if (scanning) WalletScannerDialog(
        title = "Scan the code on the other phone",
        onResult = { r ->
            scanning = false
            val ok = PhoneSync.pair(context, r.rawText)
            Toast.makeText(context, if (ok) "Paired" else "That isn't a Symbian Sync code", Toast.LENGTH_SHORT).show()
        },
        onPickPhoto = { scanning = false },
        onDismiss = { scanning = false }
    )
}

@Composable
private fun Note(text: String, warn: Boolean = false) = Text(
    text, color = if (warn) Color(0xFFFFC56A) else Color(0xFFDDDDDD), fontSize = 15.sp,
    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
)

/** This phone's address on Wi-Fi or its own hotspot (not mobile data), for typing into Symbian Sync. */
fun wifiIp(c: android.content.Context): String? = try {
    java.net.NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && Regex("^(wlan|swlan|ap|softap|wifi|eth|rndis|usb|ncm)").containsMatchIn(it.name) }
        .flatMap { it.inetAddresses.toList() }.filterIsInstance<java.net.Inet4Address>().firstOrNull()?.hostAddress
} catch (_: Exception) { null }
