package com.example.sync

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class SyncActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { SyncScreen() }
                UpdatePrompt("symbian-sync.apk")
            }
        }
    }
}

private fun qr(text: String, px: Int = 600): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, px, px, mapOf(EncodeHintType.MARGIN to 1))
    val b = Bitmap.createBitmap(px, px, Bitmap.Config.RGB_565)
    for (y in 0 until px) for (x in 0 until px) b.setPixel(x, y, if (m[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
    return b
}

@Composable
private fun SyncScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val perms = buildList { add(Manifest.permission.READ_SMS); add(Manifest.permission.RECEIVE_SMS); add(Manifest.permission.READ_CALL_LOG) }
    fun granted() = perms.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
    var ok by remember { mutableStateOf(granted()) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { ok = granted(); if (ok) Sync.schedule(ctx) }
    LaunchedEffect(Unit) { if (ok) Sync.schedule(ctx) else ask.launch(perms.toTypedArray()) }

    var qrText by remember { mutableStateOf(Sync.qrText(ctx)) }
    val qrBmp = remember(qrText) { qr(qrText) }
    var result by remember { mutableStateOf(Sync.prefs(ctx).getString("result", null)) }
    var last by remember { mutableLongStateOf(Sync.prefs(ctx).getLong("lastSync", 0)) }
    val prog by Sync.progress.collectAsState()
    val busy = prog != null
    var calls by remember { mutableStateOf(Sync.syncCalls(ctx)) }
    var confirmNew by remember { mutableStateOf(false) }
    // Pick up results of background syncs while the screen is open.
    LaunchedEffect(Unit) { while (true) { delay(2000); if (Sync.progress.value == null) { result = Sync.prefs(ctx).getString("result", null); last = Sync.prefs(ctx).getLong("lastSync", 0) } } }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).systemBarsPadding().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Symbian Sync", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text("Sends this phone's texts and calls to the Symbian launcher on your other phone, over Wi-Fi.", fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, bottom = 16.dp))

        if (!ok) {
            Button({ ask.launch(perms.toTypedArray()) }) { Text("Allow access to texts and calls") }
            Spacer(Modifier.height(16.dp))
        }

        Text("1. On the Dumber: Settings › Phone Sync › Pair", fontSize = 15.sp, modifier = Modifier.fillMaxWidth())
        Text("2. Scan this code with it", fontSize = 15.sp, modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp))
        Image(qrBmp.asImageBitmap(), "Pairing code", Modifier.size(240.dp).clip(RoundedCornerShape(8.dp)).background(Color.White).padding(8.dp),
            filterQuality = FilterQuality.None)
        Text("Keep this code private: it is the key that protects your messages.", fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))

        Spacer(Modifier.height(20.dp))
        Button(onClick = {
            // Runs as background work, so it carries on if you leave the app.
            Sync.syncNow(ctx, 0, androidx.work.ExistingWorkPolicy.KEEP)
            Sync.progress.value = Sync.Progress("Starting", 0, 0, null)
        }, enabled = ok && !busy, modifier = Modifier.fillMaxWidth()) { Text(if (busy) "Syncing…" else "Sync now") }
        prog?.let { pr ->
            Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                if (pr.total > 0) LinearProgressIndicator(progress = { pr.done.toFloat() / pr.total }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                val left = pr.secondsLeft?.let { s -> if (s >= 90) " · about ${(s + 30) / 60} min left" else if (s > 5) " · about $s s left" else " · almost done" } ?: ""
                Text(if (pr.total > 0) "${pr.step}: ${pr.done} of ${pr.total}$left" else "${pr.step}…", fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
                Text("You can leave the app — it keeps going.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        Card(Modifier.fillMaxWidth().padding(top = 12.dp)) {
            Column(Modifier.padding(14.dp)) {
                Text(if (last > 0) "Last sync: " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(last)) else "Not synced yet", fontWeight = FontWeight.Bold)
                result?.let { Text(it, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp)) }
            }
        }

        var manual by remember { mutableStateOf(Sync.manualAddress(ctx)) }
        OutlinedTextField(manual, { manual = it; Sync.setManualAddress(ctx, it) }, Modifier.fillMaxWidth().padding(top = 12.dp),
            label = { Text("Dumber's address (optional)") }, placeholder = { Text("e.g. 192.168.1.23 — shown on the Dumber") }, singleLine = true)

        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Also send call history", Modifier.weight(1f))
            Switch(calls, { calls = it; Sync.prefs(ctx).edit().putBoolean("calls", it).apply() })
        }

        Text("Syncs by itself when a text arrives or is sent, when a call ends, and every 15 minutes on Wi-Fi. " +
            "Only SMS are sent — chat (RCS) messages are kept inside Google Messages and can't be read by other apps.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp))

        TextButton({ confirmNew = true }, Modifier.padding(top = 8.dp)) { Text("Make a new pairing code") }
    }

    if (confirmNew) AlertDialog(
        onDismissRequest = { confirmNew = false },
        title = { Text("New pairing code?") },
        text = { Text("The Dumber will stop receiving until you scan the new code with it.") },
        confirmButton = { TextButton({ Sync.newKey(ctx); qrText = Sync.qrText(ctx); confirmNew = false }) { Text("Make new code") } },
        dismissButton = { TextButton({ confirmNew = false }) { Text("Cancel") } }
    )
}
