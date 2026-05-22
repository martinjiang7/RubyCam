package com.example.voicecamera

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * "LAN mode" remote transfer with a per-session 4-digit PIN.
 *
 * The phone is expected to be joined to a Wi-Fi network; on [start] we launch an embedded HTTPS
 * server bound to [port] with a self-signed cert for a stable `.local` hostname (mDNS).
 * The URL is `https://<hostname>:<port>/` (bookmark-friendly); clients enter the session PIN
 * on a web login page. If no request hits the server for [idleTimeoutMs] the server auto-stops
 * the server auto-stops and an [Event.IdleTimeout] is emitted.
 *
 * On Android 9 and below the app may turn the Wi-Fi radio on for the session and off again on
 * [stop]. On Android 10+ the OS blocks that; the user gets the system Wi-Fi panel instead.
 */
class RemoteTransferManager(
    private val context: Context,
    private val rootDir: File,
    private val port: Int = LanTransferHost.HTTPS_PORT,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
) {
    data class Info(
        val serverUrl: String,
        val ipAddress: String,
        val hostname: String,
        val pin: String,
    )

    sealed interface Event {
        data class Started(val info: Info) : Event
        data class Failed(val reason: String) : Event
        /** Server stopped because the user (or another caller) called [stop]. */
        data object Stopped : Event
        /** Server auto-stopped after [idleTimeoutMs] of no traffic. */
        data object IdleTimeout : Event
        /** Server auto-stopped after too many consecutive wrong-PIN attempts. */
        data object AuthLockout : Event
        /** A "download all" zip was successfully streamed; the listed files should be removed. */
        data class FilesDelivered(val files: List<RemoteMediaFile>) : Event
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val state: AtomicReference<Info?> = AtomicReference(null)
    private var server: FileHttpServer? = null
    private var mdnsAdvertiser: LanMdnsAdvertiser? = null
    private var idleScheduler: ScheduledExecutorService? = null
    private var currentListener: ((Event) -> Unit)? = null
    /** Preserved when the server stops so Settings can still show the last session's tally. */
    private var lastSessionFailedAuthAttempts: Int = 0
    /** True if we turned the Wi-Fi radio on at session start (off again in [restoreWifiRadioIfNeeded]). */
    private var wifiRadioWasOffBeforeSession = false
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vc-remote-wifi").apply { isDaemon = true }
    }

    fun currentInfo(): Info? = state.get()
    fun isActive(): Boolean = state.get() != null

    /** Wrong-PIN attempts for the active session, or the last session if the server has stopped. */
    fun failedAuthAttempts(): Int =
        server?.totalFailedAuthAttempts ?: lastSessionFailedAuthAttempts

    fun start(listener: (Event) -> Unit) {
        if (isActive()) {
            state.get()?.let { listener(Event.Started(it)) }
            return
        }
        worker.execute {
            val ip = ensureWifiAndPickIpv4(listener) ?: return@execute
            mainHandler.post { startServerAfterWifiReady(ip, listener) }
        }
    }

    private fun startServerAfterWifiReady(ip: String, listener: (Event) -> Unit) {
        if (isActive()) {
            state.get()?.let { listener(Event.Started(it)) }
            return
        }
        val pin = generatePin()
        val hostname = LanTransferHost.hostname(context.applicationContext)
        lastSessionFailedAuthAttempts = 0
        try {
            val sslSocket = LanTlsCertificate.openServerSocket(context.applicationContext, hostname, port)
            server =
                FileHttpServer(
                    context = context.applicationContext,
                    rootDir = rootDir,
                    pin = pin,
                    hostname = hostname,
                    onFilesDelivered = { delivered ->
                        val cb = currentListener ?: return@FileHttpServer
                        mainHandler.post { cb(Event.FilesDelivered(delivered)) }
                    },
                    onAuthLockout = {
                        mainHandler.post { stopInternal(emitListener = Event.AuthLockout) }
                    },
                ).also { it.start(sslSocket) }
            val bindAddr = LanTlsCertificate.bindAddress(context.applicationContext, ip)
            mdnsAdvertiser =
                LanMdnsAdvertiser(context.applicationContext).also {
                    it.start(hostname, port, bindAddr)
                }
        } catch (e: Throwable) {
            Log.e(TAG, "HTTPS server start failed", e)
            try {
                server?.stop()
            } catch (_: Throwable) {
            }
            server = null
            mdnsAdvertiser?.stop()
            mdnsAdvertiser = null
            restoreWifiRadioIfNeeded()
            listener(Event.Failed("server error: ${e.message}"))
            return
        }
        val info =
            Info(
                serverUrl = LanTransferHost.httpsUrl(hostname, port),
                ipAddress = ip,
                hostname = hostname,
                pin = pin,
            )
        state.set(info)
        currentListener = listener
        startIdleWatcher()
        listener(Event.Started(info))
    }

    /**
     * Ensures Wi-Fi is usable and returns an IPv4 on wlan*, or `null` after posting [Event.Failed].
     * May turn the radio on (API 28-) and wait for DHCP.
     */
    private fun ensureWifiAndPickIpv4(listener: (Event) -> Unit): String? {
        pickWifiIpv4()?.let { return it }

        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm == null) {
            mainHandler.post { listener(Event.Failed(REASON_NO_WIFI)) }
            return null
        }

        if (!isWifiRadioOn(wm)) {
            val enabled =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    false
                } else {
                    enableWifiRadioBlocking(wm)
                }
            if (!enabled) {
                mainHandler.post {
                    openWifiSettingsPanel()
                    listener(Event.Failed(REASON_WIFI_PANEL))
                }
                return null
            }
            wifiRadioWasOffBeforeSession = true
            Log.i(TAG, "Wi-Fi radio enabled for remote session")
        }

        val ip = waitForWifiIpv4(WIFI_CONNECT_WAIT_MS)
        if (ip != null) return ip

        restoreWifiRadioIfNeeded()
        mainHandler.post { listener(Event.Failed(REASON_NO_WIFI)) }
        return null
    }

    private fun openWifiSettingsPanel() {
        try {
            val intent =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Intent(Settings.Panel.ACTION_WIFI)
                } else {
                    Intent(Settings.ACTION_WIFI_SETTINGS)
                }
            if (context !is android.app.Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Throwable) {
            Log.w(TAG, "Could not open Wi-Fi settings", e)
            try {
                val fallback = Intent(Settings.ACTION_WIRELESS_SETTINGS)
                if (context !is android.app.Activity) {
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
            } catch (e2: Throwable) {
                Log.w(TAG, "WIRELESS_SETTINGS fallback failed", e2)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun isWifiRadioOn(wm: WifiManager): Boolean {
        if (!wm.isWifiEnabled) return false
        return when (wm.wifiState) {
            WifiManager.WIFI_STATE_ENABLED,
            WifiManager.WIFI_STATE_ENABLING,
            -> true
            else -> wm.isWifiEnabled
        }
    }

    /**
     * Samsung and other OEMs often ignore `isWifiEnabled = true`. Use [WifiManager.setWifiEnabled]
     * on the main thread and confirm [wifiState] actually changes.
     */
    @Suppress("DEPRECATION")
    private fun enableWifiRadioBlocking(wm: WifiManager): Boolean {
        val result = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                val requested = wm.setWifiEnabled(true)
                Log.i(TAG, "setWifiEnabled(true) returned $requested")
                result.set(verifyWifiRadioOn(wm, WIFI_RADIO_ENABLE_WAIT_MS) || (requested && wm.isWifiEnabled))
            } catch (e: Throwable) {
                Log.w(TAG, "enableWifiRadioBlocking failed", e)
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(WIFI_RADIO_ENABLE_WAIT_MS + 2_000L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            // ignore
        }
        return result.get()
    }

    @Suppress("DEPRECATION")
    private fun verifyWifiRadioOn(wm: WifiManager, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isWifiRadioOn(wm)) return true
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return isWifiRadioOn(wm)
    }

    @Suppress("DEPRECATION")
    private fun disableWifiRadioBlocking(wm: WifiManager): Boolean {
        val result = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                val requested = wm.setWifiEnabled(false)
                result.set(!wm.isWifiEnabled || requested)
            } catch (e: Throwable) {
                Log.w(TAG, "disableWifiRadioBlocking failed", e)
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(4_000L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            // ignore
        }
        return result.get()
    }

    private fun waitForWifiIpv4(timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            pickWifiIpv4()?.let { return it }
            try {
                Thread.sleep(400)
            } catch (_: InterruptedException) {
                return null
            }
        }
        return null
    }

    /** If we turned Wi-Fi on for this session, turn it off again. */
    private fun restoreWifiRadioIfNeeded() {
        if (!wifiRadioWasOffBeforeSession) return
        wifiRadioWasOffBeforeSession = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        if (disableWifiRadioBlocking(wm)) {
            Log.i(TAG, "Wi-Fi radio disabled after remote session")
        }
    }

    fun stop() {
        stopInternal(emitListener = null)
    }

    private fun stopInternal(emitListener: Event?) {
        try { idleScheduler?.shutdownNow() } catch (_: Throwable) { /* ignore */ }
        idleScheduler = null
        lastSessionFailedAuthAttempts = server?.totalFailedAuthAttempts ?: lastSessionFailedAuthAttempts
        try { server?.stop() } catch (_: Throwable) { /* ignore */ }
        server = null
        try {
            mdnsAdvertiser?.stop()
        } catch (_: Throwable) {
        }
        mdnsAdvertiser = null
        state.set(null)
        restoreWifiRadioIfNeeded()
        if (emitListener != null) {
            val cb = currentListener
            currentListener = null
            if (cb != null) mainHandler.post { cb(emitListener) }
        } else {
            currentListener = null
        }
    }

    private fun startIdleWatcher() {
        val srv = server ?: return
        val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "vc-http-idle").apply { isDaemon = true }
        }
        idleScheduler = scheduler
        scheduler.scheduleAtFixedRate(
            {
                val current = server ?: return@scheduleAtFixedRate
                if (current !== srv) return@scheduleAtFixedRate
                val idle = System.currentTimeMillis() - current.lastActivityMs
                if (idle >= idleTimeoutMs) {
                    mainHandler.post { stopInternal(emitListener = Event.IdleTimeout) }
                }
            },
            IDLE_CHECK_INTERVAL_MS,
            IDLE_CHECK_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun pickWifiIpv4(): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name?.lowercase().orEmpty()
                val isLan = name.startsWith("wlan") || name.startsWith("eth")
                if (!isLan) continue
                for (addr in iface.inetAddresses) {
                    if (addr.isLoopbackAddress) continue
                    if (addr !is Inet4Address) continue
                    return addr.hostAddress ?: continue
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    /** Cryptographically-strong-ish 4-digit PIN (0000-9999). */
    private fun generatePin(): String =
        Random.Default.nextInt(0, 10_000).toString().padStart(4, '0')

    companion object {
        private const val TAG = "RemoteTransfer"
        const val REASON_NO_WIFI = "no-wifi"
        /** Android 10+: cannot toggle Wi-Fi; system panel was opened. */
        const val REASON_WIFI_PANEL = "wifi-panel"

        /** Default idle timeout: 5 minutes with no client traffic → auto-shutdown. */
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = 5 * 60 * 1000L
        private const val IDLE_CHECK_INTERVAL_MS: Long = 30 * 1000L
        /** After turning Wi-Fi on, wait for an IPv4 address (user may still need to join a saved network). */
        private const val WIFI_CONNECT_WAIT_MS: Long = 20_000L
        private const val WIFI_RADIO_ENABLE_WAIT_MS: Long = 5_000L
    }
}

/**
 * Tiny single-threaded-accept / pool-handle HTTP/1.1 over TLS with a fixed bookmarkable URL.
 *
 * Endpoints:
 *  - `GET /`                    → login popup (or file list if session cookie is valid)
 *  - `POST /auth`               → verify PIN, set session cookie, redirect to `/`
 *  - `GET /crypto-params`       → session salt + KDF params (requires session)
 *  - `GET /static/vcen-crypto.js` → pure-JS decrypt (works on HTTP LAN; no crypto.subtle)
 *  - `GET /file/{name}`         → VCEN-encrypted stream (requires session)
 *  - `GET /download-all`        → cached encrypted ZIP (`Accept-Ranges`, resume)
 *  - `POST /download-all/complete` → client finished save; remove source files
 *
 * Wrong PINs on `POST /auth` count toward lockout. Not hardened for hostile networks.
 */
class FileHttpServer(
    private val context: Context,
    private val rootDir: File,
    private val pin: String,
    private val hostname: String,
    private val onFilesDelivered: ((List<RemoteMediaFile>) -> Unit)? = null,
    private val onAuthLockout: (() -> Unit)? = null,
    private val maxAuthFailures: Int = DEFAULT_MAX_AUTH_FAILURES,
) {

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val workers: ExecutorService = Executors.newFixedThreadPool(4)
    @Volatile private var running = false

    /** Running tally of *consecutive* wrong-PIN requests. Resets to 0 on any valid PIN. */
    private val authFailureCount = java.util.concurrent.atomic.AtomicInteger(0)
    /** Total wrong-PIN attempts since the server started, regardless of resets. */
    private val totalAuthFailures = java.util.concurrent.atomic.AtomicInteger(0)
    /** True once the lockout callback has been fired, so we never fire it twice. */
    private val lockoutFired = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Active browser sessions: token → per-session KDF salt (16 bytes). */
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    private val downloadAllCache =
        TransferDownloadAllCache(
            context.applicationContext,
            File(context.cacheDir, "remote_download_all"),
        )

    /** Total number of wrong-PIN requests this server has ever seen. Surfaced in Settings. */
    val totalFailedAuthAttempts: Int get() = totalAuthFailures.get()

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    /** Wall-clock of the last accepted request. Read by [RemoteTransferManager]'s idle watcher. */
    @Volatile var lastActivityMs: Long = System.currentTimeMillis()
        private set

    fun start(sslServerSocket: ServerSocket) {
        if (running) return
        serverSocket = sslServerSocket
        running = true
        lastActivityMs = System.currentTimeMillis()
        acceptThread = Thread({
            val ss = serverSocket ?: return@Thread
            while (running && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    workers.execute { handleClient(client) }
                } catch (_: IOException) {
                    // socket closed → exit loop
                }
            }
        }, "vc-https-accept").also { it.start() }
    }

    fun stop() {
        running = false
        sessions.clear()
        downloadAllCache.clear()
        try { serverSocket?.close() } catch (_: Throwable) { /* ignore */ }
        serverSocket = null
        workers.shutdownNow()
        acceptThread = null
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 15_000
            val input = client.getInputStream()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]
            val pathEnd = rawTarget.indexOf('?')
            val path = if (pathEnd < 0) rawTarget else rawTarget.substring(0, pathEnd)
            val headers = readHeaders(input)
            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val body =
                if (contentLength > 0) {
                    val buf = ByteArray(contentLength.coerceAtMost(4096))
                    var read = 0
                    while (read < buf.size) {
                        val n = input.read(buf, read, buf.size - read)
                        if (n < 0) break
                        read += n
                    }
                    buf.copyOf(read)
                } else {
                    ByteArray(0)
                }
            val req = HttpRequest(method, path, headers, body)
            lastActivityMs = System.currentTimeMillis()
            dispatch(client, req)
        } catch (_: Throwable) {
            // client disconnected / malformed request
        } finally {
            try { client.close() } catch (_: Throwable) { /* ignore */ }
        }
    }

    private fun dispatch(client: Socket, req: HttpRequest) {
        val session = cookieValue(req.headers, SESSION_COOKIE)
        val sessionSalt = session?.let { sessions[it] }
        val authed = sessionSalt != null

        when {
            req.method == "POST" && req.path == "/auth" -> handleAuth(client, req)
            req.method == "POST" && req.path == "/download-all/complete" && authed ->
                handleDownloadAllComplete(client)
            req.method != "GET" && req.method != "HEAD" -> {
                respond(client, 405, "Method Not Allowed", "text/plain; charset=utf-8", "Method not allowed".toByteArray())
            }
            req.path == "/" || req.path.isEmpty() || req.path == "/index.html" -> {
                if (authed) serveIndex(client, sessionSalt!!) else serveLoginPage(client, showError = false)
            }
            !authed -> respondRedirect(client, "/")
            req.path == "/crypto-params" -> serveCryptoParams(client, sessionSalt!!)
            req.path == "/static/vcen-crypto.js" -> serveVcenCryptoJs(client)
            req.path.startsWith("/file/") -> serveFile(client, req.path.removePrefix("/file/"), sessionSalt!!)
            req.path == "/download-all" && req.method == "HEAD" ->
                serveDownloadAll(client, req, sessionSalt!!, headOnly = true)
            req.path == "/download-all" -> serveDownloadAll(client, req, sessionSalt!!, headOnly = false)
            else -> respond(client, 404, "Not Found", "text/plain; charset=utf-8", "Not found".toByteArray())
        }
    }

    private fun handleAuth(client: Socket, req: HttpRequest) {
        val submitted = parseFormUrlEncoded(req.body)["pin"]?.trim().orEmpty()
        if (submitted == pin) {
            authFailureCount.set(0)
            val token = createSessionToken()
            sessions[token] = StreamingFileCipher.randomSalt()
            respondRedirect(client, "/", "Set-Cookie: $SESSION_COOKIE=$token; Path=/; HttpOnly\r\n")
            return
        }
        val count = authFailureCount.incrementAndGet()
        totalAuthFailures.incrementAndGet()
        Log.i(TAG, "auth fail #$count from=${client.inetAddress?.hostAddress}")
        if (count >= maxAuthFailures && lockoutFired.compareAndSet(false, true)) {
            Log.w(TAG, "auth lockout triggered after $count consecutive failures")
            try {
                onAuthLockout?.invoke()
            } catch (e: Throwable) {
                Log.e(TAG, "onAuthLockout handler threw", e)
            }
        }
        serveLoginPage(client, showError = true)
    }

    private fun createSessionToken(): String {
        val bytes = ByteArray(16)
        Random.Default.nextBytes(bytes)
        return bytes.joinToString("") { b -> "%02x".format(b) }
    }

    private fun readHeaders(input: java.io.InputStream): Map<String, String> {
        val map = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                map[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        return map
    }

    private fun cookieValue(headers: Map<String, String>, name: String): String? {
        val raw = headers["cookie"] ?: return null
        for (part in raw.split(';')) {
            val kv = part.trim().split('=', limit = 2)
            if (kv.size == 2 && kv[0].equals(name, ignoreCase = true)) return kv[1].trim()
        }
        return null
    }

    private fun parseFormUrlEncoded(body: ByteArray): Map<String, String> {
        if (body.isEmpty()) return emptyMap()
        val text = body.toString(Charsets.UTF_8)
        return text.split('&').mapNotNull { pair ->
            val kv = pair.split('=', limit = 2)
            if (kv.size == 2) {
                URLDecoder.decode(kv[0], "UTF-8") to URLDecoder.decode(kv[1], "UTF-8")
            } else {
                null
            }
        }.toMap()
    }

    private fun serveLoginPage(client: Socket, showError: Boolean) {
        val errBlock =
            if (showError) {
                "<p class='err'>Wrong PIN. Check the number on the phone and try again.</p>"
            } else {
                ""
            }
        val html = """
            <!DOCTYPE html>
            <html><head>
            <meta charset='utf-8'>
            <meta name='viewport' content='width=device-width, initial-scale=1'>
            <title>VoiceCamera — Sign in</title>
            <style>
            *{box-sizing:border-box}
            body{font-family:-apple-system,Roboto,sans-serif;margin:0;min-height:100vh;background:#1B5E20;color:#fff}
            .backdrop{position:fixed;inset:0;background:rgba(0,0,0,.45);display:flex;align-items:center;justify-content:center;padding:16px}
            .dialog{background:#fff;color:#222;border-radius:12px;padding:24px;width:100%;max-width:340px;box-shadow:0 8px 32px rgba(0,0,0,.35)}
            h1{margin:0 0 8px 0;font-size:1.25rem;color:#1B5E20}
            p{margin:0 0 16px 0;font-size:.95rem;color:#555;line-height:1.4}
            label{display:block;font-size:.85rem;font-weight:600;margin-bottom:6px;color:#333}
            input{width:100%;font-size:1.5rem;letter-spacing:.35em;text-align:center;padding:12px;border:2px solid #ccc;border-radius:8px}
            input:focus{border-color:#1B5E20;outline:none}
            button{margin-top:16px;width:100%;padding:14px;font-size:1rem;font-weight:600;border:none;border-radius:8px;background:#1B5E20;color:#fff;cursor:pointer}
            .err{color:#B71C1C;font-size:.9rem;margin:12px 0 0 0}
            .hint{margin-top:12px;font-size:.8rem;color:#888}
            </style>
            </head><body>
            <div class='backdrop'>
            <div class='dialog' role='dialog' aria-modal='true' aria-labelledby='title'>
            <h1 id='title'>VoiceCamera</h1>
            <p>Enter the 4-digit PIN shown on the phone.</p>
            <p class='hint'>Use the <strong>https://</strong> hostname URL from the phone (not the IP). On first visit your browser will warn about the self-signed certificate — accept once and bookmark the hostname; it stays valid when the phone&apos;s IP changes.</p>
            <form method='POST' action='/auth' autocomplete='off'>
            <label for='pin'>PIN</label>
            <input id='pin' name='pin' type='password' inputmode='numeric' pattern='[0-9]{4}' maxlength='4' minlength='4' required autofocus placeholder='••••'>
            <button type='submit'>Connect</button>
            </form>
            $errBlock
            <p class='hint'>Bookmark this page — the hostname address stays the same each time.</p>
            </div></div>
            <script>
            document.getElementById('pin').addEventListener('input',function(e){
              this.value=this.value.replace(/\D/g,'').slice(0,4);
            });
            document.querySelector('form').addEventListener('submit',function(){
              try{sessionStorage.setItem('vc_pin',document.getElementById('pin').value);}catch(e){}
            });
            </script>
            </body></html>
        """.trimIndent()
        respond(client, 200, "OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
    }

    private fun readLine(input: java.io.InputStream): String? {
        val buf = java.io.ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (buf.size() == 0) return null
                break
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 8192) return null
        }
        return String(buf.toByteArray(), Charsets.UTF_8)
    }

    private fun listMedia(): List<RemoteMediaFile> = VoiceCameraMedia.list(context, rootDir)

    private fun serveCryptoParams(client: Socket, salt: ByteArray) {
        val json = """{"salt":"${StreamingFileCipher.saltBase64(salt)}","chunkSize":${StreamingFileCipher.DEFAULT_CHUNK_PLAINTEXT},"iterations":${StreamingFileCipher.PBKDF2_ITERATIONS}}"""
        respond(client, 200, "OK", "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))
    }

    /**
     * Serves in-browser PBKDF2 + AES-GCM for VCEN decrypt. On HTTPS LAN the browser may use
     * [crypto.subtle]; [vcen-crypto.js] remains for compatibility.
     */
    private fun serveVcenCryptoJs(client: Socket) {
        try {
            context.assets.open("remote/vcen-crypto.js").use { input ->
                val body = input.readBytes()
                respond(client, 200, "OK", "application/javascript; charset=utf-8", body)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "vcen-crypto.js missing from assets", e)
            respond(client, 500, "Internal Server Error", "text/plain; charset=utf-8", "crypto script unavailable".toByteArray())
        }
    }

    private fun serveIndex(client: Socket, salt: ByteArray) {
        val files = listMedia()
        val totalBytes = files.sumOf { VoiceCameraMedia.contentLength(it) }
        val saltB64 = StreamingFileCipher.saltBase64(salt)
        val html = buildString {
            append("<!DOCTYPE html><html><head><meta charset='utf-8'>")
            append("<meta name='viewport' content='width=device-width, initial-scale=1'>")
            append("<title>VoiceCamera Files</title>")
            append("<style>")
            append("body{font-family:-apple-system,Roboto,sans-serif;background:#f5f5f5;margin:0;padding:16px;color:#222}")
            append("h2{color:#1B5E20;margin:8px 0 16px 0}")
            append(".actions{margin:0 0 16px 0}")
            append(".btn-danger{display:inline-block;background:#B71C1C;color:#fff;text-decoration:none;padding:12px 18px;border-radius:8px;font-weight:600}")
            append(".btn-danger.disabled{background:#bdbdbd;pointer-events:none}")
            append("ul{list-style:none;padding:0;margin:0}")
            append("li{background:#fff;margin:6px 0;border-radius:8px;box-shadow:0 1px 2px rgba(0,0,0,.08)}")
            append("a.file{display:flex;align-items:center;justify-content:space-between;padding:14px 16px;color:#1B5E20;text-decoration:none;word-break:break-all}")
            append(".size{color:#888;font-size:.85em;margin-left:12px;white-space:nowrap}")
            append(".empty{color:#888;padding:24px 0;text-align:center}")
            append(".meta{color:#666;font-size:.9em;margin-bottom:8px}")
            append(".enc-note{color:#555;font-size:.85em;margin:0 0 12px 0;line-height:1.35}")
            append(".dl-status{color:#1B5E20;font-size:.85em;margin:8px 0;min-height:1.2em}")
            append(".dl-progress{display:none;margin:8px 0 12px 0}")
            append(".dl-progress.active{display:block}")
            append(".dl-progress-track{height:6px;background:#e8e8e8;border-radius:3px;overflow:hidden;position:relative}")
            append(".dl-progress-bar{height:100%;background:#1B5E20;width:0%;transition:width .15s ease}")
            append(".dl-progress-indet{display:none;position:absolute;inset:0;background:linear-gradient(90deg,transparent,#1B5E20 40%,#2E7D32 60%,transparent);animation:vc-indet 1.2s ease-in-out infinite}")
            append("@keyframes vc-indet{0%{transform:translateX(-100%)}100%{transform:translateX(100%)}}")
            append(".dl-progress.active.indeterminate .dl-progress-bar{display:none}")
            append(".dl-progress.active.indeterminate .dl-progress-indet{display:block}")
            append("</style>")
            append("<script>window.VC_CRYPTO={salt:\"")
            append(htmlEscape(saltB64))
            append("\",chunkSize:")
            append(StreamingFileCipher.DEFAULT_CHUNK_PLAINTEXT)
            append(",iterations:")
            append(StreamingFileCipher.PBKDF2_ITERATIONS)
            append("};</script>")
            // HTTPS secure context; vcen-crypto.js still bundled for broad browser support
            append("<script src='/static/vcen-crypto.js'></script>")
            append(browserDecryptScript())
            append("</head><body>")
            append("<h2>VoiceCamera \u2014 ").append(files.size).append(" file(s)</h2>")
            append("<p class='enc-note'>Downloads are encrypted (PIN). Your browser decrypts locally before saving. ")
            append("Download-all can resume if interrupted (same remote session).</p>")
            append("<p id='vc-dl-status' class='dl-status' aria-live='polite'></p>")
            append("<div id='vc-dl-progress' class='dl-progress' aria-hidden='true'>")
            append("<div class='dl-progress-track'>")
            append("<div id='vc-dl-bar' class='dl-progress-bar'></div>")
            append("<div id='vc-dl-bar-indet' class='dl-progress-indet'></div>")
            append("</div></div>")
            append("<div class='meta'>Total: ").append(formatBytes(totalBytes)).append("</div>")
            append("<div class='actions'>")
            if (files.isEmpty()) {
                append("<a class='btn-danger disabled' href='#'>Download all &amp; remove from phone</a>")
            } else {
                append("<a class='btn-danger vc-dl' href='/download-all' data-filename='VoiceCamera.zip' ")
                append("onclick=\"return vcConfirmDownloadAll(event,")
                append(files.size)
                append(");\">Download all &amp; remove from phone</a>")
            }
            append("</div>")
            if (files.isEmpty()) {
                append("<div class='empty'>No photos or videos yet.</div>")
            } else {
                append("<ul>")
                for (item in files) {
                    val encoded = URLEncoder.encode(item.displayName, "UTF-8").replace("+", "%20")
                    append("<li><a class='file vc-dl' href='/file/").append(encoded).append("' data-filename='")
                    append(htmlEscape(item.displayName))
                    append("' onclick='return vcDownload(event,this);'>")
                    append("<span>").append(htmlEscape(item.displayName)).append("</span>")
                    append("<span class='size'>").append(formatBytes(VoiceCameraMedia.contentLength(item))).append("</span>")
                    append("</a></li>")
                }
                append("</ul>")
            }
            append("</body></html>")
        }
        respond(client, 200, "OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
    }

    private fun respondRedirect(client: Socket, location: String, extraHeader: String = "") {
        try {
            client.getOutputStream().use { out ->
                val body = "Redirecting to $location".toByteArray()
                val headers = buildString {
                    append("HTTP/1.1 302 Found\r\n")
                    append("Location: $location\r\n")
                    if (extraHeader.isNotEmpty()) append(extraHeader)
                    append("Content-Type: text/plain; charset=utf-8\r\n")
                    append("Content-Length: ${body.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray())
                out.write(body)
                out.flush()
            }
        } catch (_: Throwable) {
            // ignore
        }
    }

    private fun serveFile(client: Socket, encodedName: String, salt: ByteArray) {
        val name = try {
            URLDecoder.decode(encodedName, "UTF-8")
        } catch (_: Throwable) {
            respond(client, 400, "Bad Request", "text/plain", "Bad name".toByteArray())
            return
        }
        if (name.contains('/') || name.contains('\\') || name == "." || name == "..") {
            respond(client, 400, "Bad Request", "text/plain", "Bad name".toByteArray())
            return
        }
        val item = listMedia().find { it.displayName == name }
        if (item == null) {
            respond(client, 404, "Not Found", "text/plain", "Not found".toByteArray())
            return
        }
        val stream = VoiceCameraMedia.openInputStream(context, item)
        if (stream == null) {
            respond(client, 404, "Not Found", "text/plain", "Not readable".toByteArray())
            return
        }
        val safeName = name.replace("\"", "")
        val pinChars = pin.toCharArray()
        try {
            client.soTimeout = 0
            stream.use { input ->
                client.getOutputStream().use { rawOut ->
                    val buffered = java.io.BufferedOutputStream(rawOut, 8192)
                    val headers = StringBuilder()
                        .append("HTTP/1.1 200 OK\r\n")
                        .append("Content-Type: ").append(ENCRYPTED_MEDIA_TYPE).append("\r\n")
                        .append("Content-Disposition: attachment; filename=\"")
                        .append(safeName)
                        .append("\"\r\n")
                        .append("X-VoiceCamera-Encrypted: 1\r\n")
                        .append("X-VoiceCamera-Plain-Filename: ")
                        .append(safeName)
                        .append("\r\n")
                        .append("X-VoiceCamera-Plain-Length: ")
                        .append(VoiceCameraMedia.contentLength(item))
                        .append("\r\n")
                        .append("Connection: close\r\n\r\n")
                    buffered.write(headers.toString().toByteArray())
                    StreamingFileCipher.encryptingOutputStream(buffered, pinChars, salt).use { encOut ->
                        input.copyTo(encOut)
                    }
                    buffered.flush()
                    rawOut.flush()
                }
            }
        } catch (_: Throwable) {
            // client aborted
        } finally {
            pinChars.fill('\u0000')
        }
    }

    /**
     * Serves cached encrypted ZIP with `Accept-Ranges`. Source files are removed only after
     * [handleDownloadAllComplete] (client confirms full save).
     */
    private fun serveDownloadAll(
        client: Socket,
        req: HttpRequest,
        salt: ByteArray,
        headOnly: Boolean,
    ) {
        val files = listMedia().sortedBy { it.displayName }
        if (files.isEmpty()) {
            if (headOnly) {
                respondHeaders(client, 200, "OK", 0, emptyMap())
            } else {
                respond(client, 200, "OK", "text/plain; charset=utf-8", "No files to download.".toByteArray())
            }
            return
        }
        val pinChars = pin.toCharArray()
        val cache =
            try {
                downloadAllCache.getOrBuild(files, pinChars, salt)
            } finally {
                pinChars.fill('\u0000')
            }
        if (cache == null) {
            respond(client, 500, "Internal Server Error", "text/plain; charset=utf-8", "Could not prepare download.".toByteArray())
            return
        }
        val total = cache.totalBytes
        val range = parseHttpByteRange(req.headers["range"], total)
        val (status, statusMsg, bodyStart, bodyEnd) =
            if (range == null) {
                ResponseRange(200, "OK", 0L, total - 1)
            } else {
                ResponseRange(206, "Partial Content", range.start, range.endInclusive)
            }
        val bodyLen = bodyEnd - bodyStart + 1
        val extraHeaders = linkedMapOf<String, String>(
            "Content-Type" to ENCRYPTED_MEDIA_TYPE,
            "Accept-Ranges" to "bytes",
            "Content-Disposition" to "attachment; filename=\"${cache.zipDisplayName.replace("\"", "")}\"",
            "X-VoiceCamera-Encrypted" to "1",
            "X-VoiceCamera-Plain-Filename" to cache.zipDisplayName,
            "X-VoiceCamera-Resume" to "1",
        )
        if (status == 206) {
            extraHeaders["Content-Range"] = "bytes $bodyStart-$bodyEnd/$total"
        }
        if (headOnly) {
            respondHeaders(client, status, statusMsg, bodyLen, extraHeaders)
            return
        }
        try {
            client.soTimeout = 0
            client.getOutputStream().use { rawOut ->
                val buffered = java.io.BufferedOutputStream(rawOut, 8192)
                writeResponseHeaders(buffered, status, statusMsg, bodyLen, extraHeaders)
                copyFileRange(cache.encryptedFile, buffered, HttpByteRange(bodyStart, bodyEnd))
                buffered.flush()
                rawOut.flush()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "download-all transfer aborted: ${e.message}")
        }
    }

    private fun handleDownloadAllComplete(client: Socket) {
        val cache = downloadAllCache.current()
        if (cache == null) {
            respond(client, 409, "Conflict", "text/plain; charset=utf-8", "No active download-all.".toByteArray())
            return
        }
        try {
            onFilesDelivered?.invoke(cache.sourceFiles)
        } catch (e: Throwable) {
            Log.e(TAG, "onFilesDelivered handler threw", e)
        }
        downloadAllCache.clear()
        respond(client, 200, "OK", "text/plain; charset=utf-8", "OK".toByteArray())
    }

    private fun respondHeaders(
        client: Socket,
        status: Int,
        statusMsg: String,
        bodyLen: Long,
        extra: Map<String, String>,
    ) {
        try {
            client.getOutputStream().use { out ->
                writeResponseHeaders(out, status, statusMsg, bodyLen, extra)
                out.flush()
            }
        } catch (_: Throwable) {
        }
    }

    private fun writeResponseHeaders(
        out: java.io.OutputStream,
        status: Int,
        statusMsg: String,
        bodyLen: Long,
        extra: Map<String, String>,
    ) {
        val sb = StringBuilder()
            .append("HTTP/1.1 ")
            .append(status)
            .append(' ')
            .append(statusMsg)
            .append("\r\n")
        for ((k, v) in extra) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("Content-Length: ").append(bodyLen).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray())
    }

    private data class ResponseRange(
        val status: Int,
        val statusMsg: String,
        val bodyStart: Long,
        val bodyEnd: Long,
    )

    private fun respond(
        client: Socket,
        status: Int,
        statusMsg: String,
        contentType: String,
        body: ByteArray,
    ) {
        try {
            client.getOutputStream().use { out ->
                val headers = "HTTP/1.1 $status $statusMsg\r\n" +
                    "Content-Type: $contentType\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray())
                out.write(body)
                out.flush()
            }
        } catch (_: Throwable) {
            // ignore
        }
    }

    private fun mimeFor(name: String): String {
        val n = name.lowercase()
        return when {
            n.endsWith(".jpg") || n.endsWith(".jpeg") -> "image/jpeg"
            n.endsWith(".png") -> "image/png"
            n.endsWith(".mp4") -> "video/mp4"
            n.endsWith(".webm") -> "video/webm"
            n.endsWith(".mov") -> "video/quicktime"
            else -> "application/octet-stream"
        }
    }

    private fun htmlEscape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
        else -> String.format(Locale.US, "%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0)
    }

    companion object {
        private const val TAG = "FileHttpServer"
        private const val SESSION_COOKIE = "vc_session"
        private const val ENCRYPTED_MEDIA_TYPE = "application/vnd.voicecamera.encrypted"
        /** After this many *consecutive* wrong-PIN requests the server triggers a hard lockout. */
        const val DEFAULT_MAX_AUTH_FAILURES = 10

        private fun browserDecryptScript(): String = """
            <script>
            (function(){
              var PAINT_MS=200;
              var prog={phase:'',bytes:0,total:null,dirty:false};
              var lastPaint=0;
              var paintScheduled=false;
              var statusEl,progWrap,barEl;
              function vcEl(){
                if(!statusEl)statusEl=document.getElementById('vc-dl-status');
                if(!progWrap)progWrap=document.getElementById('vc-dl-progress');
                if(!barEl)barEl=document.getElementById('vc-dl-bar');
              }
              function fmtBytes(n){
                if(n<1024)return n+' B';
                if(n<1048576)return (n/1024).toFixed(1)+' KB';
                if(n<1073741824)return (n/1024/1024).toFixed(1)+' MB';
                return (n/1024/1024/1024).toFixed(2)+' GB';
              }
              function vcStatus(msg){vcEl();if(statusEl)statusEl.textContent=msg||'';}
              function vcClearProgress(){
                prog.phase='';prog.bytes=0;prog.total=null;prog.dirty=false;
                vcEl();
                if(progWrap){progWrap.classList.remove('active','indeterminate');progWrap.setAttribute('aria-hidden','true');}
                if(barEl)barEl.style.width='0%';
              }
              function vcSetProgress(phase,bytes,total){
                prog.phase=phase;prog.bytes=bytes;
                if(total!==undefined)prog.total=total;
                prog.dirty=true;
                schedulePaint();
              }
              function paintProgress(){
                if(!prog.dirty)return;
                prog.dirty=false;
                lastPaint=Date.now();
                vcEl();
                if(!statusEl)return;
                var b=prog.bytes;
                var line=prog.phase;
                if(b>0)line+=' '+fmtBytes(b)+' decrypted';
                if(prog.total!=null&&prog.total>0){
                  var pct=Math.min(100,Math.round(100*b/prog.total));
                  line+=' ('+pct+'%)';
                  if(progWrap){
                    progWrap.classList.remove('indeterminate');
                    progWrap.classList.add('active');
                    progWrap.setAttribute('aria-hidden','false');
                  }
                  if(barEl)barEl.style.width=pct+'%';
                }else if(prog.phase){
                  if(progWrap){
                    progWrap.classList.add('active','indeterminate');
                    progWrap.setAttribute('aria-hidden','false');
                  }
                  if(barEl)barEl.style.width='0%';
                }
                statusEl.textContent=line;
              }
              function schedulePaint(){
                if(paintScheduled)return;
                paintScheduled=true;
                requestAnimationFrame(function(){
                  var now=Date.now();
                  var wait=PAINT_MS-(now-lastPaint);
                  if(wait>0&&lastPaint>0){
                    paintScheduled=false;
                    setTimeout(function(){paintScheduled=false;schedulePaint();},wait);
                    return;
                  }
                  paintScheduled=false;
                  paintProgress();
                });
              }
              function vcErr(code,msg){var e=new Error(msg);e.vcCode=code;return e;}
              function u32le(buf,off){return (buf[off]|(buf[off+1]<<8)|(buf[off+2]<<16)|(buf[off+3]<<24))>>>0;}
              function createBufReader(reader){
                var stash=new Uint8Array(0);
                function append(chunk){
                  var merged=new Uint8Array(stash.length+chunk.length);
                  merged.set(stash,0);merged.set(chunk,stash.length);stash=merged;
                }
                return {
                  readExact:async function(n){
                    while(stash.length<n){
                      var res=await reader.read();
                      if(res.done){
                        if(stash.length<n)throw vcErr('truncated','Download incomplete: connection closed after '+stash.length+' of '+n+' bytes');
                        break;
                      }
                      if(res.value&&res.value.length)append(res.value);
                    }
                    var out=stash.subarray(0,n);
                    stash=stash.subarray(n);
                    return out;
                  }
                };
              }
              function cryptoReady(){
                return window.VcCrypto&&typeof VcCrypto.deriveKey==='function'&&typeof VcCrypto.decryptGcm==='function';
              }
              var IDB_NAME='VoiceCameraTransfer';
              var IDB_STORE='partial';
              function idbOpen(){
                return new Promise(function(resolve,reject){
                  var req=indexedDB.open(IDB_NAME,1);
                  req.onupgradeneeded=function(){
                    if(!req.result.objectStoreNames.contains(IDB_STORE)){
                      req.result.createObjectStore(IDB_STORE);
                    }
                  };
                  req.onsuccess=function(){resolve(req.result);};
                  req.onerror=function(){reject(req.error);};
                });
              }
              async function idbGet(key){
                try{
                  var db=await idbOpen();
                  return new Promise(function(resolve,reject){
                    var tx=db.transaction(IDB_STORE,'readonly');
                    var r=tx.objectStore(IDB_STORE).get(key);
                    r.onsuccess=function(){resolve(r.result||null);};
                    r.onerror=function(){reject(r.error);};
                  });
                }catch(e){return null;}
              }
              async function idbPut(key,val){
                var db=await idbOpen();
                return new Promise(function(resolve,reject){
                  var tx=db.transaction(IDB_STORE,'readwrite');
                  tx.objectStore(IDB_STORE).put(val,key);
                  tx.oncomplete=function(){resolve();};
                  tx.onerror=function(){reject(tx.error);};
                });
              }
              async function idbDel(key){
                try{
                  var db=await idbOpen();
                  return new Promise(function(resolve,reject){
                    var tx=db.transaction(IDB_STORE,'readwrite');
                    tx.objectStore(IDB_STORE).delete(key);
                    tx.oncomplete=function(){resolve();};
                    tx.onerror=function(){reject(tx.error);};
                  });
                }catch(e){}
              }
              function mergeUint8Arrays(arrays){
                var total=0,i;
                for(i=0;i<arrays.length;i++) total+=arrays[i].length;
                var out=new Uint8Array(total),off=0;
                for(i=0;i<arrays.length;i++){
                  out.set(arrays[i],off);
                  off+=arrays[i].length;
                }
                return out;
              }
              function bytesBodyReader(u8){
                var pos=0;
                return {
                  read:function(){
                    if(pos>=u8.length) return Promise.resolve({done:true});
                    var slice=u8.subarray(pos);
                    pos=u8.length;
                    return Promise.resolve({done:false,value:slice});
                  }
                };
              }
              async function fetchEncryptedResumable(url,onProgress){
                var resumeKey='dl:'+url;
                var saved=await idbGet(resumeKey);
                var parts=[];
                var received=0;
                var total=null;
                var filename='VoiceCamera.zip';
                if(saved&&saved.url===url&&saved.data){
                  parts.push(new Uint8Array(saved.data));
                  received=parts[0].length;
                  total=saved.total||null;
                  if(saved.filename) filename=saved.filename;
                }
                if(received===0){
                  var head=await fetch(url,{method:'HEAD',credentials:'include'});
                  if(!head.ok) throw new Error('HTTP '+head.status);
                  var cl=head.headers.get('Content-Length');
                  if(cl) total=parseInt(cl,10);
                  var pf=head.headers.get('X-VoiceCamera-Plain-Filename');
                  if(pf) filename=pf;
                }
                while(total==null||received<total){
                  var opts={credentials:'include'};
                  if(received>0) opts.headers={'Range':'bytes='+received+'-'};
                  var res=await fetch(url,opts);
                  if(res.status!==200&&res.status!==206) throw new Error('HTTP '+res.status);
                  if(total==null){
                    var cr=res.headers.get('Content-Range');
                    if(cr){
                      var slash=cr.lastIndexOf('/');
                      if(slash>=0) total=parseInt(cr.substring(slash+1),10);
                    }
                    if(total==null){
                      var lh=res.headers.get('Content-Length');
                      if(lh&&(res.status===200||received===0)) total=parseInt(lh,10);
                    }
                    var pf2=res.headers.get('X-VoiceCamera-Plain-Filename');
                    if(pf2) filename=pf2;
                  }
                  var chunk=await res.arrayBuffer();
                  if(!chunk.byteLength) break;
                  parts.push(new Uint8Array(chunk));
                  received+=chunk.byteLength;
                  if(onProgress) onProgress(received,total);
                  var merged=mergeUint8Arrays(parts);
                  parts=[merged];
                  await idbPut(resumeKey,{url:url,total:total,filename:filename,data:merged.buffer});
                  if(res.status===200) break;
                }
                if(!total||received<total){
                  throw vcErr('truncated','Download incomplete: '+received+' of '+(total||'?')+' bytes');
                }
                await idbDel(resumeKey);
                return {data:parts[0],filename:filename,total:total};
              }
              async function decryptVcenStream(bodyReader,pin,iterations){
                var br=createBufReader(bodyReader);
                var head=await br.readExact(4+1+16+4);
                var magic=String.fromCharCode(head[0],head[1],head[2],head[3]);
                if(magic!=='VCEN')throw new Error('Not a VCEN stream');
                if(head[4]!==1)throw new Error('Unsupported VCEN version');
                var salt=head.slice(5,21);
                var chunkPlain=u32le(head,21);
                var key=await VcCrypto.deriveKey(pin,salt,iterations);
                async function nextChunk(){
                  var lenBuf;
                  try{lenBuf=await br.readExact(4);}catch(e){if(e&&e.vcCode==='truncated')return null;throw e;}
                  var ctLen=u32le(lenBuf,0);
                  if(ctLen===0)return null;
                  var nonce=await br.readExact(12);
                  var ct=await br.readExact(ctLen);
                  try{
                    return await VcCrypto.decryptGcm(key,nonce,ct);
                  }catch(e){
                    var m=(e&&e.message)||'';
                    if(m.indexOf('GCM')>=0||m.indexOf('authentication')>=0){
                      throw vcErr('auth','Decryption failed: wrong PIN or corrupted download');
                    }
                    throw e;
                  }
                }
                return {chunkPlain:chunkPlain,nextChunk:nextChunk};
              }
              async function savePlaintextStream(filename,bodyReader,pin,cryptoParams,plainTotal){
                if(!cryptoReady()){
                  alert('Decrypt library failed to load. Refresh the page and try again.');
                  return null;
                }
                var pinVal=pin||sessionStorage.getItem('vc_pin');
                if(!pinVal){alert('PIN not found. Sign in again.');return null;}
                var iterations=(cryptoParams&&cryptoParams.iterations)||100000;
                var totalKnown=(plainTotal!=null&&!isNaN(plainTotal)&&plainTotal>0)?plainTotal:null;
                if(!VcCrypto.hasSubtle()){
                  vcSetProgress('Deriving key (LAN HTTP uses pure JS crypto)…',0,totalKnown);
                }
                var dec=await decryptVcenStream(bodyReader,pinVal,iterations);
                var plainBytes=0;
                function onChunk(chunk){
                  plainBytes+=chunk.byteLength;
                  vcSetProgress('Decrypting…',plainBytes,totalKnown);
                }
                if(window.showSaveFilePicker){
                  var handle=await window.showSaveFilePicker({suggestedName:filename});
                  var writable=await handle.createWritable();
                  try{
                    while(true){
                      var chunk=await dec.nextChunk();
                      if(!chunk)break;
                      onChunk(chunk);
                      await writable.write(chunk);
                    }
                  }finally{await writable.close();}
                  return plainBytes;
                }
                var parts=[];
                while(true){
                  var chunk=await dec.nextChunk();
                  if(!chunk)break;
                  onChunk(chunk);
                  parts.push(chunk);
                }
                vcSetProgress('Saving…',plainBytes,totalKnown);
                var blob=new Blob(parts);
                var url=URL.createObjectURL(blob);
                var a=document.createElement('a');
                a.href=url;a.download=filename;a.style.display='none';
                document.body.appendChild(a);a.click();
                setTimeout(function(){URL.revokeObjectURL(url);a.remove();},2000);
                return plainBytes;
              }
              window.vcDownload=async function(ev,el){
                ev.preventDefault();
                var url=el.getAttribute('href');
                var name=el.getAttribute('data-filename')||'download';
                vcClearProgress();
                vcSetProgress('Downloading…',0,null);
                try{
                  var res=await fetch(url,{credentials:'include'});
                  if(!res.ok)throw new Error('HTTP '+res.status);
                  var plainHdr=res.headers.get('X-VoiceCamera-Plain-Filename');
                  if(plainHdr)name=plainHdr;
                  var lenHdr=res.headers.get('X-VoiceCamera-Plain-Length');
                  var plainTotal=lenHdr?parseInt(lenHdr,10):null;
                  var saved=await savePlaintextStream(name,res.body.getReader(),null,window.VC_CRYPTO,plainTotal);
                  if(saved===null){vcClearProgress();return false;}
                  vcClearProgress();
                  vcStatus('Saved '+name+' ('+fmtBytes(saved)+')');
                  setTimeout(function(){location.assign('/');},200);
                }catch(e){
                  console.error('vcDownload',e);
                  vcClearProgress();
                  vcStatus('');
                  var msg=(e&&e.message)?e.message:String(e);
                  alert('Download failed: '+msg);
                }
                return false;
              };
              window.vcDownloadAll=async function(ev,el){
                ev.preventDefault();
                var url=el.getAttribute('href');
                vcClearProgress();
                vcSetProgress('Downloading…',0,null);
                try{
                  var got=await fetchEncryptedResumable(url,function(recv,tot){
                    vcSetProgress('Downloading…',recv,tot);
                  });
                  vcSetProgress('Decrypting…',0,null);
                  var saved=await savePlaintextStream(
                    got.filename,
                    bytesBodyReader(got.data),
                    null,
                    window.VC_CRYPTO,
                    null
                  );
                  if(saved===null){vcClearProgress();return false;}
                  vcSetProgress('Confirming…',saved,null);
                  var done=await fetch('/download-all/complete',{method:'POST',credentials:'include'});
                  if(!done.ok) throw new Error('Complete failed: HTTP '+done.status);
                  vcClearProgress();
                  vcStatus('Saved '+got.filename+' ('+fmtBytes(saved)+')');
                  setTimeout(function(){location.assign('/');},200);
                }catch(e){
                  console.error('vcDownloadAll',e);
                  vcClearProgress();
                  var msg=(e&&e.message)?e.message:String(e);
                  if(e&&e.vcCode==='truncated'){
                    vcStatus('Interrupted — click Download all again to resume.');
                    alert('Download interrupted: '+msg+'\n\nClick “Download all” again to resume.');
                  }else{
                    vcStatus('');
                    alert('Download failed: '+msg);
                  }
                }
                return false;
              };
              window.vcConfirmDownloadAll=function(ev,count){
                if(!confirm('Download ALL '+count+' file(s) and DELETE them from the phone?'))return false;
                return window.vcDownloadAll(ev,ev.currentTarget);
              };
              function vcCheckResumeHint(){
                idbGet('dl:/download-all').then(function(saved){
                  if(!saved||!saved.data||!saved.total) return;
                  if(saved.data.byteLength>=saved.total) return;
                  vcStatus('Interrupted download — click “Download all” to resume ('+
                    fmtBytes(saved.data.byteLength)+' / '+fmtBytes(saved.total)+')');
                });
              }
              if(document.readyState==='loading'){
                document.addEventListener('DOMContentLoaded',vcCheckResumeHint);
              }else{
                vcCheckResumeHint();
              }
            })();
            </script>
        """.trimIndent()
    }
}
