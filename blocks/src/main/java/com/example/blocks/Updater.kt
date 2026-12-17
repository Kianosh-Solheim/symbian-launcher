package com.example.blocks

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub for a newer release of this app (at most twice a day) and installs it
 * with Android's package installer after the user agrees.
 */
object Updater {
    private const val REPO = "Kianosh-Solheim/symbian-launcher"
    data class Release(val version: String, val url: String, val size: Long)

    fun current(c: Context): String = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "" } catch (_: Exception) { "" }

    private fun parts(v: String) = v.trimStart('v').split('.').map { it.toIntOrNull() ?: 0 }
    fun newer(a: String, b: String): Boolean {
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) { val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
        return false
    }

    /** Latest release that is newer than this app and has our APK, or null. */
    suspend fun check(c: Context, asset: String, force: Boolean = false): Release? = withContext(Dispatchers.IO) {
        val p = c.getSharedPreferences("updater", Context.MODE_PRIVATE)
        if (!force && System.currentTimeMillis() - p.getLong("checked", 0) < 12 * 3600_000L) return@withContext null
        try {
            val con = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
            con.setRequestProperty("Accept", "application/vnd.github+json"); con.connectTimeout = 8000; con.readTimeout = 10000
            val j = JSONObject(con.inputStream.bufferedReader().readText()); con.disconnect()
            p.edit().putLong("checked", System.currentTimeMillis()).apply()
            val tag = j.optString("tag_name")
            val assets = j.optJSONArray("assets") ?: return@withContext null
            val a = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.optString("name") == asset } ?: return@withContext null
            val cur = current(c)
            if (cur.isNotBlank() && !cur.contains("dev") && newer(tag, cur) && tag.trimStart('v') != p.getString("skip", null))
                Release(tag.trimStart('v'), a.optString("browser_download_url"), a.optLong("size")) else null
        } catch (_: Exception) { null }
    }

    fun skip(c: Context, version: String) { c.getSharedPreferences("updater", Context.MODE_PRIVATE).edit().putString("skip", version).apply() }

    /** Android asks once per app before it may install updates. */
    fun mayInstall(c: Context) = Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()
    fun askPermission(c: Context) {
        c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    suspend fun downloadAndInstall(c: Context, r: Release, progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        val f = File(c.cacheDir, "update.apk")
        var con = URL(r.url).openConnection() as HttpURLConnection
        con.instanceFollowRedirects = true; con.connectTimeout = 10000; con.readTimeout = 30000
        // GitHub redirects to its file host; follow across hosts by hand.
        var hops = 0
        while (con.responseCode in 300..399 && hops++ < 5) {
            val next = con.getHeaderField("Location"); con.disconnect()
            con = URL(next).openConnection() as HttpURLConnection; con.connectTimeout = 10000; con.readTimeout = 30000
        }
        val total = con.contentLengthLong.takeIf { it > 0 } ?: r.size
        con.inputStream.use { inp -> f.outputStream().use { out ->
            val buf = ByteArray(64 * 1024); var done = 0L; var n: Int
            while (inp.read(buf).also { n = it } > 0) { out.write(buf, 0, n); done += n; if (total > 0) progress((done * 100 / total).toInt()) }
        } }
        con.disconnect()
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(c.packageName) }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("app.apk", 0, f.length()).use { out -> f.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val intent = Intent(c, UpdateResult::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(c, id, intent, flags).intentSender)
        }
    }
}

/** Shows Android's "Do you want to update this app?" screen when the installer asks for it. */
class UpdateResult : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else i.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
            c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

/** Bump to check right away (from a "Check for updates" button). */
var updateCheckRequest by mutableIntStateOf(0)

/** Drop into an app's root UI: checks on start and offers the update. */
@Composable
fun UpdatePrompt(asset: String, forceCheck: Int = updateCheckRequest) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var release by remember { mutableStateOf<Updater.Release?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(forceCheck) {
        val r = Updater.check(ctx, asset, force = forceCheck > 0)
        if (r != null) release = r else if (forceCheck > 0) status = "You have the newest version (${Updater.current(ctx)})."
    }
    release?.let { r ->
        AlertDialog(
            onDismissRequest = { if (!busy) release = null },
            title = { Text("Update available") },
            text = { Text(status ?: "Version ${r.version} is ready (you have ${Updater.current(ctx)}). Install it now?") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    if (!Updater.mayInstall(ctx)) { status = "Allow this app to install updates, then press Install again."; Updater.askPermission(ctx); return@TextButton }
                    busy = true; status = "Downloading…"
                    scope.launch {
                        try { Updater.downloadAndInstall(ctx, r) { p -> status = "Downloading… $p%" }; status = "Installing…" }
                        catch (e: Exception) { status = "Update failed: ${e.message ?: e.javaClass.simpleName}"; busy = false }
                    }
                }) { Text(if (busy) "Please wait" else "Install") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { Updater.skip(ctx, r.version); release = null }) { Text("Not now") } }
        )
    }
    if (release == null && status != null && forceCheck > 0) AlertDialog(
        onDismissRequest = { status = null }, title = { Text("Updates") }, text = { Text(status ?: "") },
        confirmButton = { TextButton({ status = null }) { Text("OK") } }
    )
}
