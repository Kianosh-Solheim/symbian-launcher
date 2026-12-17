package com.example.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.provider.CallLog
import android.util.Base64
import androidx.work.*
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

/**
 * Sends this phone's texts and call log to the Symbian launcher on the other phone over Wi-Fi.
 * Runs when texts or calls change, every 15 minutes on Wi-Fi, and on "Sync now".
 */
object Sync {
    private const val PREFS = "sync"
    private const val PORT = 48721
    private const val SERVICE_TYPE = "_symbiansync._tcp."
    private const val BATCH = 1000

    fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Live progress for the screen; null when no sync is running. */
    data class Progress(val step: String, val done: Int, val total: Int, val secondsLeft: Int?)
    val progress = kotlinx.coroutines.flow.MutableStateFlow<Progress?>(null)

    private fun count(c: Context, uri: Uri, where: String, after: Long): Int = try {
        c.contentResolver.query(uri, arrayOf("_id"), where, arrayOf(after.toString()), null)?.use { it.count } ?: 0
    } catch (_: Exception) { 0 }

    fun key(c: Context): ByteArray {
        val p = prefs(c)
        p.getString("key", null)?.let { return Base64.decode(it, Base64.NO_WRAP or Base64.URL_SAFE) }
        return newKey(c)
    }
    fun newKey(c: Context): ByteArray {
        val k = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs(c).edit().clear().putString("key", Base64.encodeToString(k, Base64.NO_WRAP or Base64.URL_SAFE)).apply()
        return k
    }
    fun qrText(c: Context): String {
        key(c)
        val name = android.os.Build.MODEL.replace(':', ' ')
        return "symbiansync:1:${prefs(c).getString("key", "")}:$name"
    }
    fun fingerprint(k: ByteArray) = MessageDigest.getInstance("SHA-256").digest(k).take(4).joinToString("") { "%02x".format(it) }
    fun syncCalls(c: Context) = prefs(c).getBoolean("calls", true)

    // ───────────── scheduling ─────────────

    fun schedule(c: Context) {
        val wm = WorkManager.getInstance(c)
        val wifi = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()
        wm.enqueueUniquePeriodicWork("periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(wifi).build())
        armTrigger(c, ExistingWorkPolicy.KEEP)
    }

    /** Wakes up when the text or call database changes (also for messages sent from Google Messages). */
    fun armTrigger(c: Context, policy: ExistingWorkPolicy) {
        val cons = Constraints.Builder()
            .addContentUriTrigger(Uri.parse("content://sms"), true)
            .addContentUriTrigger(CallLog.Calls.CONTENT_URI, true)
            .setTriggerContentUpdateDelay(5, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(60, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(c).enqueueUniqueWork("trigger", policy, OneTimeWorkRequestBuilder<TriggerWorker>().setConstraints(cons).build())
    }

    fun syncNow(c: Context, delaySec: Long = 0, policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE) {
        WorkManager.getInstance(c).enqueueUniqueWork("sync", policy,
            OneTimeWorkRequestBuilder<SyncWorker>().setInitialDelay(delaySec, TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
    }

    // ───────────── finding the other phone ─────────────

    private suspend fun discover(c: Context, fp: String): String? {
        val nsd = c.getSystemService(Context.NSD_SERVICE) as NsdManager
        val wifi = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        val lock = wifi.createMulticastLock("symbiansync").apply { setReferenceCounted(false); acquire() }
        try {
            return withTimeout(12_000) {
                suspendCancellableCoroutine { cont ->
                    var done = false
                    var self: NsdManager.DiscoveryListener? = null
                    fun finish(v: String?) {
                        if (done) return
                        done = true
                        try { self?.let { nsd.stopServiceDiscovery(it) } } catch (_: Exception) {}
                        cont.resume(v)
                    }
                    val listener = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(t: String) {}
                        override fun onDiscoveryStopped(t: String) {}
                        override fun onStartDiscoveryFailed(t: String, e: Int) { finish(null) }
                        override fun onStopDiscoveryFailed(t: String, e: Int) {}
                        override fun onServiceLost(i: NsdServiceInfo) {}
                        override fun onServiceFound(i: NsdServiceInfo) {
                            if (!i.serviceName.contains(fp)) return
                            @Suppress("DEPRECATION")
                            nsd.resolveService(i, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(s: NsdServiceInfo, e: Int) {}
                                override fun onServiceResolved(s: NsdServiceInfo) {
                                    @Suppress("DEPRECATION")
                                    val host = s.host?.hostAddress ?: return
                                    finish((if (host.contains(':')) "[${host.substringBefore('%')}]" else host) + ":${s.port}")
                                }
                            })
                        }
                    }
                    self = listener
                    nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
                    cont.invokeOnCancellation { if (!done) { done = true; try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {} } }
                }
            }
        } catch (_: TimeoutCancellationException) { return null } finally { lock.release() }
    }

    private fun ping(addr: String, fp: String, timeout: Int = 2500): Boolean = try {
        val con = open("http://$addr/ping")
        con.connectTimeout = timeout; con.readTimeout = timeout + 500
        val ok = con.responseCode == 200 && con.inputStream.bufferedReader().readText().trim() == fp
        con.disconnect(); ok
    } catch (_: Exception) { false }

    /** Interfaces that can reach the other phone directly: Wi-Fi, hotspot, USB tethering — never mobile data. */
    private fun isLocal(name: String) = Regex("^(wlan|swlan|ap|softap|wifi|eth|rndis|usb|ncm|p2p)").containsMatchIn(name)

    /** (interface, IPv4) for every local network this phone is on, including a hotspot it is running. */
    fun localIpv4s(): List<Pair<String, java.net.Inet4Address>> = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && isLocal(it.name) }
            .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<java.net.Inet4Address>().map { ni.name to it } }
    } catch (_: Exception) { emptyList() }

    /** The Wi-Fi network object, so traffic goes over Wi-Fi even when Android prefers mobile data. */
    private var wifiNet: android.net.Network? = null
    private fun findWifi(c: Context) {
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        @Suppress("DEPRECATION")
        wifiNet = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
    }
    private fun open(url: String): HttpURLConnection {
        val u = URL(url)
        val host = u.host.trim('[', ']')
        // Addresses on a hotspot this phone runs are reached directly; others go through Wi-Fi if we have it.
        val onHotspot = localIpv4s().any { (n, ip) -> !n.startsWith("wlan") && sameSubnet(ip.hostAddress ?: "", host) }
        val net = wifiNet
        return (if (net != null && !onHotspot) net.openConnection(u) else u.openConnection()) as HttpURLConnection
    }
    private fun sameSubnet(a: String, b: String) = a.substringBeforeLast('.') == b.substringBeforeLast('.')

    /** Backup when discovery is blocked: try every address on each local network (x.x.x.1–254). */
    private suspend fun scan(c: Context, fp: String): String? = kotlinx.coroutines.coroutineScope {
        val nets = localIpv4s().map { it.second }.distinctBy { it.hostAddress?.substringBeforeLast('.') }
        if (nets.isEmpty()) return@coroutineScope null
        val gate = kotlinx.coroutines.sync.Semaphore(48)
        val found = java.util.concurrent.atomic.AtomicReference<String?>(null)
        nets.flatMap { me ->
            val b = me.address
            val prefix = "${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}."
            val self = b[3].toInt() and 255
            (1..254).filter { it != self }.map { n ->
                launch(kotlinx.coroutines.Dispatchers.IO) {
                    gate.acquire()
                    try { if (found.get() == null) { val a = "$prefix$n:$PORT"; if (ping(a, fp, 600)) found.compareAndSet(null, a) } } finally { gate.release() }
                }
            }
        }.forEach { it.join() }
        found.get()
    }

    fun manualAddress(c: Context): String = prefs(c).getString("manual", "") ?: ""
    fun setManualAddress(c: Context, a: String) { prefs(c).edit().putString("manual", a.trim()).apply() }

    private fun post(addr: String, k: ByteArray, path: String, body: JSONObject): JSONObject {
        val con = open("http://$addr$path")
        con.connectTimeout = 4000; con.readTimeout = 180_000; con.doOutput = true; con.requestMethod = "POST"
        val bytes = encrypt(k, body.toString()).toByteArray()
        con.setFixedLengthStreamingMode(bytes.size)
        con.outputStream.use { it.write(bytes) }
        if (con.responseCode != 200) throw Exception(if (con.responseCode == 401) "The other phone has a different pairing — scan the code again" else "Other phone answered ${con.responseCode}")
        val text = con.inputStream.bufferedReader().readText()
        con.disconnect()
        return JSONObject(decrypt(k, text))
    }

    // ───────────── the sync itself ─────────────

    /** Returns a one-line summary for the screen. */
    /** Always runs off the main thread (Android forbids network on it). */
    suspend fun run(c: Context): String = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runInner(c) }

    private suspend fun runInner(c: Context): String {
        val p = prefs(c)
        val k = key(c); val fp = fingerprint(k)
        progress.value = Progress("Looking for the Dumber", 0, 0, null)
        findWifi(c)
        val cached = p.getString("addr", null)
        val manual = manualAddress(c).takeIf { it.isNotBlank() }?.let { if (it.contains(':')) it else "$it:$PORT" }
        val addr = manual?.takeIf { ping(it, fp) }
            ?: cached?.takeIf { ping(it, fp) }
            ?: discover(c, fp)?.takeIf { ping(it, fp) }?.also { p.edit().putString("addr", it).apply() }
            ?: scan(c, fp)?.also { p.edit().putString("addr", it).apply() }
            ?: return fail(c, when {
                localIpv4s().isEmpty() -> "This phone isn't on Wi-Fi or running a hotspot. Both phones must be on the same Wi-Fi (or one on the other's hotspot) — mobile data can't connect them."
                manual != null -> "Couldn't reach the Dumber at $manual. Check the address on the Dumber (Settings › Phone Sync)."
                else -> "Couldn't find the Dumber on this Wi-Fi. Open Settings › Phone Sync on the Dumber to check it says \"Listening\", or type its address below."
            })
        return try {
            val hello = post(addr, k, "/hello", JSONObject().put("name", android.os.Build.MODEL))
            var smsAfter = maxOf(0, hello.optLong("smsAfter") - 3_600_000) // an hour of overlap; duplicates are skipped there
            var callsAfter = maxOf(0, hello.optLong("callsAfter") - 3_600_000)
            var sms = 0; var calls = 0; var smsBlocked = false; var callsBlocked = false
            val smsTotal = count(c, Uri.parse("content://sms"), "date > ? AND (type = 1 OR type = 2)", smsAfter)
            val callTotal = if (syncCalls(c)) count(c, CallLog.Calls.CONTENT_URI, "${CallLog.Calls.DATE} > ?", callsAfter) else 0
            val total = smsTotal + callTotal
            var done = 0
            val started = System.currentTimeMillis()
            fun report(step: String) {
                val el = (System.currentTimeMillis() - started) / 1000.0
                val left = if (done > 0 && el > 2) ((total - done) * el / done).toInt() else null
                progress.value = Progress(step, done.coerceAtMost(total), total, left)
            }
            report("Sending texts")
            while (true) {
                val batch = readSms(c, smsAfter); if (batch.length() == 0) break
                val r = post(addr, k, "/push", JSONObject().put("sms", batch))
                sms += r.optInt("sms"); if (r.optBoolean("smsBlocked")) { smsBlocked = true; break }
                smsAfter = batch.getJSONObject(batch.length() - 1).getLong("date")
                done += batch.length(); report("Sending texts")
                if (batch.length() < BATCH) break
            }
            done = smsTotal
            if (syncCalls(c)) while (true) {
                report("Sending calls")
                val batch = readCalls(c, callsAfter); if (batch.length() == 0) break
                val r = post(addr, k, "/push", JSONObject().put("calls", batch))
                calls += r.optInt("calls"); if (r.optBoolean("callsBlocked")) { callsBlocked = true; break }
                callsAfter = batch.getJSONObject(batch.length() - 1).getLong("date")
                done += batch.length(); report("Sending calls")
                if (batch.length() < BATCH) break
            }
            val msg = buildString {
                append("Synced with ${hello.optString("name", "the other phone")}: $sms new texts, $calls new calls.")
                if (smsBlocked) append(" Texts are waiting for a one-time setup on the Dumber (see Settings › Phone Sync there).")
                if (callsBlocked) append(" Calls were refused — allow Call log for the launcher on the Dumber.")
            }
            p.edit().putLong("lastSync", System.currentTimeMillis()).putString("result", msg).putBoolean("ok", true).apply()
            msg
        } catch (e: Exception) {
            p.edit().remove("addr").apply()
            fail(c, "Sync failed: " + (e.message ?: e.javaClass.simpleName))
        } finally { progress.value = null }
    }

    private fun fail(c: Context, msg: String): String { progress.value = null; prefs(c).edit().putString("result", msg).putBoolean("ok", false).apply(); return msg }

    private fun readSms(c: Context, after: Long): JSONArray {
        val out = JSONArray()
        c.contentResolver.query(Uri.parse("content://sms"), arrayOf("address", "body", "date", "date_sent", "type"),
            "date > ? AND (type = 1 OR type = 2)", arrayOf(after.toString()), "date ASC")?.use { cur ->
            while (cur.moveToNext() && out.length() < BATCH) {
                out.put(JSONObject().put("address", cur.getString(0) ?: "").put("body", cur.getString(1) ?: "")
                    .put("date", cur.getLong(2)).put("dateSent", cur.getLong(3)).put("type", cur.getInt(4)))
            }
        }
        return out
    }

    private fun readCalls(c: Context, after: Long): JSONArray {
        val out = JSONArray()
        c.contentResolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
            "${CallLog.Calls.DATE} > ?", arrayOf(after.toString()), "${CallLog.Calls.DATE} ASC")?.use { cur ->
            while (cur.moveToNext() && out.length() < BATCH) {
                out.put(JSONObject().put("number", cur.getString(0) ?: "").put("type", cur.getInt(1)).put("date", cur.getLong(2)).put("duration", cur.getLong(3)))
            }
        }
        return out
    }

    // ───────────── crypto (same as the launcher's) ─────────────

    private fun encrypt(key: ByteArray, plain: String): String {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val out = ByteArrayOutputStream(); out.write(iv); out.write(c.doFinal(plain.toByteArray()))
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
    private fun decrypt(key: ByteArray, b64: String): String {
        val all = Base64.decode(b64.trim(), Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, all, 0, 12))
        return String(c.doFinal(all, 12, all.size - 12))
    }
}

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result { Sync.run(applicationContext); return Result.success() }
}

/** Fires on database changes: queues a sync, then re-arms itself. */
class TriggerWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Sync.syncNow(applicationContext, 3)
        Sync.armTrigger(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }
}

/** A text arrived: sync shortly after it is stored. */
class SmsArrived : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { Sync.syncNow(c, 8) }
}
