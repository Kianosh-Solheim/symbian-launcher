package com.example

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.provider.CallLog
import android.telephony.PhoneNumberUtils
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Receives texts and call history from the Companion app on another phone (same number, e.g. a twin SIM)
 * over the local Wi-Fi, and adds them to this phone's own message store and call log, so threads in
 * Google Messages, the dialer and Desktop Mode include replies sent from the other phone.
 *
 * Pairing: the Companion shows a QR code holding a random 256-bit key; this phone scans it.
 * Every request and reply is AES-GCM encrypted with that key. The other phone finds this one
 * through Wi-Fi service discovery (NSD), matching a short fingerprint of the key.
 */
object PhoneSync {
    const val PORT = 48721
    private const val SERVICE_TYPE = "_symbiansync._tcp."
    private const val PREFS = "phone_sync"

    data class Status(
        val paired: Boolean = false,
        val peerName: String = "",
        val running: Boolean = false,
        val lastSync: Long = 0,
        val smsImported: Int = 0,
        val callsImported: Int = 0,
        val smsBlocked: Boolean = false,
        val callsBlocked: Boolean = false,
        val lastError: String? = null,
    )
    val status = MutableStateFlow(Status())

    private var server: ServerSocket? = null
    private var nsd: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private val pool = Executors.newFixedThreadPool(2)
    private lateinit var app: Context

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun key(c: Context): ByteArray? = prefs(c).getString("key", null)?.let { Base64.decode(it, Base64.NO_WRAP or Base64.URL_SAFE) }
    fun fingerprint(key: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(key).take(4).joinToString("") { "%02x".format(it) }

    fun refreshStatus(c: Context) {
        val p = prefs(c)
        status.value = Status(
            paired = key(c) != null, peerName = p.getString("peer", "") ?: "", running = server != null,
            lastSync = p.getLong("lastSync", 0), smsImported = p.getInt("smsCount", 0), callsImported = p.getInt("callCount", 0),
            smsBlocked = p.getBoolean("smsBlocked", false), callsBlocked = p.getBoolean("callsBlocked", false),
            lastError = p.getString("lastError", null)
        )
    }

    /** Called at app start: runs the receiver if a phone is paired. */
    fun start(c: Context) {
        app = c.applicationContext
        refreshStatus(app)
        val k = key(app) ?: return
        if (server != null) return
        try {
            val ss = ServerSocket(PORT)
            server = ss
            Thread({ acceptLoop(ss) }, "phone-sync").apply { isDaemon = true }.start()
            register(fingerprint(k))
        } catch (e: Exception) {
            prefs(app).edit().putString("lastError", "Could not start: ${e.message}").apply()
        }
        refreshStatus(app)
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) { }
        server = null
        try { nsdListener?.let { nsd?.unregisterService(it) } } catch (_: Exception) { }
        nsdListener = null
        if (::app.isInitialized) refreshStatus(app)
    }

    /** Text from the Companion's QR code: symbiansync:1:<key>:<device name> */
    fun pair(c: Context, qr: String): Boolean {
        val parts = qr.trim().split(':', limit = 4)
        if (parts.size < 3 || parts[0] != "symbiansync") return false
        val k = try { Base64.decode(parts[2], Base64.NO_WRAP or Base64.URL_SAFE) } catch (_: Exception) { return false }
        if (k.size != 32) return false
        stop()
        prefs(c).edit().clear().putString("key", parts[2]).putString("peer", parts.getOrNull(3) ?: "Other phone").apply()
        start(c)
        return true
    }

    fun unpair(c: Context) { stop(); prefs(c).edit().clear().apply(); refreshStatus(c) }

    private fun register(fp: String) {
        val m = app.getSystemService(Context.NSD_SERVICE) as NsdManager
        nsd = m
        val info = NsdServiceInfo().apply {
            serviceName = "SymbianSync-$fp"; serviceType = SERVICE_TYPE; port = PORT
            setAttribute("fp", fp)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        nsdListener = l
        try { m.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) } catch (_: Exception) { }
    }

    // ───────────────────────── tiny HTTP ─────────────────────────

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (_: Exception) { break }
            pool.execute { handle(s) }
        }
    }

    private fun handle(s: Socket) { s.use { sock -> handleInner(sock) } }

    private fun handleInner(sock: Socket) {
        try {
            sock.soTimeout = 30_000
            val input = BufferedInputStream(sock.getInputStream())
            val head = StringBuilder()
            var last4 = 0
            while (true) {
                val b = input.read(); if (b < 0) return
                head.append(b.toChar()); last4 = (last4 shl 8) or b
                if (last4 == 0x0D0A0D0A || head.length > 16_384) break
            }
            val lines = head.toString().split("\r\n")
            val (method, path) = lines[0].split(' ').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "/") }
            val len = lines.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
            if (len > 32 * 1024 * 1024) return
            val body = ByteArray(len); var got = 0
            while (got < len) { val n = input.read(body, got, len - got); if (n < 0) break; got += n }
            val k = key(app)
            val (code, out) = when {
                k == null -> 403 to "not paired"
                method == "GET" && path == "/ping" -> 200 to fingerprint(k)
                method == "POST" -> {
                    val req = try { JSONObject(decrypt(k, String(body))) } catch (_: Exception) { null }
                    if (req == null) 401 to "bad key" else 200 to encrypt(k, route(path, req).toString())
                }
                else -> 404 to "not found"
            }
            val bytes = out.toByteArray()
            sock.getOutputStream().apply {
                write("HTTP/1.1 $code OK\r\nContent-Type: text/plain\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(bytes); flush()
            }
        } catch (_: Exception) { }
    }

    private fun route(path: String, req: JSONObject): JSONObject = when (path) {
        "/hello" -> {
            val p = prefs(app)
            if (req.optString("name").isNotBlank()) p.edit().putString("peer", req.optString("name")).apply()
            JSONObject().put("smsAfter", p.getLong("smsMax", 0)).put("callsAfter", p.getLong("callMax", 0))
                .put("name", android.os.Build.MODEL)
        }
        "/push" -> push(req)
        else -> JSONObject().put("error", "unknown")
    }

    // ───────────────────────── import ─────────────────────────

    @Synchronized
    private fun push(req: JSONObject): JSONObject {
        val p = prefs(app)
        var smsNew = 0; var callNew = 0
        var smsBlocked = false; var callsBlocked = false
        var smsMax = p.getLong("smsMax", 0); var callMax = p.getLong("callMax", 0)
        val sms = req.optJSONArray("sms") ?: JSONArray()
        if (sms.length() > 0) {
            val r = importSmsBatch(sms); smsNew = r.first; smsBlocked = r.second
            for (i in 0 until sms.length()) smsMax = maxOf(smsMax, sms.getJSONObject(i).optLong("date"))
        }
        val calls = req.optJSONArray("calls") ?: JSONArray()
        if (calls.length() > 0) {
            val r = importCallBatch(calls); callNew = r.first; callsBlocked = r.second
            for (i in 0 until calls.length()) callMax = maxOf(callMax, calls.getJSONObject(i).optLong("date"))
        }
        val e = p.edit()
            .putInt("smsCount", p.getInt("smsCount", 0) + smsNew).putInt("callCount", p.getInt("callCount", 0) + callNew)
            .putBoolean("smsBlocked", smsBlocked).putBoolean("callsBlocked", callsBlocked)
            .putLong("lastSync", System.currentTimeMillis()).remove("lastError")
        // Only move the "seen up to" marks forward when writing worked, so blocked rows are retried later.
        if (!smsBlocked) e.putLong("smsMax", smsMax)
        if (!callsBlocked) e.putLong("callMax", callMax)
        e.apply()
        refreshStatus(app)
        return JSONObject().put("sms", smsNew).put("calls", callNew).put("smsBlocked", smsBlocked).put("callsBlocked", callsBlocked)
    }

    /**
     * Fast path: one query fetches every text already here in the batch's time span, duplicates are
     * found in memory, and the rest go in with a single bulk insert per folder.
     * Returns (added, blocked).
     */
    private fun importSmsBatch(arr: JSONArray): Pair<Int, Boolean> {
        val rows = (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optString("address").isNotBlank() && it.optLong("date") > 0 && it.optInt("type", 1) in 1..2 }
        if (rows.isEmpty()) return 0 to false
        val cr = app.contentResolver
        val lo = rows.minOf { it.optLong("date") } - 120_000; val hi = rows.maxOf { it.optLong("date") } + 120_000
        data class Have(val address: String?, val date: Long)
        val have = HashMap<String, MutableList<Have>>()
        try {
            cr.query(Uri.parse("content://sms"), arrayOf("address", "body", "date"), "date BETWEEN ? AND ?", arrayOf(lo.toString(), hi.toString()), null)?.use { c ->
                while (c.moveToNext()) have.getOrPut(c.getString(1) ?: "") { mutableListOf() } += Have(c.getString(0), c.getLong(2))
            }
        } catch (_: SecurityException) { return 0 to true }
        val fresh = rows.filter { m ->
            val body = m.optString("body"); val d = m.optLong("date"); val a = m.optString("address")
            val dup = have[body]?.any { kotlin.math.abs(it.date - d) <= 120_000 && same(it.address, a) } == true
            if (!dup) have.getOrPut(body) { mutableListOf() } += Have(a, d) // also skips repeats inside this batch
            !dup
        }
        if (fresh.isEmpty()) return 0 to false
        fun values(m: JSONObject) = ContentValues().apply {
            put("address", m.optString("address")); put("body", m.optString("body")); put("date", m.optLong("date"))
            if (m.optLong("dateSent") > 0) put("date_sent", m.optLong("dateSent"))
            put("type", m.optInt("type", 1)); put("read", 1); put("seen", 1)
        }
        fun folder(m: JSONObject) = Uri.parse(if (m.optInt("type", 1) == 1) "content://sms/inbox" else "content://sms/sent")
        // Insert the first one alone to learn whether writing is allowed at all.
        val first = fresh.first()
        try {
            val uri = cr.insert(folder(first), values(first))
            if (uri == null || uri.lastPathSegment == "0") return 0 to true
        } catch (_: Exception) { return 0 to true }
        var added = 1
        fresh.drop(1).groupBy { it.optInt("type", 1) }.forEach { (_, list) ->
            added += try { cr.bulkInsert(folder(list.first()), list.map { values(it) }.toTypedArray()) } catch (_: Exception) { 0 }
        }
        return added to false
    }

    private fun importCallBatch(arr: JSONArray): Pair<Int, Boolean> {
        val rows = (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optLong("date") > 0 }
        if (rows.isEmpty()) return 0 to false
        val cr = app.contentResolver
        val lo = rows.minOf { it.optLong("date") } - 5_000; val hi = rows.maxOf { it.optLong("date") } + 5_000
        val have = ArrayList<Pair<String?, Long>>()
        try {
            cr.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE), "${CallLog.Calls.DATE} BETWEEN ? AND ?",
                arrayOf(lo.toString(), hi.toString()), null)?.use { c -> while (c.moveToNext()) have += c.getString(0) to c.getLong(1) }
        } catch (_: SecurityException) { return 0 to true }
        val fresh = rows.filter { m ->
            val n = m.optString("number"); val d = m.optLong("date")
            val dup = have.any { kotlin.math.abs(it.second - d) <= 5_000 && (same(it.first, n) || (n.isBlank() && it.first.isNullOrBlank())) }
            if (!dup) have += n to d
            !dup
        }
        if (fresh.isEmpty()) return 0 to false
        val vals = fresh.map { m ->
            val number = m.optString("number")
            ContentValues().apply {
                put(CallLog.Calls.NUMBER, number); put(CallLog.Calls.DATE, m.optLong("date")); put(CallLog.Calls.DURATION, m.optLong("duration"))
                put(CallLog.Calls.TYPE, m.optInt("type", CallLog.Calls.INCOMING_TYPE)); put(CallLog.Calls.NEW, 0); put(CallLog.Calls.IS_READ, 1)
                if (number.isBlank()) put(CallLog.Calls.NUMBER_PRESENTATION, CallLog.Calls.PRESENTATION_RESTRICTED)
            }
        }
        return try { cr.bulkInsert(CallLog.Calls.CONTENT_URI, vals.toTypedArray()) to false } catch (_: Exception) { 0 to true }
    }

    private enum class Result { ADDED, SKIPPED, BLOCKED }

    private fun same(a: String?, b: String?) = a != null && b != null && (a == b || PhoneNumberUtils.compare(a, b))

    private fun importSms(m: JSONObject): Result {
        val address = m.optString("address"); val body = m.optString("body"); val date = m.optLong("date")
        val type = m.optInt("type", 1)
        if (address.isBlank() || date == 0L || (type != 1 && type != 2)) return Result.SKIPPED
        val cr = app.contentResolver
        // Already here? Same text to/from the same number within two minutes.
        try {
            cr.query(Uri.parse("content://sms"), arrayOf("address"), "body = ? AND date BETWEEN ? AND ?",
                arrayOf(body, (date - 120_000).toString(), (date + 120_000).toString()), null)?.use { c ->
                while (c.moveToNext()) if (same(c.getString(0), address)) return Result.SKIPPED
            }
        } catch (_: SecurityException) { return Result.BLOCKED }
        val v = ContentValues().apply {
            put("address", address); put("body", body); put("date", date)
            if (m.optLong("dateSent") > 0) put("date_sent", m.optLong("dateSent"))
            put("type", type); put("read", 1); put("seen", 1)
        }
        return try {
            val uri = cr.insert(Uri.parse(if (type == 1) "content://sms/inbox" else "content://sms/sent"), v)
            // A refused write comes back as ".../0" instead of throwing.
            if (uri == null || uri.lastPathSegment == "0") Result.BLOCKED else Result.ADDED
        } catch (_: Exception) { Result.BLOCKED }
    }

    private fun importCall(m: JSONObject): Result {
        val number = m.optString("number"); val date = m.optLong("date")
        if (date == 0L) return Result.SKIPPED
        val cr = app.contentResolver
        try {
            cr.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER), "${CallLog.Calls.DATE} BETWEEN ? AND ?",
                arrayOf((date - 5_000).toString(), (date + 5_000).toString()), null)?.use { c ->
                while (c.moveToNext()) if (same(c.getString(0), number) || (number.isBlank() && c.getString(0).isNullOrBlank())) return Result.SKIPPED
            }
        } catch (_: SecurityException) { return Result.BLOCKED }
        val v = ContentValues().apply {
            put(CallLog.Calls.NUMBER, number); put(CallLog.Calls.DATE, date); put(CallLog.Calls.DURATION, m.optLong("duration"))
            put(CallLog.Calls.TYPE, m.optInt("type", CallLog.Calls.INCOMING_TYPE)); put(CallLog.Calls.NEW, 0); put(CallLog.Calls.IS_READ, 1)
            if (number.isBlank()) put(CallLog.Calls.NUMBER_PRESENTATION, CallLog.Calls.PRESENTATION_RESTRICTED)
        }
        return try { if (cr.insert(CallLog.Calls.CONTENT_URI, v) == null) Result.BLOCKED else Result.ADDED } catch (_: Exception) { Result.BLOCKED }
    }

    // ───────────────────────── crypto ─────────────────────────

    fun encrypt(key: ByteArray, plain: String): String {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val out = ByteArrayOutputStream(); out.write(iv); out.write(c.doFinal(plain.toByteArray()))
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    fun decrypt(key: ByteArray, b64: String): String {
        val all = Base64.decode(b64.trim(), Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, all, 0, 12))
        return String(c.doFinal(all, 12, all.size - 12))
    }
}
