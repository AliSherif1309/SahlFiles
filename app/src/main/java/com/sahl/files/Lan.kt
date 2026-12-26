package com.sahl.files

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.HttpURLConnection
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Wi-Fi sharing that speaks the LocalSend v2 protocol, so Sahl Files can send to and receive from
 * the LocalSend app on Windows, Mac, Linux, iPhone and Android — plus a simple browser page
 * (address + 6-digit code) for any device without an app.
 */
object Lan {
    const val PORT = 53317
    private const val GROUP = "224.0.0.167"
    private const val MAX_FILE_BYTES = 8L * 1024 * 1024 * 1024
    private const val MAX_REQUEST_BYTES = 8L * 1024 * 1024 * 1024
    private const val MAX_SESSION_BYTES = 20L * 1024 * 1024 * 1024

    // ---------------------------------------------------------------- who am I

    fun alias(c: Context): String = c.getSharedPreferences("share", 0).getString("alias", null) ?: "Sahl · ${Build.MODEL}"
    fun setAlias(c: Context, a: String) = c.getSharedPreferences("share", 0).edit().putString("alias", a).apply()
    private fun fingerprint(c: Context): String {
        val p = c.getSharedPreferences("share", 0)
        return p.getString("fp", null) ?: UUID.randomUUID().toString().replace("-", "").also { p.edit().putString("fp", it).apply() }
    }

    fun info(c: Context, announce: Boolean? = null): JSONObject = JSONObject()
        .put("alias", alias(c)).put("version", "2.0")
        .put("deviceModel", Build.MODEL).put("deviceType", "mobile")
        .put("fingerprint", fingerprint(c)).put("port", PORT).put("protocol", "http").put("download", false)
        .apply { if (announce != null) { put("announce", announce); put("announcement", announce) } }

    fun ip(): String = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress ?: "?"
    } catch (_: Exception) { "?" }

    // ---------------------------------------------------------------- nearby devices

    class Peer(val alias: String, val ip: String, val port: Int, val https: Boolean, val type: String, val fp: String, var seen: Long = System.currentTimeMillis()) {
        val iconRes: Int get() = when (type) {
            "desktop" -> R.drawable.ic_sahl_desktop
            "web" -> R.drawable.ic_sahl_web
            "headless", "server" -> R.drawable.ic_sahl_server
            else -> R.drawable.ic_sahl_phone
        }
        fun url(path: String) = "${if (https) "https" else "http"}://$ip:$port$path"
    }

    val peers = ConcurrentHashMap<String, Peer>()
    @Volatile var onPeers: (() -> Unit)? = null

    private fun addPeer(c: Context, j: JSONObject, ip: String): Peer? {
        val fp = j.optString("fingerprint"); if (fp.isEmpty() || fp == fingerprint(c)) return null
        val p = Peer(j.optString("alias", ip), ip, j.optInt("port", PORT), j.optString("protocol", "https") == "https", j.optString("deviceType", "mobile"), fp)
        peers[fp] = p; onPeers?.invoke(); return p
    }

    // ---------------------------------------------------------------- trust (LocalSend uses self-signed certificates on the LAN)

    /** Validates that a file path shared via LAN is inside external storage / mounted volumes and never app-private data. */
    fun isAllowedSharePath(c: Context, rawPath: String): Boolean = try {
        val f = File(rawPath)
        val canon = f.canonicalPath
        val dataDir = c.applicationInfo.dataDir?.let { File(it).canonicalPath }
        val filesCanon = c.filesDir.canonicalPath
        val cacheCanon = c.cacheDir.canonicalPath
        if ((dataDir != null && (canon == dataDir || canon.startsWith("$dataDir/"))) ||
            canon == filesCanon || canon.startsWith("$filesCanon/") ||
            canon == cacheCanon || canon.startsWith("$cacheCanon/") ||
            canon.startsWith("/data/") || canon.startsWith("/proc/") || canon.startsWith("/sys/")) {
            false
        } else {
            val rootCanon = Fs.root.canonicalPath
            canon == rootCanon || canon.startsWith("$rootCanon/") || canon.startsWith("/storage/")
        }
    } catch (_: Exception) { false }

    private fun lanSslFor(expectedFp: String?): javax.net.ssl.SSLSocketFactory {
        val normalizedPin = expectedFp?.trim()?.lowercase()?.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }
        return SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull() ?: throw java.security.cert.CertificateException("Empty LAN cert chain")
                    if (normalizedPin != null) {
                        val actual = java.security.MessageDigest.getInstance("SHA-256")
                            .digest(leaf.encoded).joinToString("") { "%02x".format(it) }
                        if (!java.security.MessageDigest.isEqual(actual.toByteArray(), normalizedPin.toByteArray())) {
                            throw java.security.cert.CertificateException("LAN peer fingerprint mismatch")
                        }
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            }), SecureRandom())
        }.socketFactory
    }

    internal fun isPrivateLanHost(host: String): Boolean = try {
        val addr = InetAddress.getByName(host)
        addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isLoopbackAddress
    } catch (_: Exception) { false }

    /** Only used for private-network (192.168 / 10 / 172.16) addresses of LocalSend devices. */
    private fun connect(url: String, method: String, timeout: Int = 5000, expectedFp: String? = null): HttpURLConnection {
        val u = URL(url)
        val con = u.openConnection() as HttpURLConnection
        if (!isPrivateLanHost(u.host)) throw SecurityException("Refusing non-LAN host: ${u.host}")
        if (con is HttpsURLConnection) {
            val peerFp = expectedFp ?: peers.values.firstOrNull { it.ip == u.host }?.fp
            con.sslSocketFactory = lanSslFor(peerFp)
            con.setHostnameVerifier { host, _ -> host == u.host && isPrivateLanHost(host) }
        }
        con.requestMethod = method; con.connectTimeout = timeout; con.readTimeout = timeout
        return con
    }

    private fun postJson(url: String, body: JSONObject, timeout: Int = 5000): Pair<Int, String> {
        val con = connect(url, "POST", timeout)
        return try {
            con.doOutput = true; con.setRequestProperty("Content-Type", "application/json")
            con.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = con.responseCode
            val stream = try { if (code < 400) con.inputStream else con.errorStream } catch (_: Exception) { null }
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            code to text
        } finally {
            con.disconnect()
        }
    }

    /** Asks a device at [ip] who it is (https first, like LocalSend, then http). */
    fun probe(c: Context, ip: String, timeout: Int = 1500): Peer? {
        for (https in listOf(true, false)) try {
            val (code, text) = postJson("${if (https) "https" else "http"}://$ip:$PORT/api/localsend/v2/register", info(c), timeout)
            if (code == 200) return addPeer(c, JSONObject(text), ip)
        } catch (_: Exception) {}
        return null
    }

    /** Checks every address on this Wi-Fi (x.x.x.1–254). Blocking, ~5 s. */
    fun scan(c: Context) {
        val me = ip(); if (me == "?") return
        val base = me.substringBeforeLast('.')
        val pool = Executors.newFixedThreadPool(48)
        for (i in 1..254) { val a = "$base.$i"; if (a != me) pool.execute { probe(c, a, 700) } }
        pool.shutdown(); pool.awaitTermination(20, TimeUnit.SECONDS)
    }

    // ---------------------------------------------------------------- multicast discovery

    class Discovery(private val c: Context) {
        @Volatile private var sock: MulticastSocket? = null
        @Volatile private var stopped = false
        private val pool = Executors.newCachedThreadPool()

        fun start() {
            Thread {
                try {
                    val s = MulticastSocket(InetSocketAddress(PORT)); sock = s
                    s.joinGroup(InetAddress.getByName(GROUP))
                    announce()
                    val buf = ByteArray(8192)
                    while (!stopped && !s.isClosed) {
                        val pk = DatagramPacket(buf, buf.size); s.receive(pk)
                        val j = runCatching { JSONObject(String(pk.data, 0, pk.length)) }.getOrNull() ?: continue
                        val ip = pk.address.hostAddress ?: continue
                        val peer = addPeer(c, j, ip) ?: continue
                        if (j.optBoolean("announce", j.optBoolean("announcement", false)) && !stopped) {
                            try {
                                pool.execute {
                                    if (stopped) return@execute
                                    // answer over HTTP (LocalSend v2); fall back to a multicast reply
                                    val ok = try { postJson(peer.url("/api/localsend/v2/register"), info(c), 3000).first == 200 } catch (_: Exception) { false }
                                    if (!ok && !stopped) send(info(c, false))
                                }
                            } catch (_: java.util.concurrent.RejectedExecutionException) {}
                        }
                    }
                } catch (_: Exception) {}
            }.start()
        }

        fun announce() {
            if (stopped) return
            try {
                pool.execute {
                    try {
                        repeat(3) {
                            if (stopped || Thread.currentThread().isInterrupted) return@execute
                            send(info(c, true))
                            Thread.sleep(500)
                        }
                    } catch (_: InterruptedException) {}
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {}
        }

        private fun send(j: JSONObject) {
            if (stopped) return
            try {
                val d = j.toString().toByteArray()
                sock?.send(DatagramPacket(d, d.size, InetAddress.getByName(GROUP), PORT))
            } catch (_: Exception) {}
        }

        fun stop() {
            stopped = true
            try { sock?.close() } catch (_: Exception) {}
            pool.shutdownNow()
        }
    }

    // ---------------------------------------------------------------- sending

    class Item(val name: String, val size: Long, val mime: String, val open: () -> InputStream)

    fun fileItems(paths: List<String>): List<Item> = paths.map { File(it) }.flatMap { f ->
        if (f.isDirectory) Fs.walkFiles(f).map { (ff, rel) -> Item(rel, ff.length(), Fs.mime(ff)) { ff.inputStream() } }
        else listOf(Item(f.name, f.length(), Fs.mime(f)) { f.inputStream() })
    }

    fun uriItem(c: Context, u: Uri): Item? = try {
        var name = u.lastPathSegment ?: "file"; var size = -1L
        c.contentResolver.query(u, null, null, null, null)?.use { cur ->
            if (cur.moveToFirst()) {
                cur.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = cur.getString(it) ?: name }
                cur.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { if (!cur.isNull(it)) size = cur.getLong(it) }
            }
        }
        if (size < 0) size = c.contentResolver.openAssetFileDescriptor(u, "r")?.use { it.length } ?: -1
        if (size < 0) null else Item(name, size, c.contentResolver.getType(u) ?: Fs.mime(name)) { c.contentResolver.openInputStream(u)!! }
    } catch (_: Exception) { null }

    data class SendResult(val ok: Boolean, val message: String)

    /** Sends to a LocalSend-compatible device. Returns a structured result for the user. Blocking. */
    fun send(c: Context, peer: Peer, items: List<Item>, tick: (String, Long, Long) -> Unit): SendResult {
        val files = JSONObject(); val ids = items.mapIndexed { i, _ -> "f$i-" + UUID.randomUUID().toString().take(8) }
        items.forEachIndexed { i, it ->
            files.put(ids[i], JSONObject().put("id", ids[i]).put("fileName", it.name).put("size", it.size).put("fileType", it.mime))
        }
        tick(t("Waiting for ${peer.alias} to accept…", "بانتظار موافقة ${peer.alias}…"), 0, 1)
        val (code, text) = try { postJson(peer.url("/api/localsend/v2/prepare-upload"), JSONObject().put("info", info(c)).put("files", files), 120_000) }
                           catch (e: Exception) { return SendResult(false, t("Could not reach ${peer.alias}", "تعذّر الوصول إلى ${peer.alias}")) }
        when (code) {
            200 -> {}
            204 -> return SendResult(true, t("Nothing needed to be sent", "لا يوجد ما يلزم إرساله"))
            401, 403 -> return SendResult(false, t("${peer.alias} declined", "رفض ${peer.alias}"))
            409 -> return SendResult(false, t("${peer.alias} is busy with another transfer", "${peer.alias} مشغول بنقل آخر"))
            else -> return SendResult(false, t("Error from ${peer.alias} ($code)", "خطأ من ${peer.alias} ($code)"))
        }
        val res = JSONObject(text); val session = res.getString("sessionId"); val tokens = res.optJSONObject("files") ?: JSONObject()
        val total = items.filterIndexed { i, _ -> tokens.has(ids[i]) }.sumOf { it.size }.coerceAtLeast(1)
        var done = 0L; var sent = 0
        for ((i, it) in items.withIndex()) {
            val token = tokens.optString(ids[i]); if (token.isEmpty()) continue
            val url = peer.url("/api/localsend/v2/upload?sessionId=${enc(session)}&fileId=${enc(ids[i])}&token=${enc(token)}")
            var con: HttpURLConnection? = null
            try {
                con = connect(url, "POST", 30_000)
                con.doOutput = true; con.setFixedLengthStreamingMode(it.size)
                con.setRequestProperty("Content-Type", "application/octet-stream")
                it.open().use { inp -> con.outputStream.use { o ->
                    val buf = ByteArray(256 * 1024)
                    while (true) { val n = inp.read(buf); if (n < 0) break; o.write(buf, 0, n); done += n; tick(it.name, done, total) }
                } }
                if (con.responseCode == 200) sent++
            } catch (_: Exception) {
                var cancelCon: HttpURLConnection? = null
                try {
                    cancelCon = connect(peer.url("/api/localsend/v2/cancel?sessionId=${enc(session)}"), "POST")
                    cancelCon.doOutput = true
                    cancelCon.outputStream.use {}
                    cancelCon.responseCode
                } catch (_: Exception) {
                } finally {
                    cancelCon?.disconnect()
                }
                return SendResult(false, t("Stopped after $sent of ${items.size} files", "توقف بعد $sent من ${items.size} ملف"))
            } finally {
                con?.disconnect()
            }
        }
        return SendResult(true, t("Sent $sent files to ${peer.alias}", "تم إرسال $sent ملف إلى ${peer.alias}"))
    }

    /** A text message, shown on the other device (LocalSend "message"). */
    fun sendText(c: Context, peer: Peer, text: String): SendResult {
        val bytes = text.toByteArray()
        val files = JSONObject().put("t1", JSONObject().put("id", "t1").put("fileName", "message.txt").put("size", bytes.size).put("fileType", "text/plain").put("preview", text))
        return try {
            val (code, body) = postJson(peer.url("/api/localsend/v2/prepare-upload"), JSONObject().put("info", info(c)).put("files", files), 60_000)
            if (code == 200) {      // some versions still want the file itself
                val j = JSONObject(body); val tok = j.optJSONObject("files")?.optString("t1").orEmpty()
                if (tok.isNotEmpty()) {
                    var con: HttpURLConnection? = null
                    try {
                        con = connect(peer.url("/api/localsend/v2/upload?sessionId=${enc(j.getString("sessionId"))}&fileId=t1&token=${enc(tok)}"), "POST", 10_000)
                        con.doOutput = true; con.outputStream.use { it.write(bytes) }; con.responseCode
                    } finally {
                        con?.disconnect()
                    }
                }
            }
            if (code == 200 || code == 204) SendResult(true, t("Message sent", "تم إرسال الرسالة"))
            else SendResult(false, t("Not delivered ($code)", "لم تُسلَّم ($code)"))
        } catch (_: Exception) { SendResult(false, t("Could not reach ${peer.alias}", "تعذّر الوصول إلى ${peer.alias}")) }
    }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    // ---------------------------------------------------------------- receiving: tiny HTTP server

    /** An incoming request waiting for the user to accept. */
    class Request(val from: String, val names: List<String>, val total: Long, val text: String?) {
        val latch = CountDownLatch(1)
        @Volatile var accepted = false
        fun answer(ok: Boolean) { accepted = ok; latch.countDown() }
    }

    interface Events {
        fun ask(r: Request)                                   // show accept / decline
        fun progress(name: String, done: Long, total: Long)
        fun received(f: File)
        fun finished(count: Int, from: String)
        fun message(from: String, text: String)
    }

    class Server(private val c: Context, private val ev: Events) {
        private var ss: ServerSocket? = null
        private val pool = ThreadPoolExecutor(4, 16, 30, TimeUnit.SECONDS, ArrayBlockingQueue(32), ThreadPoolExecutor.AbortPolicy())
        val code: String = String.format("%06d", SecureRandom().nextInt(1_000_000))
        private val wrongByIp = ConcurrentHashMap<String, Pair<Int, Long>>()
        private val sessions = ConcurrentHashMap<String, Long>()
        private val qrTokens = ConcurrentHashMap<String, Long>()
        private val prepareLock = Any()
        @Volatile var webShare: List<Item> = emptyList()       // files offered to the browser page
        @Volatile var sharedClip: String = ""                 // clipboard text shared with browser page

        private class Session(val id: String, val from: String, val files: Map<String, Pair<String, String>>, var total: Long) { // fileId -> (name, token)
            @Volatile var done = 0L
            private var count = 0
            private var left = files.size
            @Volatile var last = System.currentTimeMillis()
            @Synchronized fun reserve(bytes: Long): Boolean {
                if (done + bytes > MAX_SESSION_BYTES) return false
                done += bytes
                return true
            }
            @Synchronized fun completed(): Pair<Int, Boolean> { count++; left--; return count to (left <= 0) }
        }
        @Volatile private var session: Session? = null

        private fun newBrowserToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }

        /** Mints a one-time QR login token valid for 10 minutes (consumed on first scan). */
        fun mintQrToken(): String {
            val now = System.currentTimeMillis()
            qrTokens.entries.removeIf { it.value < now }
            val tok = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            qrTokens[tok] = now + 10 * 60_000L
            return tok
        }

        private fun isRateLimited(ip: String): Boolean {
            val entry = wrongByIp[ip] ?: return false
            val (cnt, until) = entry
            if (until > 0L && System.currentTimeMillis() > until) {
                wrongByIp.remove(ip)
                return false
            }
            return cnt >= 10
        }

        private fun recordWrongCode(ip: String): Boolean {
            val prev = wrongByIp[ip]?.first ?: 0
            val next = prev + 1
            val until = if (next >= 10) System.currentTimeMillis() + 60_000L else 0L
            wrongByIp[ip] = next to until
            return next >= 10
        }

        private fun issueSession(): String {
            val now = System.currentTimeMillis()
            sessions.entries.removeIf { it.value < now }
            while (sessions.size >= 16) {
                val oldest = sessions.entries.minByOrNull { it.value }?.key ?: break
                sessions.remove(oldest)
            }
            val tok = newBrowserToken()
            sessions[tok] = now + 30 * 60_000L
            return tok
        }

        private fun hasValidSession(tok: String?): Boolean {
            if (tok.isNullOrEmpty()) return false
            val now = System.currentTimeMillis()
            val tb = tok.toByteArray()
            for ((k, exp) in sessions) {
                if (exp >= now && java.security.MessageDigest.isEqual(k.toByteArray(), tb)) return true
            }
            return false
        }

        fun start() {
            Thread {
                try {
                    val host = ip()
                    if (host == "?") return@Thread
                    val s = ServerSocket(); s.reuseAddress = true; s.bind(InetSocketAddress(InetAddress.getByName(host), PORT)); ss = s
                    while (!s.isClosed) {
                        val sock = s.accept()
                        try { pool.execute { handle(sock) } }
                        catch (_: RejectedExecutionException) { try { sock.close() } catch (_: Exception) {} }
                    }
                } catch (_: Exception) {}
            }.start()
        }

        fun stop() { try { ss?.close() } catch (_: Exception) {}; pool.shutdownNow() }

        // ---- HTTP plumbing
        private class Req(val method: String, val path: String, val q: Map<String, String>, val headers: Map<String, String>, val body: InputStream)

        private fun readLine(i: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = i.read(); if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(b.toChar()); if (sb.length > 8192) return null
            }
        }

        private fun parse(i: InputStream): Req? {
            val line = readLine(i) ?: return null
            val p = line.split(' '); if (p.size < 2) return null
            val h = HashMap<String, String>()
            var headerBytes = 0
            var headersDone = false
            var headerCount = 0
            while (headerCount < 64 && !headersDone) {
                val l = readLine(i) ?: return null
                headerBytes += l.length
                if (headerBytes > 32 * 1024) return null
                if (l.isEmpty()) headersDone = true
                else { val k = l.substringBefore(':').trim().lowercase(); h[k] = l.substringAfter(':').trim() }
                headerCount++
            }
            if (!headersDone) return null
            val path = p[1].substringBefore('?')
            val q = p[1].substringAfter('?', "").split('&').filter { it.contains('=') }
                .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            val framed: InputStream = when {
                h["transfer-encoding"]?.contains("chunked", true) == true -> Chunked(i)
                else -> Limited(i, h["content-length"]?.toLongOrNull() ?: 0L)
            }
            val bodyLimit = when (path) {
                "/api/localsend/v2/prepare-upload", "/api/localsend/v2/register", "/api/localsend/v1/register" -> 2L * 1024 * 1024
                "/web/clip" -> 1024L * 1024
                else -> MAX_REQUEST_BYTES
            }
            return Req(p[0], path, q, h, Capped(framed, bodyLimit))
        }

        private fun reply(o: OutputStream, code: Int, type: String = "application/json", body: ByteArray = ByteArray(0), cors: Boolean = false, extraHeaders: String = "") {
            val status = mapOf(200 to "OK", 204 to "No Content", 400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 409 to "Conflict", 413 to "Payload Too Large", 429 to "Too Many Requests", 500 to "Error")[code] ?: "OK"
            val corsHdr = if (cors) "Access-Control-Allow-Origin: *\r\n" else ""
            o.write("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n$corsHdr$extraHeaders\r\n".toByteArray())
            o.write(body); o.flush()
        }
        private fun json(o: OutputStream, code: Int, j: JSONObject, cors: Boolean = false) = reply(o, code, "application/json", j.toString().toByteArray(), cors)

        private fun handle(sock: Socket) {
            try {
                sock.soTimeout = 15_000
                val inp = BufferedInputStream(sock.getInputStream(), 64 * 1024); val out = sock.getOutputStream()
                val r = parse(inp) ?: return
                val ip = sock.inetAddress.hostAddress ?: ""
                val declaredSize = r.headers["content-length"]?.toLongOrNull() ?: 0L
                if (declaredSize < 0L || declaredSize > MAX_REQUEST_BYTES) { reply(out, 413); return }
                when {
                    r.path.endsWith("/info") && r.path.startsWith("/api/localsend") -> json(out, 200, info(c), cors = true)
                    r.path == "/api/localsend/v2/register" || r.path == "/api/localsend/v1/register" -> {
                        try { addPeer(c, JSONObject(r.body.readBytes().toString(Charsets.UTF_8)), ip) } catch (_: Exception) {}
                        json(out, 200, info(c), cors = true)
                    }
                    r.path == "/api/localsend/v2/prepare-upload" -> prepare(r, out, ip)
                    r.path == "/api/localsend/v2/upload" -> upload(r, out)
                    r.path == "/api/localsend/v2/cancel" -> {
                        val sid = r.q["sessionId"]
                        val cur = session
                        if (cur != null && sid != null && cur.id == sid) {
                            session = null
                            reply(out, 200, cors = true)
                        } else {
                            reply(out, 403, cors = true)
                        }
                    }
                    r.path == "/" || r.path == "/index.html" -> reply(out, 200, "text/html; charset=utf-8", WebPage.html(alias(c)).toByteArray())
                    r.path == "/web/auth" -> webAuth(r, out, ip)
                    r.path == "/web/redeem" -> webRedeem(r, out, ip)
                    r.path == "/web/list" -> webList(r, out)
                    r.path == "/web/dl" -> webDownload(r, out)
                    r.path == "/web/up" -> webUpload(r, out)
                    r.path == "/web/clip" -> webClip(r, out)
                    r.path == "/fs/info" -> fsInfo(r, out)
                    r.path == "/fs/ls" -> fsList(r, out)
                    r.path == "/fs/get" -> fsGet(r, out)
                    r.path == "/fs/thumb" -> fsThumb(r, out)
                    r.path == "/fs/zip" -> fsZip(r, out)
                    r.path == "/fs/zipsel" -> fsZipSel(r, out)
                    r.path == "/fs/put" -> fsPut(r, out)
                    r.path == "/fs/mkdir" -> fsOp(r, out) { d, _ -> File(d, Fs.cleanName(r.q["n"] ?: "")).let { it.exists() || it.mkdirs() } }
                    r.path == "/fs/rename" -> fsOp(r, out) { f, _ ->
                        val to = File(f.parentFile, Fs.cleanName(r.q["n"] ?: ""))
                        val renamed = !to.exists() && f.renameTo(to)
                        if (renamed) Fs.notifyMediaChanged(c, listOf(f, to))
                        renamed
                    }
                    r.path == "/fs/delete" -> fsOp(r, out) { f, base ->
                        val deleted = f.canonicalPath != base.canonicalPath && Trash.put(f)
                        if (deleted) Fs.notifyMediaChanged(c, listOf(f))
                        deleted
                    }
                    else -> reply(out, 404)
                }
            } catch (_: Exception) {
            } finally { try { sock.close() } catch (_: Exception) {} }
        }

        // ---- LocalSend
        private fun prepare(r: Req, out: OutputStream, ip: String) {
            synchronized(prepareLock) {
                session?.let { if (System.currentTimeMillis() - it.last > 5 * 60_000) session = null }
                if (session != null) { json(out, 409, JSONObject().put("message", "busy"), cors = true); return }
            }
            val j = JSONObject(r.body.readBytes().toString(Charsets.UTF_8))
            val inf = j.optJSONObject("info") ?: JSONObject(); val from = inf.optString("alias", ip)
            addPeer(c, inf, ip)
            val fj = j.getJSONObject("files")
            val metas = fj.keys().asSequence().map { fj.getJSONObject(it) }.toList()
            if (metas.size > 2000 || metas.any { it.optLong("size", -1L) < 0L || it.optLong("size") > MAX_FILE_BYTES }) {
                reply(out, 413, cors = true); return
            }
            // a text message: require acceptance when quickSave is off
            if (metas.size == 1 && metas[0].has("preview") && metas[0].optString("fileType").startsWith("text")) {
                val msgText = metas[0].optString("preview").take(16_000)
                if (!c.getSharedPreferences("share", 0).getBoolean("quick", false)) {
                    val req = Request(from, listOf(t("Text message", "رسالة نصية")), msgText.length.toLong(), msgText)
                    ev.ask(req)
                    if (!req.latch.await(90, TimeUnit.SECONDS) || !req.accepted) { json(out, 403, JSONObject().put("message", "declined"), cors = true); return }
                }
                ev.message(from, msgText); reply(out, 204, cors = true); return
            }
            val total = metas.sumOf { it.optLong("size") }
            if (total > MAX_SESSION_BYTES) { reply(out, 413, cors = true); return }
            val req = Request(from, metas.map { it.optString("fileName") }, total, null)
            ev.ask(req)
            if (!req.latch.await(90, TimeUnit.SECONDS) || !req.accepted) { json(out, 403, JSONObject().put("message", "declined"), cors = true); return }
            val tokens = JSONObject(); val map = HashMap<String, Pair<String, String>>()
            for (m in metas) { val tok = UUID.randomUUID().toString(); map[m.getString("id")] = m.optString("fileName", "file") to tok; tokens.put(m.getString("id"), tok) }
            val s = Session(UUID.randomUUID().toString(), from, map, total)
            synchronized(prepareLock) {
                if (session != null) { json(out, 409, JSONObject().put("message", "busy"), cors = true); return }
                session = s
            }
            json(out, 200, JSONObject().put("sessionId", s.id).put("files", tokens), cors = true)
        }

        private fun upload(r: Req, out: OutputStream) {
            val s = session
            val f = s?.files?.get(r.q["fileId"])
            if (s == null || s.id != r.q["sessionId"] || f == null || f.second != r.q["token"]) { json(out, 403, JSONObject().put("message", "invalid"), cors = true); return }
            val declared = r.headers["content-length"]?.toLongOrNull() ?: 0L
            if (declared > MAX_FILE_BYTES || s.done + declared > MAX_SESSION_BYTES) { reply(out, 413, cors = true); return }
            val target = save(f.first, r.body) { n ->
                if (session !== s || !s.reserve(n.toLong())) throw IOException("Transfer limit reached or cancelled")
                s.last = System.currentTimeMillis(); ev.progress(f.first, s.done, s.total)
            }
            if (target == null) { reply(out, 500, cors = true); return }
            val (count, finished) = s.completed()
            ev.received(target)
            reply(out, 200, cors = true)
            if (finished) { session = null; ev.finished(count, s.from) }
        }

        /** Saves under Download/Sahl Files, keeping sub-folders of a sent folder. Never overwrites. */
        private fun save(rawName: String, body: InputStream, tick: (Int) -> Unit): File? {
            var target: File? = null
            return try {
                val parts = rawName.replace('\\', '/').split('/').filter { it.isNotBlank() && it != "." && it != ".." }.map { Fs.cleanName(it) }
                var dir = Fs.received; dir.mkdirs()
                for (p in parts.dropLast(1)) { dir = File(dir, p); dir.mkdirs() }
                target = Fs.freeName(dir, parts.lastOrNull() ?: "file")
                target.outputStream().use { o ->
                    val buf = ByteArray(256 * 1024)
                    var total = 0L
                    while (true) { val n = body.read(buf); if (n < 0) break; total += n; if (total > MAX_FILE_BYTES) throw IOException("Upload exceeds limit"); o.write(buf, 0, n); tick(n) }
                }
                target
            } catch (_: Exception) {
                try { target?.delete() } catch (_: Exception) {}
                null
            }
        }

        fun c() = c

        // ---- browser file manager
        private fun rel(f: File) = f.absolutePath.removePrefix(base().absolutePath).ifEmpty { "/" }

        private fun fsInfo(r: Req, out: OutputStream) {
            if (!codeOk(r, out)) return
            val st = android.os.StatFs(Fs.root.absolutePath)
            json(out, 200, JSONObject().put("device", alias(c)).put("full", webFull(c))
                .put("free", st.availableBytes).put("total", st.totalBytes))
        }

        private fun fsList(r: Req, out: OutputStream) {
            if (!codeOk(r, out)) return
            val d = resolve(r.q["p"])?.takeIf { it.isDirectory } ?: run { reply(out, 404); return }
            val hidden = r.q["h"] == "1"
            val a = org.json.JSONArray()
            (d.listFiles() ?: emptyArray()).filter { hidden || !it.name.startsWith(".") }
                .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                .forEach { f -> a.put(JSONObject().put("n", f.name).put("d", f.isDirectory).put("s", if (f.isFile) f.length() else (f.list()?.size ?: 0)).put("m", f.lastModified())) }
            json(out, 200, JSONObject().put("path", rel(d)).put("items", a))
        }

        private fun fsGet(r: Req, out: OutputStream) {
            if (!codeOk(r, out)) return
            val f = resolve(r.q["p"])?.takeIf { it.isFile } ?: run { reply(out, 404); return }
            val len = f.length(); var start = 0L; var end = len - 1
            val range = r.headers["range"]
            var rangeValid = false
            if (range != null && range.startsWith("bytes=")) {
                val spec = range.removePrefix("bytes=").substringBefore(',').trim()
                val dash = spec.indexOf('-')
                if (dash >= 0) {
                    val a = spec.substring(0, dash).trim()
                    val b = spec.substring(dash + 1).trim()
                    if (a.isEmpty()) {
                        val suffix = b.toLongOrNull()
                        if (suffix != null && suffix > 0) {
                            start = (len - suffix).coerceAtLeast(0L)
                            rangeValid = true
                        }
                    } else {
                        val s = a.toLongOrNull()
                        val e = if (b.isEmpty()) len - 1 else b.toLongOrNull()
                        if (s != null && e != null && s >= 0 && s <= e && s < len) {
                            start = s
                            end = minOf(e, len - 1)
                            rangeValid = true
                        }
                    }
                }
            }
            val partial = rangeValid && len > 0 && start <= end
            val name = java.net.URLEncoder.encode(f.name, "UTF-8").replace("+", "%20")
            val disp = if (r.q["dl"] == "1") "attachment" else "inline"
            out.write(("HTTP/1.1 ${if (partial) "206 Partial Content" else "200 OK"}\r\nContent-Type: ${Fs.mime(f)}\r\n" +
                "Content-Length: ${if (len == 0L) 0 else end - start + 1}\r\nAccept-Ranges: bytes\r\n" +
                (if (partial) "Content-Range: bytes $start-$end/$len\r\n" else "") +
                "Content-Disposition: $disp; filename*=UTF-8''$name\r\nConnection: close\r\n\r\n").toByteArray())
            if (len > 0) java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(start); var left = end - start + 1; val buf = ByteArray(256 * 1024)
                while (left > 0) { val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) break; out.write(buf, 0, n); left -= n }
            }
            out.flush()
        }

        private fun fsThumb(r: Req, out: OutputStream) {
            if (!codeOk(r, out)) return
            val f = resolve(r.q["p"])?.takeIf { it.isFile } ?: run { reply(out, 404); return }
            val bmp = try {
                if (Fs.isVideo(f)) android.media.ThumbnailUtils.createVideoThumbnail(f, android.util.Size(240, 240), null)
                else android.media.ThumbnailUtils.createImageThumbnail(f, android.util.Size(240, 240), null)
            } catch (_: Exception) { null } ?: run { reply(out, 404); return }
            val bytes = try {
                val bo = java.io.ByteArrayOutputStream()
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, bo)
                bo.toByteArray()
            } finally {
                bmp.recycle()
            }
            reply(out, 200, "image/jpeg", bytes)
        }

        /** A folder as a zip, made on the fly. */
        private fun fsZip(r: Req, out: OutputStream) {
            if (!codeOk(r, out)) return
            val d = resolve(r.q["p"])?.takeIf { it.isDirectory } ?: run { reply(out, 404); return }
            val name = java.net.URLEncoder.encode((if (d.name.isEmpty()) "files" else d.name) + ".zip", "UTF-8").replace("+", "%20")
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Disposition: attachment; filename*=UTF-8''$name\r\nConnection: close\r\n\r\n").toByteArray())
            val visited = HashSet<String>()
            java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(out, 256 * 1024), Charsets.UTF_8).use { z ->
                val baseLen = d.absolutePath.length + 1; val buf = ByteArray(256 * 1024)
                d.walkTopDown()
                    .onEnter { dir ->
                        if (Fs.isSymlink(dir)) false
                        else visited.add(try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath })
                    }
                    .filter { it.isFile && !Fs.isSymlink(it) }
                    .forEach { f ->
                        z.putNextEntry(java.util.zip.ZipEntry(f.absolutePath.substring(baseLen)).apply { time = f.lastModified() })
                        f.inputStream().use { i -> while (true) { val n = i.read(buf); if (n < 0) break; z.write(buf, 0, n) } }
                        z.closeEntry()
                    }
            }
        }

        private fun fsPut(r: Req, out: OutputStream) {
            if (!codeOk(r, out)) return
            val d = resolve(r.q["p"])?.takeIf { it.isDirectory } ?: run { reply(out, 404); return }
            // "n" may carry sub-folders when a whole folder is uploaded ("Trip/Day 1/a.jpg")
            val parts = (r.q["n"] ?: "file").replace('\\', '/').split('/').filter { it.isNotBlank() && it != "." && it != ".." }.map { Fs.cleanName(it) }
            var dir = d
            for (sub in parts.dropLast(1)) { dir = File(dir, sub); if (!dir.exists() && !dir.mkdirs()) { reply(out, 409); return } }
            if (resolve(rel(dir)) == null) { reply(out, 403); return }
            val name = parts.lastOrNull() ?: "file"; val size = r.headers["content-length"]?.toLongOrNull() ?: 0L
            if (size > MAX_FILE_BYTES) { reply(out, 413); return }
            val target = Fs.freeName(dir, name); var done = 0L
            try {
                target.outputStream().use { o -> val buf = ByteArray(256 * 1024)
                    while (true) { val n = r.body.read(buf); if (n < 0) break; o.write(buf, 0, n); done += n; ev.progress(name, done, size) } }
            } catch (e: Exception) { target.delete(); reply(out, 500); return }
            ev.received(target)
            if (r.q["last"] == "1") ev.finished(r.q["count"]?.toIntOrNull() ?: 1, t("Browser", "المتصفح"))
            reply(out, 200, "text/plain", "ok".toByteArray())
        }

        /** Several selected files / folders from one folder, as one zip. */
        private fun fsZipSel(r: Req, out: OutputStream) {
            if (!codeOk(r, out)) return
            val d = resolve(r.q["p"])?.takeIf { it.isDirectory } ?: run { reply(out, 404); return }
            val dCanon = d.canonicalPath
            val names = try { org.json.JSONArray(r.q["names"] ?: "[]").let { a -> (0 until a.length()).map { a.getString(it) } } } catch (_: Exception) { emptyList() }
            val picked = names.mapNotNull { n ->
                if (n.contains('/') || n.contains('\\') || n == ".." || n == ".") null
                else File(d, n).takeIf { it.exists() && !Fs.isSymlink(it) && it.canonicalFile.parentFile?.canonicalPath == dCanon }
            }
            if (picked.isEmpty()) { reply(out, 404); return }
            val zipName = java.net.URLEncoder.encode((if (d.name.isEmpty()) "files" else d.name) + " (${picked.size}).zip", "UTF-8").replace("+", "%20")
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Disposition: attachment; filename*=UTF-8''$zipName\r\nConnection: close\r\n\r\n").toByteArray())
            val visited = HashSet<String>()
            var totalZipBytes = 0L
            java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(out, 256 * 1024), Charsets.UTF_8).use { z ->
                val baseLen = d.absolutePath.length + 1; val buf = ByteArray(256 * 1024)
                picked.forEach { top ->
                    top.walkTopDown()
                        .onEnter { dir ->
                            if (Fs.isSymlink(dir)) false
                            else visited.add(try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath })
                        }
                        .filter { it.isFile && !Fs.isSymlink(it) }
                        .forEach { f ->
                            z.putNextEntry(java.util.zip.ZipEntry(f.absolutePath.substring(baseLen)).apply { time = f.lastModified() })
                            f.inputStream().use { i ->
                                while (true) {
                                    val n = i.read(buf); if (n < 0) break
                                    totalZipBytes += n
                                    if (totalZipBytes > MAX_SESSION_BYTES) throw IOException("Zip stream limit exceeded")
                                    z.write(buf, 0, n)
                                }
                            }
                            z.closeEntry()
                        }
                }
            }
        }

        private fun fsOp(r: Req, out: OutputStream, op: (File, File) -> Boolean) {
            if (r.method != "POST" || r.headers["x-sahl-req"] != "1") { reply(out, 405); return }
            if (!codeOk(r, out)) return
            val f = resolve(r.q["p"]) ?: run { reply(out, 404); return }
            reply(out, if (try { op(f, base()) } catch (_: Exception) { false }) 200 else 409)
        }

        // ---- browser page
        private fun cookieToken(r: Req) = r.headers["cookie"].orEmpty().split(';').map { it.trim() }
            .firstOrNull { it.startsWith("sahl_session=") }?.substringAfter('=')

        private fun webAuth(r: Req, out: OutputStream, ip: String) {
            if (r.method == "GET") {
                if (hasValidSession(cookieToken(r))) json(out, 200, JSONObject().put("ok", true)) else reply(out, 401)
                return
            }
            if (r.method != "POST") { reply(out, 400); return }
            if (isRateLimited(ip)) { reply(out, 429); return }
            val supplied = try { r.body.readNBytes(32).toString(Charsets.UTF_8).trim() } catch (_: Exception) { "" }
            if (!java.security.MessageDigest.isEqual(supplied.toByteArray(), code.toByteArray())) {
                if (recordWrongCode(ip)) reply(out, 429) else reply(out, 401)
                return
            }
            wrongByIp.remove(ip)
            val tok = issueSession()
            reply(out, 200, body = "{\"ok\":true}".toByteArray(), extraHeaders = "Set-Cookie: sahl_session=$tok; HttpOnly; SameSite=Strict; Path=/; Max-Age=1800\r\n")
        }

        private fun webRedeem(r: Req, out: OutputStream, ip: String) {
            if (r.method != "POST") { reply(out, 405); return }
            if (isRateLimited(ip)) { reply(out, 429); return }
            val qrTok = try { r.body.readNBytes(64).toString(Charsets.UTF_8).trim() } catch (_: Exception) { "" }
            val exp = qrTokens.remove(qrTok)
            if (exp == null || exp < System.currentTimeMillis()) {
                if (recordWrongCode(ip)) reply(out, 429) else reply(out, 401)
                return
            }
            wrongByIp.remove(ip)
            val tok = issueSession()
            reply(out, 200, body = "{\"ok\":true}".toByteArray(), extraHeaders = "Set-Cookie: sahl_session=$tok; HttpOnly; SameSite=Strict; Path=/; Max-Age=1800\r\n")
        }

        private fun codeOk(r: Req, out: OutputStream): Boolean {
            if (!hasValidSession(cookieToken(r))) { reply(out, 401); return false }
            return true
        }

        private fun webList(r: Req, out: OutputStream) {
            if (!codeOk(r, out)) return
            val a = org.json.JSONArray(); webShare.forEachIndexed { i, it -> a.put(JSONObject().put("i", i).put("name", it.name).put("size", it.size)) }
            json(out, 200, JSONObject().put("device", alias(c)).put("files", a))
        }

        private fun webDownload(r: Req, out: OutputStream) {
            if (!codeOk(r, out)) return
            val it = webShare.getOrNull(r.q["i"]?.toIntOrNull() ?: -1) ?: run { reply(out, 404); return }
            val name = java.net.URLEncoder.encode(it.name.substringAfterLast('/'), "UTF-8").replace("+", "%20")
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: ${it.mime}\r\nContent-Length: ${it.size}\r\n" +
                "Content-Disposition: attachment; filename*=UTF-8''$name\r\nConnection: close\r\n\r\n").toByteArray())
            it.open().use { i -> i.copyTo(out, 256 * 1024) }; out.flush()
        }

        private fun webUpload(r: Req, out: OutputStream) {
            if (!codeOk(r, out)) return
            val name = r.q["n"] ?: "file"; val size = r.headers["content-length"]?.toLongOrNull() ?: 0L
            var done = 0L
            val f = save(name, r.body) { n -> done += n; ev.progress(name, done, size) } ?: run { reply(out, 500); return }
            ev.received(f); ev.finished(1, t("Browser", "المتصفح"))
            reply(out, 200, "text/plain", "ok".toByteArray())
        }

        private fun webClip(r: Req, out: OutputStream) {
            if (!codeOk(r, out)) return
            if (r.method == "POST") {
                val txt = r.body.readBytes().toString(Charsets.UTF_8).trim()
                if (txt.isNotEmpty()) {
                    sharedClip = txt
                    ev.message(t("Browser", "المتصفح"), txt)
                }
                reply(out, 200, "text/plain", "ok".toByteArray())
            } else {
                json(out, 200, JSONObject().put("text", sharedClip))
            }
        }

        private class Capped(private val source: InputStream, private val cap: Long) : InputStream() {
            private var count = 0L
            override fun read(): Int {
                val value = source.read()
                if (value >= 0 && ++count > cap) throw IOException("Request body exceeds limit")
                return value
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (count >= cap) {
                    if (source.read() >= 0) throw IOException("Request body exceeds limit")
                    return -1
                }
                val n = source.read(b, off, minOf(len.toLong(), cap - count).toInt())
                if (n > 0) count += n
                return n
            }
        }
    }

    // ---------------------------------------------------------------- transfer history

    class HistoryItem(val dir: String, val peer: String, val summary: String, val size: Long, val at: Long, val path: String)

    @Synchronized
    fun recordHistory(c: Context, dir: String, peer: String, summary: String, size: Long, path: String = "") {
        val p = c.getSharedPreferences("share", 0)
        val arr = try { org.json.JSONArray(p.getString("history", "[]")) } catch (_: Exception) { org.json.JSONArray() }
        val next = org.json.JSONArray()
        next.put(JSONObject().put("dir", dir).put("peer", peer).put("summary", summary)
            .put("size", size).put("at", System.currentTimeMillis()).put("path", path))
        for (i in 0 until minOf(arr.length(), 29)) next.put(arr.getJSONObject(i))
        p.edit().putString("history", next.toString()).apply()
    }

    fun history(c: Context): List<HistoryItem> = try {
        val arr = org.json.JSONArray(c.getSharedPreferences("share", 0).getString("history", "[]"))
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            HistoryItem(o.optString("dir"), o.optString("peer"), o.optString("summary"),
                o.optLong("size"), o.optLong("at"), o.optString("path"))
        }
    } catch (_: Exception) { emptyList() }

    fun clearHistory(c: Context) {
        c.getSharedPreferences("share", 0).edit().remove("history").apply()
    }

    // ---------------------------------------------------------------- browser file manager (like PlainApp)

    /** Whole phone, or only the "Received" folder (default, safer). */
    private fun Server.base(): File = if (webFull(c())) Fs.root else Fs.received.apply { mkdirs() }
    fun webFull(c: Context) = c.getSharedPreferences("share", 0).getBoolean("webfull", false)

    private fun Server.resolve(p: String?): File? {
        val base = base(); val bc = base.canonicalPath
        val f = File(base, (p ?: "").trimStart('/'))
        val cp = f.canonicalPath
        return if (cp == bc || cp.startsWith("$bc/")) f else null       // never outside the shared area
    }

    private class Limited(i: InputStream, private var left: Long) : FilterInputStream(i) {
        override fun read(): Int { if (left <= 0) return -1; val b = super.read(); if (b >= 0) left--; return b }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = super.read(b, off, minOf(len.toLong(), left).toInt()); if (n > 0) left -= n; return n
        }
    }

    internal class Chunked(private val i: InputStream) : InputStream() {
        private var left = 0L; private var done = false
        private fun next() {
            while (left == 0L && !done) {
                val sb = StringBuilder()
                while (true) {
                    val b = i.read()
                    if (b < 0) { done = true; return }
                    if (b == '\n'.code) break
                    if (sb.length >= 1024) throw IOException("Chunk header too long")
                    sb.append(b.toChar())
                }
                val line = sb.toString().trim()
                if (line.isEmpty()) continue
                val parsed = line.substringBefore(';').trim().toLongOrNull(16) ?: throw IOException("Invalid chunk size")
                if (parsed < 0L) throw IOException("Negative chunk size")
                left = parsed
                if (left == 0L) done = true
            }
        }
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            next(); if (done) return -1
            val n = i.read(b, off, minOf(len.toLong(), left).toInt()); if (n < 0) { done = true; return -1 }
            left -= n
            if (left == 0L) { i.read(); i.read() }          // CRLF after each chunk
            return n
        }
    }
}
