package com.example.rubycam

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
import java.net.BindException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.ConcurrentHashMap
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
 * server bound to [port] with a private-CA TLS cert for a stable `.local` hostname (mDNS).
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
    /**
     * When non-null, the in-flight LAN start handshake is valid **only for this identity**.
     * [stop]/[stopInternal] clear it so Wi-Fi waits and main-thread continuations abandon safely;
     * a new [start] replaces it without racing a previous attempt that reset a shared boolean.
     */
    @Volatile private var activeStartToken: Any? = null
    @Volatile private var startInFlight = false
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
        lateinit var sessionToken: Any
        synchronized(this) {
            if (startInFlight) return
            sessionToken = Any()
            activeStartToken = sessionToken
            startInFlight = true
        }
        worker.execute {
            if (startAttemptStale(sessionToken)) return@execute
            val ip = ensureWifiAndPickIpv4(listener, sessionToken) ?: return@execute
            if (startAttemptStale(sessionToken)) return@execute
            mainHandler.post { startServerAfterWifiReady(ip, listener, sessionToken) }
        }
    }

    private fun finishStartAttempt() {
        synchronized(this) {
            startInFlight = false
        }
    }

    /** True if [sessionToken] is no longer the active start attempt ([stop] or a newer [start]). */
    private fun startAttemptStale(sessionToken: Any): Boolean =
        activeStartToken !== sessionToken

    private fun startServerAfterWifiReady(ip: String, listener: (Event) -> Unit, sessionToken: Any) {
        if (startAttemptStale(sessionToken)) return
        if (isActive()) {
            finishStartAttempt()
            state.get()?.let { listener(Event.Started(it)) }
            return
        }
        val pin = generatePin()
        val hostname = LanTransferHost.hostname(context.applicationContext)
        lastSessionFailedAuthAttempts = 0
        val bindAddr = LanTlsCertificate.bindAddress(context.applicationContext, ip)
        try {
            val sslSocket =
                LanTlsCertificate.openServerSocket(
                    context.applicationContext,
                    hostname,
                    port,
                    bindAddr,
                )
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
            finishStartAttempt()
            val reason =
                if (e is BindException || e.cause is BindException) {
                    REASON_PORT_IN_USE
                } else {
                    "server error: ${e.message}"
                }
            if (!startAttemptStale(sessionToken)) {
                listener(Event.Failed(reason))
            }
            return
        }
        if (startAttemptStale(sessionToken)) {
            try {
                server?.stop()
            } catch (_: Throwable) {
            }
            server = null
            try {
                mdnsAdvertiser?.stop()
            } catch (_: Throwable) {
            }
            mdnsAdvertiser = null
            restoreWifiRadioIfNeeded()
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
        finishStartAttempt()
        listener(Event.Started(info))
    }

    /**
     * Ensures Wi-Fi is usable and returns an IPv4 on wlan*, or `null` after posting [Event.Failed].
     * May turn the radio on (API 28-) and wait for DHCP.
     */
    private fun ensureWifiAndPickIpv4(listener: (Event) -> Unit, sessionToken: Any): String? {
        pickWifiIpv4()?.let { return it }

        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm == null) {
            mainHandler.post {
                if (startAttemptStale(sessionToken)) return@post
                finishStartAttempt()
                listener(Event.Failed(REASON_NO_WIFI))
            }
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
                    if (startAttemptStale(sessionToken)) return@post
                    openWifiSettingsPanel()
                    finishStartAttempt()
                    listener(Event.Failed(REASON_WIFI_PANEL))
                }
                return null
            }
            wifiRadioWasOffBeforeSession = true
            Log.i(TAG, "Wi-Fi radio enabled for remote session")
        }

        if (startAttemptStale(sessionToken)) return null

        val ip = waitForWifiIpv4(WIFI_CONNECT_WAIT_MS, sessionToken)
        if (ip != null) return ip

        if (startAttemptStale(sessionToken)) return null

        restoreWifiRadioIfNeeded()
        mainHandler.post {
            if (startAttemptStale(sessionToken)) return@post
            finishStartAttempt()
            listener(Event.Failed(REASON_NO_WIFI))
        }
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

    private fun waitForWifiIpv4(timeoutMs: Long, sessionToken: Any): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (startAttemptStale(sessionToken)) return null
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
        activeStartToken = null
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
        finishStartAttempt()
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
                if (
                    shouldIdleTimeout(
                        lastActivityMs = current.lastActivityMs,
                        nowMs = System.currentTimeMillis(),
                        activeClientCount = current.activeClientCount,
                        idleTimeoutMs = idleTimeoutMs,
                    )
                ) {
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
        /** Port 8443 already in use (often `adb reverse tcp:8443` while debugging). */
        const val REASON_PORT_IN_USE = "port-in-use"

        /** Default idle timeout: 5 minutes with no client traffic → auto-shutdown. */
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = 5 * 60 * 1000L
        private const val IDLE_CHECK_INTERVAL_MS: Long = 30 * 1000L
        /** After turning Wi-Fi on, wait for an IPv4 address (user may still need to join a saved network). */
        private const val WIFI_CONNECT_WAIT_MS: Long = 20_000L
        private const val WIFI_RADIO_ENABLE_WAIT_MS: Long = 5_000L
    }
}

/**
 * True when the server has had no traffic for [idleTimeoutMs] and no client connections
 * are in flight (including active file transfers).
 */
internal fun shouldIdleTimeout(
    lastActivityMs: Long,
    nowMs: Long,
    activeClientCount: Int,
    idleTimeoutMs: Long,
): Boolean {
    if (activeClientCount > 0) return false
    return nowMs - lastActivityMs >= idleTimeoutMs
}

/**
 * Tiny single-threaded-accept / pool-handle HTTP/1.1 over TLS with a fixed bookmarkable URL.
 *
 * Endpoints:
 *  - `GET /`                    → login popup (or file list if session cookie is valid)
 *  - `POST /auth`               → verify PIN, set session cookie, redirect to `/`
 *  - `GET /file/{name}`         → cached plain stream (`Accept-Ranges`, resume)
 *  - `POST /file/{name}/delete` → remove one file from the phone (requires session)
 *  - `POST /file/{name}/complete` → client finished save; clear phone transfer cache
 *  - `GET /download-all`        → on-the-fly plain ZIP stream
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
    private val workers: ExecutorService = Executors.newFixedThreadPool(CLIENT_HANDLING_THREADS)
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var running = false

    /** Running tally of *consecutive* wrong-PIN requests. Resets to 0 on any valid PIN. */
    private val authFailureCount = java.util.concurrent.atomic.AtomicInteger(0)
    /** Total wrong-PIN attempts since the server started, regardless of resets. */
    private val totalAuthFailures = java.util.concurrent.atomic.AtomicInteger(0)
    /** True once the lockout callback has been fired, so we never fire it twice. */
    private val lockoutFired = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Active browser sessions: token → authenticated. */
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val fileCache =
        TransferFileCache(
            context.applicationContext,
            File(context.cacheDir, "remote_plain_cache"),
        )

    @Volatile
    private var downloadAllSession: DownloadAllSession? = null

    private data class DownloadAllSession(
        val files: List<RemoteMediaFile>,
        val zipDisplayName: String,
        val fingerprint: String,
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

    /** Open client sockets (requests in flight, including streaming transfers). */
    internal val activeClientCount: Int get() = activeClients.size

    internal fun touchActivity() {
        lastActivityMs = System.currentTimeMillis()
    }

    fun start(sslServerSocket: ServerSocket) {
        if (running) return
        serverSocket = sslServerSocket
        running = true
        touchActivity()
        acceptThread = Thread({
            val ss = serverSocket ?: return@Thread
            while (running && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    try {
                        client.keepAlive = true
                    } catch (_: Throwable) {
                        // ignore unsupported / closed
                    }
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
        fileCache.dropMemoryIndex()
        downloadAllSession = null
        closeAllActiveClients()
        try { serverSocket?.close() } catch (_: Throwable) { /* ignore */ }
        serverSocket = null
        workers.shutdownNow()
        try {
            if (!workers.awaitTermination(3, TimeUnit.SECONDS)) {
                Log.w(TAG, "HTTPS workers did not exit within 3s after stop")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun closeAllActiveClients() {
        for (client in activeClients) {
            try {
                client.close()
            } catch (_: Throwable) {
                // ignore
            }
        }
        activeClients.clear()
    }

    private fun handleClient(client: Socket) {
        activeClients.add(client)
        try {
            if (!running) return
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
            touchActivity()
            dispatch(client, req)
        } catch (_: Throwable) {
            // client disconnected / malformed request
        } finally {
            activeClients.remove(client)
            touchActivity()
            try { client.close() } catch (_: Throwable) { /* ignore */ }
        }
    }

    private fun dispatch(client: Socket, req: HttpRequest) {
        val session = cookieValue(req.headers, SESSION_COOKIE)
        val authed = session != null && sessions.containsKey(session)

        when {
            req.method == "POST" && req.path == "/auth" -> handleAuth(client, req)
            req.method == "POST" && req.path == "/download-all/complete" && authed ->
                handleDownloadAllComplete(client)
            req.method == "POST" && authed && req.path.startsWith("/file/") && req.path.endsWith("/complete") -> {
                val encoded = req.path.removePrefix("/file/").removeSuffix("/complete")
                handleFileComplete(client, encoded)
            }
            req.method == "POST" && authed && req.path.startsWith("/file/") && req.path.endsWith("/delete") -> {
                val encoded = req.path.removePrefix("/file/").removeSuffix("/delete")
                handleFileDelete(client, encoded)
            }
            req.method != "GET" && req.method != "HEAD" -> {
                respond(client, 405, "Method Not Allowed", "text/plain; charset=utf-8", "Method not allowed".toByteArray())
            }
            req.path == "/ca.crt" -> serveRootCaCertificate(client)
            req.path == "/" || req.path.isEmpty() || req.path == "/index.html" -> {
                if (authed) serveIndex(client) else serveLoginPage(client, showError = false)
            }
            !authed -> respondRedirect(client, "/")
            req.path.startsWith("/file/") -> {
                val encoded = req.path.removePrefix("/file/")
                serveFile(client, req, encoded, headOnly = req.method == "HEAD")
            }
            req.path == "/download-all" -> serveDownloadAll(client)
            else -> respond(client, 404, "Not Found", "text/plain; charset=utf-8", "Not found".toByteArray())
        }
    }

    private fun handleAuth(client: Socket, req: HttpRequest) {
        val submitted = parseFormUrlEncoded(req.body)["pin"]?.trim().orEmpty()
        if (submitted == pin) {
            authFailureCount.set(0)
            val token = createSessionToken()
            sessions[token] = true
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

    private fun serveRootCaCertificate(client: Socket) {
        val pem = LanTlsCertificate.rootCaCertificatePem(context.applicationContext)
        val headers =
            linkedMapOf(
                "Content-Type" to "application/x-x509-ca-cert",
                "Content-Disposition" to "attachment; filename=\"RubyCam-LAN-Root-CA.crt\"",
                "Cache-Control" to "no-store",
            )
        respondHeaders(client, 200, "OK", pem.size.toLong(), headers)
        try {
            client.getOutputStream().use { it.write(pem) }
        } catch (_: Throwable) {
            // client disconnected
        }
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
            <title>RubyCam — Sign in</title>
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
            <h1 id='title'>RubyCam</h1>
            <p>Enter the 4-digit PIN shown on the phone.</p>
            <p class='hint'>Use the <strong>https://</strong> hostname URL from the phone (not the IP). Install the <a href='/ca.crt' style='color:#1B5E20'>RubyCam root CA</a> on this PC once to remove certificate warnings, then bookmark the hostname URL.</p>
            <form method='POST' action='/auth' autocomplete='off'>
            <label for='pin'>PIN</label>
            <input id='pin' name='pin' type='password' inputmode='numeric' pattern='[0-9]{4}' maxlength='4' minlength='4' required autofocus placeholder='••••'>
            <button type='submit'>Connect</button>
            </form>
            $errBlock
            <p class='hint'>Bookmark this page — the hostname address stays the same each time.</p>
            </div></div>
            <script>
            try{
              if(new URLSearchParams(location.search).get('rc_e2e')==='1'){
                sessionStorage.setItem('rc_e2e','1');
              }
            }catch(e){}
            document.getElementById('pin').addEventListener('input',function(e){
              this.value=this.value.replace(/\D/g,'').slice(0,4);
              if(this.value.length===4){
                var form=this.form;
                if(form&&!form.dataset.submitting){
                  form.dataset.submitting='1';
                  if(form.requestSubmit) form.requestSubmit();
                  else form.submit();
                }
              }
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

    private fun listMedia(): List<RemoteMediaFile> = RubyCamMedia.list(context, rootDir)

    private fun serveIndex(client: Socket) {
        val files = listMedia()
        val totalBytes = files.sumOf { RubyCamMedia.contentLength(it) }
        val html = buildString {
            append("<!DOCTYPE html><html><head><meta charset='utf-8'>")
            append("<meta name='viewport' content='width=device-width, initial-scale=1'>")
            append("<title>RubyCam Files</title>")
            append("<style>")
            append("body{font-family:-apple-system,Roboto,sans-serif;background:#f5f5f5;margin:0;padding:16px;color:#222}")
            append("h2{color:#1B5E20;margin:8px 0 16px 0}")
            append(".actions{margin:0 0 16px 0}")
            append(".btn-danger{display:inline-block;background:#B71C1C;color:#fff;text-decoration:none;padding:12px 18px;border-radius:8px;font-weight:600}")
            append(".btn-danger.disabled{background:#bdbdbd;pointer-events:none}")
            append("ul{list-style:none;padding:0;margin:0}")
            append("li{background:#fff;margin:6px 0;border-radius:8px;box-shadow:0 1px 2px rgba(0,0,0,.08)}")
            append("li.file-row{display:flex;align-items:stretch}")
            append("a.file{display:flex;align-items:center;justify-content:space-between;flex:1;padding:14px 16px;color:#1B5E20;text-decoration:none;word-break:break-all;min-width:0}")
            append(".btn-delete{align-self:center;flex-shrink:0;background:#B71C1C;color:#fff;border:none;padding:10px 14px;margin:8px 12px 8px 0;border-radius:8px;font-weight:600;cursor:pointer;font-size:.85em;white-space:nowrap}")
            append(".btn-delete:disabled{background:#bdbdbd;cursor:default}")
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
            append(".vc-resume-top{display:none;background:#E8F5E9;border:1px solid #A5D6A7;border-radius:8px;padding:12px 16px;margin:0 0 12px 0;color:#1B5E20;font-size:.9em}")
            append(".vc-resume-banner{display:flex;align-items:center;gap:10px;padding:8px 16px;background:#FFF8E1;border-bottom:1px solid #FFE082;font-size:.85em;color:#5D4037}")
            append(".vc-resume-btn{flex-shrink:0;background:#1B5E20;color:#fff;border:none;padding:8px 14px;border-radius:6px;font-weight:600;cursor:pointer;font-size:.85em}")
            append(".vc-resume-btn:hover{background:#2E7D32}")
            append("li.file-row.vc-has-partial{box-shadow:0 0 0 2px #FFB300}")
            append("li.file-row.vc-on-disk{opacity:.85}")
            append("li.file-row.vc-on-disk a.file::after{content:' (on disk)';font-size:.8em;color:#2E7D32}")
            append("</style>")
            append(browserTransferScript())
            append("</head><body>")
            append("<h2>RubyCam \u2014 ").append(files.size).append(" file(s)</h2>")
            append("<p class='enc-note'>HTTPS encrypts transfers in transit; enter the PIN on the phone to connect. ")
            append("On Linux, Chrome uses a Save dialog (not Downloads folder access). Navigate to Downloads on first save if needed. ")
            append("On Windows/Mac you may choose your Downloads folder once. ")
            append("Resume uses the file on disk; any browser can continue the same <code>*.vcpartial</code>. ")
            append("Safe to stop or restart the server. Download-all streams immediately.</p>")
            append("<div id='vc-resume-top' class='vc-resume-top' role='status'>")
            append("Partial files on disk below — click <strong>Download</strong> or <strong>Resume</strong> to continue.</div>")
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
                append("<a class='btn-danger vc-dl' href='/download-all' data-filename='RubyCam.zip' ")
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
                    append("<li class='file-row'>")
                    append("<a class='file vc-dl' href='/file/").append(encoded).append("' data-filename='")
                    append(htmlEscape(item.displayName))
                    append("' data-plain-length='").append(RubyCamMedia.contentLength(item))
                    append("' onclick='return vcDownload(event,this);'>")
                    append("<span>").append(htmlEscape(item.displayName)).append("</span>")
                    append("<span class='size'>").append(formatBytes(RubyCamMedia.contentLength(item))).append("</span>")
                    append("</a>")
                    append("<button type='button' class='btn-delete' data-filename='")
                    append(htmlEscape(item.displayName))
                    append("' data-delete-url='/file/").append(encoded).append("/delete' ")
                    append("onclick='return vcDeleteFile(event,this);'>Delete</button>")
                    append("</li>")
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

    private fun serveFile(
        client: Socket,
        req: HttpRequest,
        encodedName: String,
        headOnly: Boolean,
    ) {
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
        val safeName = name.replace("\"", "")
        val meta = fileCache.meta(item)
        val total = meta.totalBytes
        val etag = fileTransferEtag(TransferFileCache.fingerprint(item))
        var range = parseHttpByteRange(req.headers["range"], total)
        if (range != null && !ifRangeMatchesEntity(req.headers["if-range"], etag)) {
            range = null
        }
        val (status, statusMsg, bodyStart, bodyEnd) =
            if (range == null) {
                ResponseRange(200, "OK", 0L, total - 1)
            } else {
                ResponseRange(206, "Partial Content", range.start, range.endInclusive)
            }
        val bodyLen = bodyEnd - bodyStart + 1
        val extraHeaders = linkedMapOf<String, String>(
            "Content-Type" to mimeFor(name),
            "Accept-Ranges" to "bytes",
            "Content-Disposition" to "attachment; filename=\"${safeName.replace("\"", "")}\"",
            "X-RubyCam-Plain-Filename" to safeName,
            "X-RubyCam-Plain-Length" to meta.plainLength.toString(),
            "X-RubyCam-Resume" to "1",
            "X-RubyCam-Cache-Length" to fileCache.partialLength(item).toString(),
            "ETag" to etag,
        )
        if (status == 206) {
            extraHeaders["Content-Range"] = "bytes $bodyStart-$bodyEnd/$total"
        }
        if (headOnly) {
            respondHeaders(client, status, statusMsg, bodyLen, extraHeaders)
            return
        }
        // Empty files: bodyStart == 0 && total == 0 is valid (200 + 0 bytes), not unsatisfiable range.
        if (total > 0L && bodyStart >= total) {
            respond(client, 416, "Range Not Satisfiable", "text/plain; charset=utf-8", "Range beyond file.".toByteArray())
            return
        }
        if (!running) {
            respond(client, 503, "Service Unavailable", "text/plain; charset=utf-8", "Server stopped.".toByteArray())
            return
        }
        try {
            client.soTimeout = STREAM_SOCKET_READ_TIMEOUT_MS
            client.getOutputStream().use { rawOut ->
                val buffered = java.io.BufferedOutputStream(rawOut, 8192)
                writeResponseHeaders(buffered, status, statusMsg, bodyLen, extraHeaders)
                if (total > 0L) {
                    fileCache.streamPlain(
                        item,
                        buffered,
                        HttpByteRange(bodyStart, bodyEnd),
                    ) { running }
                }
                buffered.flush()
                rawOut.flush()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "file transfer aborted: ${e.message}")
        }
    }

    private fun uniqueZipEntryName(original: String, used: MutableSet<String>): String =
        TransferFormat.uniqueZipEntryName(original, used)

    /**
     * Zip and send in one pass — no temp file on the phone.
     * Source files are removed only after [handleDownloadAllComplete].
     */
    private fun serveDownloadAll(client: Socket) {
        val files = listMedia().sortedBy { it.displayName }
        if (files.isEmpty()) {
            respond(client, 200, "OK", "text/plain; charset=utf-8", "No files to download.".toByteArray())
            return
        }
        val zipName = "RubyCam-" +
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) +
            ".zip"
        val fp = files.joinToString("|") { "${it.displayName}:${RubyCamMedia.contentLength(it)}" }
        downloadAllSession = DownloadAllSession(files, zipName, fp)
        val plainTotal = files.sumOf { RubyCamMedia.contentLength(it) }
        if (!running) {
            respond(client, 503, "Service Unavailable", "text/plain; charset=utf-8", "Server stopped.".toByteArray())
            return
        }
        try {
            client.soTimeout = STREAM_SOCKET_READ_TIMEOUT_MS
            client.getOutputStream().use { rawOut ->
                val buffered = java.io.BufferedOutputStream(rawOut, 8192)
                val headers = linkedMapOf<String, String>(
                    "Content-Type" to "application/zip",
                    "Content-Disposition" to "attachment; filename=\"${zipName.replace("\"", "")}\"",
                    "X-RubyCam-Plain-Filename" to zipName,
                    "X-RubyCam-Plain-Length" to plainTotal.toString(),
                )
                writeResponseHeaders(buffered, 200, "OK", -1L, headers)
                ZipOutputStream(buffered).use { zos ->
                    val usedZipNames = mutableSetOf<String>()
                    for (item in files) {
                        if (!running) throw IOException("server stopped")
                        val entryName = uniqueZipEntryName(item.displayName, usedZipNames)
                        zos.putNextEntry(ZipEntry(entryName))
                        RubyCamMedia.openInputStream(context, item)?.use { input ->
                            copyWithAbortCheck(input, zos, shouldContinue = { running })
                        } ?: Log.w(TAG, "zip skip unreadable: ${item.displayName}")
                        zos.closeEntry()
                    }
                    zos.finish()
                }
                buffered.flush()
                rawOut.flush()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "download-all stream aborted: ${e.message}")
        }
    }

    private fun handleFileComplete(client: Socket, encodedName: String) {
        val name =
            try {
                URLDecoder.decode(encodedName.trimEnd('/'), "UTF-8")
            } catch (_: Throwable) {
                respond(client, 400, "Bad Request", "text/plain; charset=utf-8", "Bad name".toByteArray())
                return
            }
        if (name.contains('/') || name.contains('\\') || name == "." || name == "..") {
            respond(client, 400, "Bad Request", "text/plain; charset=utf-8", "Bad name".toByteArray())
            return
        }
        val item = listMedia().find { it.displayName == name }
        if (item == null) {
            respond(client, 404, "Not Found", "text/plain; charset=utf-8", "Not found".toByteArray())
            return
        }
        fileCache.clearItem(item)
        Log.i(TAG, "transfer cache cleared for $name after client complete")
        respond(client, 200, "OK", "application/json; charset=utf-8", """{"ok":true}""".toByteArray())
    }

    private fun handleFileDelete(client: Socket, encodedName: String) {
        val name =
            try {
                URLDecoder.decode(encodedName.trimEnd('/'), "UTF-8")
            } catch (_: Throwable) {
                respond(client, 400, "Bad Request", "text/plain; charset=utf-8", "Bad name".toByteArray())
                return
            }
        if (name.contains('/') || name.contains('\\') || name == "." || name == "..") {
            respond(client, 400, "Bad Request", "text/plain; charset=utf-8", "Bad name".toByteArray())
            return
        }
        val item = listMedia().find { it.displayName == name }
        if (item == null) {
            respond(client, 404, "Not Found", "text/plain; charset=utf-8", "Not found".toByteArray())
            return
        }
        if (!RubyCamMedia.delete(context, item)) {
            respond(client, 500, "Internal Server Error", "text/plain; charset=utf-8", "Delete failed".toByteArray())
            return
        }
        fileCache.clearItem(item)
        downloadAllSession?.let { session ->
            if (session.files.any { it.displayName == name }) {
                downloadAllSession = null
            }
        }
        Log.i(TAG, "browser deleted $name")
        respond(client, 200, "OK", "text/plain; charset=utf-8", "OK".toByteArray())
    }

    private fun handleDownloadAllComplete(client: Socket) {
        val session = downloadAllSession
        if (session == null) {
            respond(client, 409, "Conflict", "text/plain; charset=utf-8", "No active download-all.".toByteArray())
            return
        }
        try {
            onFilesDelivered?.invoke(session.files)
        } catch (e: Throwable) {
            Log.e(TAG, "onFilesDelivered handler threw", e)
        }
        downloadAllSession = null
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
        if (bodyLen >= 0L) {
            sb.append("Content-Length: ").append(bodyLen).append("\r\n")
        }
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

    private fun formatBytes(bytes: Long): String = TransferFormat.formatBytesSi(bytes)

    companion object {
        private const val TAG = "FileHttpServer"
        /**
         * Concurrent client handler threads; small pools lock the server when downloads stall
         * (browser pause / slow ACK). Socket read timeout does not unblock stuck writes.
         */
        private const val CLIENT_HANDLING_THREADS = 12
        /** Best-effort: applies to blocking *reads*, not stalled writes — see JDK [java.net.Socket.setSoTimeout]. */
        private const val STREAM_SOCKET_READ_TIMEOUT_MS = 300_000
        private const val SESSION_COOKIE = "rc_session"
        /** After this many *consecutive* wrong-PIN requests the server triggers a hard lockout. */
        const val DEFAULT_MAX_AUTH_FAILURES = 10

        private fun browserTransferScript(): String = """
            <script>
            (function(){
              var PAINT_MS=200;
              var PARTIAL_EXT='.vcpartial';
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
                var x=Math.round(Number(n));
                if(!isFinite(x))x=0;
                if(x<1000)return x===1?'1 byte':x+' bytes';
                if(x<1000000)return (x/1000).toFixed(1)+' kB';
                if(x<1000000000)return (x/1000000).toFixed(1)+' MB';
                return (x/1000000000).toFixed(1)+' GB';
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
                if(b>0) line+=' '+fmtBytes(b);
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
              function vcIsNetworkError(e){
                if(!e) return false;
                if(e.vcCode==='network'||e.vcCode==='truncated') return true;
                var msg=(e.message||String(e)).toLowerCase();
                return msg.indexOf('failed to fetch')>=0||msg.indexOf('network error')>=0||msg.indexOf('load failed')>=0||msg.indexOf('cannot reach phone')>=0||e.name==='TypeError';
              }
              async function vcFetchServer(url,opts){
                try{
                  return await fetch(url,opts||{credentials:'include'});
                }catch(netErr){
                  throw vcErr('network','Cannot reach phone: '+(netErr&&netErr.message?netErr.message:String(netErr)));
                }
              }
              function parseFileTotalHeaders(head,total,finalFilename){
                var cl=head.headers.get('Content-Length');
                if(cl) total=parseInt(cl,10);
                var pf=head.headers.get('X-RubyCam-Plain-Filename');
                if(pf) finalFilename=pf;
                var pl=head.headers.get('X-RubyCam-Plain-Length');
                if(pl) total=parseInt(pl,10);
                var etag=head.headers.get('ETag');
                return {total:total,finalFilename:finalFilename,etag:etag};
              }
              function tempFilename(finalName){
                if(!finalName) return 'download'+PARTIAL_EXT;
                if(finalName.slice(-PARTIAL_EXT.length)===PARTIAL_EXT) return finalName;
                return finalName+PARTIAL_EXT;
              }
              function isTempFilename(name){
                return !!name&&name.slice(-PARTIAL_EXT.length)===PARTIAL_EXT;
              }
              function finalFromTemp(name){
                if(!name||!isTempFilename(name)) return name;
                return name.slice(0,-PARTIAL_EXT.length);
              }
              function mergeUint8Arrays(arrays){
                var total=0,i;
                for(i=0;i<arrays.length;i++) total+=arrays[i].length;
                var out=new Uint8Array(total),off=0;
                for(i=0;i<arrays.length;i++){out.set(arrays[i],off);off+=arrays[i].length;}
                return out;
              }
              function triggerBrowserDownload(blob,filename){
                var blobUrl=URL.createObjectURL(blob);
                var a=document.createElement('a');
                a.href=blobUrl;a.download=filename||'download';a.style.display='none';
                document.body.appendChild(a);a.click();
                setTimeout(function(){URL.revokeObjectURL(blobUrl);a.remove();},2000);
              }
              var IDB_NAME='RubyCamTransfer';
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
              var META_DOWNLOADS_KEY='meta:downloadsDir';
              var META_FILE_PARTIAL_PREFIX='file:partial:';
              var META_FILE_FINAL_PREFIX='file:final:';
              var META_FILE_FINAL_PENDING_PREFIX='file:final-pending:';
              async function clearFinalPending(finalFilename){
                await idbDel(META_FILE_FINAL_PENDING_PREFIX+finalFilename);
              }
              async function promoteFinalHandle(finalFilename,handle){
                await storeFileHandle(META_FILE_FINAL_PREFIX+finalFilename,handle);
                await clearFinalPending(finalFilename);
              }
              function vcResumeKey(finalFilename){
                return 'rc_resume:'+(finalFilename||'download');
              }
              function vcMarkResumeNeeded(finalFilename){
                try{localStorage.setItem(vcResumeKey(finalFilename),'1');}catch(e){}
              }
              function vcClearResumeNeeded(finalFilename){
                try{localStorage.removeItem(vcResumeKey(finalFilename));}catch(e){}
              }
              function vcResumeNeeded(finalFilename){
                try{return localStorage.getItem(vcResumeKey(finalFilename))==='1';}catch(e){return false;}
              }
              function vcPinnedOnDiskKey(finalFilename){
                return 'rc_pin_on_disk:'+(finalFilename||'download');
              }
              function vcPinOnDisk(finalFilename,expectedTotal){
                if(!finalFilename) return;
                try{
                  sessionStorage.setItem(vcPinnedOnDiskKey(finalFilename),JSON.stringify({total:expectedTotal||0,t:Date.now()}));
                }catch(e){}
              }
              function vcUnpinOnDisk(finalFilename){
                try{sessionStorage.removeItem(vcPinnedOnDiskKey(finalFilename));}catch(e){}
              }
              function vcReadPinnedOnDisk(finalFilename){
                try{
                  var raw=sessionStorage.getItem(vcPinnedOnDiskKey(finalFilename));
                  if(!raw) return null;
                  var o=JSON.parse(raw);
                  if(!o||typeof o.total!=='number') return null;
                  return o;
                }catch(e){return null;}
              }
              function vcPinnedOnDiskActive(finalFilename,fileTotal){
                var p=vcReadPinnedOnDisk(finalFilename);
                if(!p) return false;
                if(fileTotal&&p.total!==fileTotal) return false;
                return true;
              }
              function vcPickBasename(fn){
                if(!fn) return '';
                var s=(''+fn).replace(/\\/g,'/');
                var i=s.lastIndexOf('/');
                return i>=0?s.slice(i+1):s;
              }
              function vcNormalizePickName(fn){
                if(!fn) return '';
                try{return vcPickBasename(fn).normalize('NFC');}catch(e){return vcPickBasename(fn);}
              }
              function vcPickNameMatchesListed(picked,listed){
                if(!picked&&!listed) return true;
                var a=vcNormalizePickName(picked);
                var b=vcNormalizePickName(listed);
                if(a===b) return true;
                try{
                  if(a.toLowerCase()===b.toLowerCase()) return true;
                }catch(te){}
                return false;
              }
              function vcFinalCacheKey(finalFilename){
                return 'rc_final:'+(finalFilename||'download');
              }
              function vcReadFinalCache(finalFilename){
                try{
                  var raw=localStorage.getItem(vcFinalCacheKey(finalFilename));
                  if(!raw) return null;
                  var o=JSON.parse(raw);
                  if(!o||typeof o.size!=='number'||o.size<=0) return null;
                  return o;
                }catch(e){return null;}
              }
              function vcWriteFinalCache(finalFilename,size){
                try{
                  localStorage.setItem(vcFinalCacheKey(finalFilename),JSON.stringify({size:size,savedAt:Date.now()}));
                }catch(e){}
              }
              function vcClearFinalCache(finalFilename){
                try{localStorage.removeItem(vcFinalCacheKey(finalFilename));}catch(e){}
              }
              function probeCompleteFromCache(finalFilename,expectedTotal){
                var cached=vcReadFinalCache(finalFilename);
                if(!cached) return null;
                if(expectedTotal&&cached.size!==expectedTotal) return null;
                return cached;
              }
              async function clearStaleFinalIfUnverified(finalFilename,expectedTotal){
                var finalRaw=await idbGet(META_FILE_FINAL_PREFIX+finalFilename);
                if(!finalRaw) return;
                var finalV=await tryVerifyPartialHandle(finalRaw,false);
                if(!finalV.ok){
                  if(finalV.reason==='not_found'){
                    await idbDel(META_FILE_FINAL_PREFIX+finalFilename);
                    vcClearFinalCache(finalFilename);
                  }
                }else if(expectedTotal&&finalV.size!==expectedTotal){
                  vcClearFinalCache(finalFilename);
                }
              }
              function preferSavePickerMode(){
                if(!window.showSaveFilePicker) return false;
                if(!window.showDirectoryPicker) return true;
                try{
                  if(/Linux/i.test(navigator.userAgent)) return true;
                }catch(e){}
                return false;
              }
              function applyPickerStartIn(opts,startInHandle){
                if(startInHandle){
                  opts.startIn=startInHandle;
                }else if(!preferSavePickerMode()){
                  try{opts.startIn='downloads';}catch(se){}
                }
                return opts;
              }
              function savePickerOpts(suggestedName,startInHandle,forFinal){
                var opts={suggestedName:suggestedName,id:forFinal?'rubycam-final':'rubycam-partial'};
                return applyPickerStartIn(opts,startInHandle);
              }
              function openPickerOpts(startInHandle){
                var opts={
                  multiple:false,
                  id:'rubycam-partial',
                  types:[{description:'Partial download',accept:{'*/*':['.vcpartial']}}]
                };
                return applyPickerStartIn(opts,startInHandle);
              }
              function openFinalPickerOpts(startInHandle){
                var opts={
                  multiple:false,
                  id:'rubycam-final',
                  types:[{description:'Media file',accept:{'video/*':['.mp4','.mov','.mkv'],'image/*':['.jpg','.jpeg','.png','.webp'],'*/*':[]}}]
                };
                return applyPickerStartIn(opts,startInHandle);
              }
              async function getPickerStartInHandle(tempName,finalFilename){
                if(tempName){
                  var part=await getStoredFileHandle(META_FILE_PARTIAL_PREFIX+tempName);
                  if(part) return part;
                }
                if(finalFilename){
                  var finPending=await getStoredFileHandle(META_FILE_FINAL_PENDING_PREFIX+finalFilename);
                  if(finPending) return finPending;
                  var fin=await getStoredFileHandle(META_FILE_FINAL_PREFIX+finalFilename);
                  if(fin) return fin;
                }
                return null;
              }
              async function getOpfsDownloadsDir(){
                if(!navigator.storage||!navigator.storage.getDirectory) return null;
                return navigator.storage.getDirectory();
              }
              async function getStoredFileHandle(key,requestIfNeeded){
                var h=await idbGet(key);
                if(!h) return null;
                if(await verifyHandlePermission(h,requestIfNeeded!==false)) return h;
                return null;
              }
              async function storeFileHandle(key,handle){
                if(handle) await idbPut(key,handle);
              }
              async function tryVerifyPartialHandle(handle,requestIfNeeded){
                if(requestIfNeeded===undefined) requestIfNeeded=true;
                if(!handle) return {ok:false,reason:'missing'};
                try{
                  if(!(await verifyHandlePermission(handle,requestIfNeeded))){
                    if(!requestIfNeeded&&typeof handle.queryPermission==='function'){
                      var pq=await handle.queryPermission({mode:'readwrite'});
                      if(pq==='prompt') return {ok:false,reason:'prompt'};
                    }
                    return {ok:false,reason:'denied'};
                  }
                  var f=await handle.getFile();
                  return {ok:true,handle:handle,size:f.size,name:f.name||''};
                }catch(e){
                  if(e&&e.name==='NotFoundError') return {ok:false,reason:'not_found'};
                  throw e;
                }
              }
              function vcIsResuming(disk,name){
                return !!(disk&&(disk.kind==='partial'||disk.kind==='partial_complete'||disk.kind==='stale_partial'))||vcResumeNeeded(name);
              }
              async function recoverPartialHandle(ctx,tempName,finalFilename,diskPartial){
                var useTemp=tempName;
                var hadPartial=diskPartial&&(diskPartial.kind==='partial'||diskPartial.kind==='partial_complete');
                if(hadPartial){
                  useTemp=diskPartial.tempName||tempName;
                  var verified=await tryVerifyPartialHandle(diskPartial.handle);
                  if(verified.ok&&verified.size>0){
                    return {handle:verified.handle,bytesWritten:verified.size,tempName:useTemp};
                  }
                  await idbDel(META_FILE_PARTIAL_PREFIX+useTemp);
                  vcMarkResumeNeeded(finalFilename);
                }
                var tryOpen=vcResumeNeeded(finalFilename)||hadPartial;
                if(!tryOpen) return null;
                vcStatus('Select the existing .vcpartial file in Downloads to resume.');
                var handle=await resolvePartialHandleFileMode(useTemp,finalFilename,null,tryOpen);
                if(!handle) return null;
                var verified2=await tryVerifyPartialHandle(handle);
                if(!verified2.ok){
                  throw vcErr('stale_handle','Partial file no longer accessible on disk.');
                }
                return {handle:verified2.handle,bytesWritten:verified2.size,tempName:useTemp};
              }
              async function resolveDiskContext(){
                if(vcE2eMode()||vcAgentDiskMode()){
                  var testDir=await getOpfsDownloadsDir();
                  if(testDir) return {mode:'dir',dirHandle:testDir};
                }
                if(preferSavePickerMode()){
                  await idbDel(META_DOWNLOADS_KEY);
                  return {mode:'file',dirHandle:null};
                }
                var stored=await idbGet(META_DOWNLOADS_KEY);
                if(stored&&await verifyHandlePermission(stored)){
                  return {mode:'dir',dirHandle:stored};
                }
                if(!window.showDirectoryPicker){
                  if(window.showSaveFilePicker) return {mode:'file',dirHandle:null};
                  return null;
                }
                vcStatus('Choose your Downloads folder (one time).');
                try{
                  var picked=await window.showDirectoryPicker({mode:'readwrite'});
                  await idbPut(META_DOWNLOADS_KEY,picked);
                  return {mode:'dir',dirHandle:picked};
                }catch(e){
                  if(e&&e.name==='AbortError') return null;
                  if(window.showSaveFilePicker) return {mode:'file',dirHandle:null};
                  throw e;
                }
              }
              async function getDownloadsDirIfGranted(){
                if(vcE2eMode()||vcAgentDiskMode()) return getOpfsDownloadsDir();
                var stored=await idbGet(META_DOWNLOADS_KEY);
                if(stored&&await verifyHandlePermission(stored)) return stored;
                return null;
              }
              async function tryGetFileInDir(dirHandle,name){
                if(!dirHandle||!name) return null;
                try{
                  var fh=await dirHandle.getFileHandle(name,{create:false});
                  var f=await fh.getFile();
                  return {handle:fh,size:f.size};
                }catch(e){
                  if(e&&e.name==='NotFoundError') return null;
                  throw e;
                }
              }
              async function clearStaleCacheIfNoHandles(finalFilename){
                if(!vcReadFinalCache(finalFilename)) return;
                var tempName=tempFilename(finalFilename);
                var hasFinal=await idbGet(META_FILE_FINAL_PREFIX+finalFilename);
                var hasPending=await idbGet(META_FILE_FINAL_PENDING_PREFIX+finalFilename);
                var hasPart=await idbGet(META_FILE_PARTIAL_PREFIX+tempName);
                if(!hasFinal&&!hasPending&&!hasPart){
                  vcClearFinalCache(finalFilename);
                }
              }
              async function clearStalePendingFinal(finalFilename){
                var pending=await idbGet(META_FILE_FINAL_PENDING_PREFIX+finalFilename);
                if(!pending) return;
                var v=await tryVerifyPartialHandle(pending,false);
                if(!v.ok&&v.reason==='not_found'){
                  await idbDel(META_FILE_FINAL_PENDING_PREFIX+finalFilename);
                }
              }
              async function migrateStalePreallocatedFinal(finalFilename,expectedTotal){
                if(!expectedTotal) return;
                var finalRaw=await idbGet(META_FILE_FINAL_PREFIX+finalFilename);
                if(!finalRaw) return;
                var finalV=await tryVerifyPartialHandle(finalRaw,false);
                if(!finalV.ok||finalV.size===expectedTotal) return;
                var tempName=tempFilename(finalFilename);
                var partRaw=await idbGet(META_FILE_PARTIAL_PREFIX+tempName);
                if(!partRaw) return;
                var partV=await tryVerifyPartialHandle(partRaw,false);
                if(partV.ok&&partV.size>0){
                  await storeFileHandle(META_FILE_FINAL_PENDING_PREFIX+finalFilename,finalRaw);
                  await idbDel(META_FILE_FINAL_PREFIX+finalFilename);
                  vcClearFinalCache(finalFilename);
                }
              }
              async function probeDownloadsForFile(dirHandle,finalFilename,expectedTotal){
                if(!dirHandle) return {kind:'none'};
                var tempName=tempFilename(finalFilename);
                var partState=null;
                var partF=await tryGetFileInDir(dirHandle,tempName);
                if(partF&&partF.size>0){
                  if(expectedTotal&&partF.size>=expectedTotal){
                    partState={kind:'partial_complete',size:partF.size,handle:partF.handle,tempName:tempName};
                  }else{
                    partState={kind:'partial',size:partF.size,handle:partF.handle,tempName:tempName};
                  }
                }
                var finalF=await tryGetFileInDir(dirHandle,finalFilename);
                if(finalF){
                  if(!expectedTotal||finalF.size===expectedTotal){
                    return {kind:'complete',size:finalF.size,finalFilename:finalFilename};
                  }
                  if(partState) return partState;
                  return {kind:'wrong_final',size:finalF.size,finalFilename:finalFilename};
                }
                if(partState) return partState;
                return {kind:'none'};
              }
              async function probeStoredFileHandles(finalFilename,expectedTotal){
                var tempName=tempFilename(finalFilename);
                await clearStalePendingFinal(finalFilename);
                await clearStaleCacheIfNoHandles(finalFilename);
                await migrateStalePreallocatedFinal(finalFilename,expectedTotal);
                await clearStaleFinalIfUnverified(finalFilename,expectedTotal);
                var partRaw=await idbGet(META_FILE_PARTIAL_PREFIX+tempName);
                var partState=null;
                if(partRaw){
                  var partV=await tryVerifyPartialHandle(partRaw,false);
                  if(partV.ok&&partV.size>0){
                    if(expectedTotal&&partV.size>=expectedTotal){
                      partState={kind:'partial_complete',size:partV.size,handle:partV.handle,tempName:tempName};
                    }else{
                      partState={kind:'partial',size:partV.size,handle:partV.handle,tempName:tempName};
                    }
                  }else if(partV.reason==='prompt'){
                    partState={kind:'partial',size:0,handle:partRaw,tempName:tempName};
                  }else if(partV.reason==='not_found'||partV.reason==='denied'){
                    await idbDel(META_FILE_PARTIAL_PREFIX+tempName);
                    partState={kind:'stale_partial',tempName:tempName};
                  }
                }
                var finalRaw=await idbGet(META_FILE_FINAL_PREFIX+finalFilename);
                if(finalRaw){
                  var finalV=await tryVerifyPartialHandle(finalRaw,false);
                  if(finalV.ok){
                    if(!expectedTotal||finalV.size===expectedTotal){
                      vcWriteFinalCache(finalFilename,finalV.size);
                      return {kind:'complete',size:finalV.size,finalFilename:finalFilename};
                    }
                    if(partState&&(partState.kind==='partial'||partState.kind==='partial_complete')){
                      return partState;
                    }
                    vcClearFinalCache(finalFilename);
                    return {kind:'wrong_final',size:finalV.size,finalFilename:finalFilename};
                  }
                  if(finalV.reason==='not_found'){
                    await idbDel(META_FILE_FINAL_PREFIX+finalFilename);
                    vcClearFinalCache(finalFilename);
                  }else if(finalV.reason==='denied'){
                    if(partState) return partState;
                    var cachedDenied=vcReadFinalCache(finalFilename);
                    if(cachedDenied&&expectedTotal&&cachedDenied.size===expectedTotal){
                      return {kind:'complete_unverified',finalFilename:finalFilename};
                    }
                    return {kind:'complete_unverified',finalFilename:finalFilename};
                  }else if(finalV.reason==='prompt'){
                    if(partState&&(partState.kind==='partial'||partState.kind==='partial_complete')){
                      return partState;
                    }
                    var cachedPrompt=vcReadFinalCache(finalFilename);
                    if(cachedPrompt&&expectedTotal&&cachedPrompt.size===expectedTotal){
                      return {kind:'complete_unverified',finalFilename:finalFilename};
                    }
                    return {kind:'complete_unverified',finalFilename:finalFilename};
                  }
                }
                if(partState) return partState;
                return {kind:'none'};
              }
              function markFileRowOnDisk(row){
                if(!row) return;
                row.querySelectorAll('.vc-resume-banner').forEach(function(b){b.remove();});
                row.classList.remove('vc-has-partial');
                row.classList.add('vc-on-disk');
              }
              async function clearPartialStateForFinal(finalFilename){
                var tempName=tempFilename(finalFilename);
                await idbDel(META_FILE_PARTIAL_PREFIX+tempName);
                await clearFinalPending(finalFilename);
                vcClearResumeNeeded(finalFilename);
              }
              async function openExistingFinalHandle(finalFilename,expectedTotal,options){
                if(!window.showOpenFilePicker||!expectedTotal) return null;
                options=options||{};
                try{
                  var tempName=tempFilename(finalFilename);
                  var startIn=await getPickerStartInHandle(tempName,finalFilename);
                  var handles=await window.showOpenFilePicker(openFinalPickerOpts(startIn));
                  var opened=handles[0];
                  if(!opened) return null;
                  var existing=await opened.getFile();
                  var nm=existing.name||'';
                  var nameOk=vcPickNameMatchesListed(nm,finalFilename||'');
                  if(!nameOk){
                    if(existing.size===expectedTotal){
                      if(!confirm('Selected file "'+nm+'" does not exactly match "'+finalFilename+'" but the size matches. Use this file?')){
                        return null;
                      }
                    }else{
                      alert('Locate is for THIS row only.\nListed file: '+finalFilename+' ('+fmtBytes(expectedTotal)+')\nSelected: '+nm+' ('+fmtBytes(existing.size)+')\n\nDifferent names usually mean different videos. Scroll to the row for "'+nm+'" and click Locate beside that name, OR pick '+finalFilename+' from disk.');
                      return null;
                    }
                  }
                  if(existing.size!==expectedTotal){
                    if(options.offerReplace&&confirm('Selected file size ('+fmtBytes(existing.size)+') differs from expected ('+fmtBytes(expectedTotal)+'). Replace with a fresh download?')){
                      await storeFileHandle(META_FILE_FINAL_PREFIX+finalFilename,opened);
                      await clearPartialStateForFinal(finalFilename);
                      vcClearFinalCache(finalFilename);
                      vcPinOnDisk(finalFilename,expectedTotal);
                      return {kind:'replace',handle:opened,finalFilename:finalFilename};
                    }
                    alert('Selected file size ('+fmtBytes(existing.size)+') does not match expected ('+fmtBytes(expectedTotal)+').');
                    return null;
                  }
                  await storeFileHandle(META_FILE_FINAL_PREFIX+finalFilename,opened);
                  vcWriteFinalCache(finalFilename,existing.size);
                  await clearPartialStateForFinal(finalFilename);
                  vcPinOnDisk(finalFilename,expectedTotal);
                  return {kind:'complete',size:existing.size,finalFilename:finalFilename};
                }catch(e){
                  if(e&&e.name==='AbortError') return null;
                  throw e;
                }
              }
              async function copyFileToHandle(srcFile,destHandle){
                var writable=await destHandle.createWritable();
                try{
                  if(srcFile.stream){
                    var reader=srcFile.stream().getReader();
                    while(true){
                      var part=await reader.read();
                      if(part.done) break;
                      if(part.value&&part.value.length) await writable.write(part.value);
                    }
                  }else{
                    await writable.write(new Uint8Array(await srcFile.arrayBuffer()));
                  }
                }finally{
                  try{await writable.close();}catch(ce){}
                }
              }
              async function pickFinalSaveHandle(finalFilename,startInHandle){
                if(!window.showSaveFilePicker) return null;
                if(!startInHandle){
                  startInHandle=await getPickerStartInHandle(tempFilename(finalFilename),finalFilename);
                }
                if(!startInHandle&&preferSavePickerMode()){
                  vcStatus('Choose where to save '+finalFilename+' (same folder as the partial file).');
                }
                try{
                  return await window.showSaveFilePicker(savePickerOpts(finalFilename,startInHandle,true));
                }catch(e){
                  if(e&&e.name==='AbortError') return null;
                  throw e;
                }
              }
              async function ensureFinalSaveHandle(finalFilename,partialHandle){
                var existing=await getStoredFileHandle(META_FILE_FINAL_PENDING_PREFIX+finalFilename);
                if(existing){
                  var verified=await tryVerifyPartialHandle(existing);
                  if(verified.ok) return existing;
                  await idbDel(META_FILE_FINAL_PENDING_PREFIX+finalFilename);
                }
                var startIn=partialHandle||await getPickerStartInHandle(tempFilename(finalFilename),finalFilename);
                var picked=await pickFinalSaveHandle(finalFilename,startIn);
                if(!picked) return null;
                await storeFileHandle(META_FILE_FINAL_PENDING_PREFIX+finalFilename,picked);
                return picked;
              }
              async function removePartialHandle(partialHandle){
                var partialRemoved=false;
                try{
                  if(partialHandle&&typeof partialHandle.remove==='function'){
                    await partialHandle.remove();
                    partialRemoved=true;
                  }
                }catch(re){}
                return partialRemoved;
              }
              async function verifyFinalFileHandle(handle,expectedSize){
                if(!handle) return {ok:false,reason:'missing'};
                var verified=await tryVerifyPartialHandle(handle);
                if(!verified.ok) return {ok:false,reason:verified.reason||'verify_failed'};
                if(expectedSize&&verified.size!==expectedSize){
                  return {ok:false,reason:'size_mismatch',size:verified.size};
                }
                return {ok:true,size:verified.size,handle:verified.handle||handle};
              }
              async function verifyFinalInDir(dirHandle,finalFilename,expectedSize){
                if(!dirHandle||!finalFilename) return {ok:false,reason:'missing'};
                var got=await tryGetFileInDir(dirHandle,finalFilename);
                if(!got) return {ok:false,reason:'not_found'};
                if(expectedSize&&got.size!==expectedSize){
                  return {ok:false,reason:'size_mismatch',size:got.size};
                }
                return {ok:true,size:got.size,handle:got.handle};
              }
              async function overwriteFinalFromPartial(partialHandle,finalFilename,destHandle,expectedSize){
                var srcFile=await partialHandle.getFile();
                var wantSize=expectedSize||srcFile.size;
                await copyFileToHandle(srcFile,destHandle);
                var verified=await verifyFinalFileHandle(destHandle,wantSize);
                if(!verified.ok){
                  throw vcErr('finalize_failed','Copy to final file failed (partial kept on disk).');
                }
                await promoteFinalHandle(finalFilename,destHandle);
                var partialRemoved=await removePartialHandle(partialHandle);
                return {name:finalFilename,partialRemoved:partialRemoved,verified:true,finalSize:verified.size};
              }
              async function finalizeViaSiblingCopy(partialHandle,finalFilename,expectedSize){
                if(typeof partialHandle.getParent!=='function') return null;
                try{
                  var parent=await partialHandle.getParent();
                  if(!parent||typeof parent.getFileHandle!=='function') return null;
                  var dest=await parent.getFileHandle(finalFilename,{create:true});
                  var srcFile=await partialHandle.getFile();
                  var wantSize=expectedSize||srcFile.size;
                  await copyFileToHandle(srcFile,dest);
                  var verified=await verifyFinalFileHandle(dest,wantSize);
                  if(!verified.ok) return null;
                  await promoteFinalHandle(finalFilename,dest);
                  var partialRemoved=await removePartialHandle(partialHandle);
                  return {name:finalFilename,partialRemoved:partialRemoved,verified:true,finalSize:verified.size};
                }catch(e){
                  console.warn('sibling copy finalize failed',e);
                  return null;
                }
              }
              async function finalizePartialHandleFileMode(partialHandle,finalFilename,expectedSize){
                expectedSize=expectedSize||0;
                var finalHandle=await getStoredFileHandle(META_FILE_FINAL_PENDING_PREFIX+finalFilename);
                if(!finalHandle){
                  finalHandle=await getStoredFileHandle(META_FILE_FINAL_PREFIX+finalFilename);
                }
                if(finalHandle){
                  var finalVerified=await tryVerifyPartialHandle(finalHandle);
                  if(finalVerified.ok){
                    try{
                      return await overwriteFinalFromPartial(partialHandle,finalFilename,finalHandle,expectedSize);
                    }catch(copyErr){
                      if(copyErr&&copyErr.vcCode==='finalize_failed') throw copyErr;
                      console.warn('finalize copy to stored final failed',copyErr);
                    }
                  }else if(finalVerified.reason==='not_found'){
                    await idbDel(META_FILE_FINAL_PENDING_PREFIX+finalFilename);
                    await idbDel(META_FILE_FINAL_PREFIX+finalFilename);
                  }
                }
                var sibling=await finalizeViaSiblingCopy(partialHandle,finalFilename,expectedSize);
                if(sibling){
                  await clearFinalPending(finalFilename);
                  return sibling;
                }
                if(typeof partialHandle.move==='function'){
                  try{
                    await partialHandle.move(finalFilename);
                    var moved=await partialHandle.getFile();
                    if(expectedSize&&moved.size!==expectedSize){
                      throw vcErr('finalize_failed','Final file size mismatch after rename.');
                    }
                    await promoteFinalHandle(finalFilename,partialHandle);
                    return {name:finalFilename,partialRemoved:true,verified:true,finalSize:moved.size};
                  }catch(moveErr){
                    if(moveErr&&moveErr.vcCode==='finalize_failed') throw moveErr;
                    console.warn('handle.move failed in file mode',moveErr);
                  }
                }
                throw vcErr('finalize_failed','Could not save final file. Your .vcpartial is unchanged — click Finish again.');
              }
              async function probeDiskState(ctx,finalFilename,expectedTotal){
                if(ctx&&ctx.mode==='dir'&&ctx.dirHandle){
                  return probeDownloadsForFile(ctx.dirHandle,finalFilename,expectedTotal);
                }
                return probeStoredFileHandles(finalFilename,expectedTotal);
              }
              async function pickPartialSaveHandle(tempName,finalFilename,startInHandle){
                if(!window.showSaveFilePicker) throw new Error('Save picker not available.');
                if(!startInHandle){
                  startInHandle=await getPickerStartInHandle(tempName,finalFilename);
                }
                if(!startInHandle&&preferSavePickerMode()){
                  vcStatus('Navigate to Downloads and save '+tempName+' there.');
                }
                try{
                  return await window.showSaveFilePicker(savePickerOpts(tempName,startInHandle,false));
                }catch(e){
                  if(e&&e.name==='AbortError') return null;
                  throw e;
                }
              }
              async function openPartialSaveHandle(tempName,finalFilename,startInHandle){
                if(!window.showOpenFilePicker) return null;
                if(!startInHandle){
                  startInHandle=await getPickerStartInHandle(tempName,finalFilename);
                }
                try{
                  var handles=await window.showOpenFilePicker(openPickerOpts(startInHandle));
                  return handles[0];
                }catch(e){
                  if(e&&e.name==='AbortError') return null;
                  throw e;
                }
              }
              async function resolvePartialHandleFileMode(tempName,finalFilename,diskPartial,tryOpenExisting){
                if(diskPartial&&(diskPartial.kind==='partial'||diskPartial.kind==='partial_complete')){
                  return diskPartial.handle;
                }
                var startIn=await getPickerStartInHandle(tempName,finalFilename);
                if(tryOpenExisting){
                  var opened=await openPartialSaveHandle(tempName,finalFilename,startIn);
                  if(opened){
                    var existing=await opened.getFile();
                    if(existing.size>0){
                      if(existing.name&&tempName&&existing.name!==tempName){
                        if(!confirm('Selected file "'+existing.name+'" may not match "'+tempName+'". Continue resuming?')){
                          return null;
                        }
                      }
                      await storeFileHandle(META_FILE_PARTIAL_PREFIX+tempName,opened);
                      return opened;
                    }
                    if(!confirm('Selected partial file is empty.\n\nIf it was recreated or wiped, tap OK to choose where to SAVE a fresh '+tempName+' and restart the download from the beginning.')){
                      return null;
                    }
                  }else{
                    if(!confirm('No partial file was selected.\n\nIf your .vcpartial was deleted or gone, tap OK to start downloading again — you will pick where to SAVE a new '+tempName+'.')){
                      return null;
                    }
                  }
                  try{await idbDel(META_FILE_PARTIAL_PREFIX+tempName);}catch(d0){}
                  vcClearResumeNeeded(finalFilename);
                }
                var picked=await pickPartialSaveHandle(tempName,finalFilename,startIn);
                if(!picked) return null;
                await storeFileHandle(META_FILE_PARTIAL_PREFIX+tempName,picked);
                return picked;
              }
              async function notifyFileComplete(fileUrl){
                try{
                  var completeUrl=fileUrl.replace(/\/?$/,'')+'/complete';
                  await fetch(completeUrl,{method:'POST',credentials:'include'});
                }catch(e){console.warn('file complete notify failed',e);}
              }
              async function readResponseToWritable(res,writable,bytesWritten,total,onProgress){
                if(!res.body||!res.body.getReader){
                  var buf=await res.arrayBuffer();
                  if(buf.byteLength){
                    await writable.write(new Uint8Array(buf));
                    bytesWritten+=buf.byteLength;
                    if(onProgress) onProgress(bytesWritten,total);
                  }
                  return bytesWritten;
                }
                var reader=res.body.getReader();
                while(true){
                  var part;
                  try{part=await reader.read();}
                  catch(readErr){
                    throw vcErr('truncated','Download interrupted: '+(readErr&&readErr.message?readErr.message:String(readErr)));
                  }
                  if(part.done) break;
                  if(!part.value||!part.value.length) continue;
                  await writable.write(part.value);
                  bytesWritten+=part.value.length;
                  if(onProgress) onProgress(bytesWritten,total);
                }
                return bytesWritten;
              }
              async function appendResponseToHandle(handle,res,bytesWritten,total,onProgress){
                try{
                if(bytesWritten<=0){
                  var fresh=await handle.createWritable();
                  try{
                    return await readResponseToWritable(res,fresh,0,total,onProgress);
                  }finally{
                    try{await fresh.close();}catch(ce){}
                  }
                }
                var writable=await handle.createWritable({keepExistingData:true});
                var seekOk=false;
                try{
                  if(typeof writable.seek==='function'){
                    await writable.seek(bytesWritten);
                    seekOk=true;
                    return await readResponseToWritable(res,writable,bytesWritten,total,onProgress);
                  }
                }finally{
                  if(seekOk){
                    try{await writable.close();}catch(ce){}
                  }else{
                    try{await writable.close();}catch(ce){}
                  }
                }
                var existing=await handle.getFile();
                var existingU8=new Uint8Array(await existing.arrayBuffer());
                var merged=await readResponseToBuffer(res,existingU8,onProgress);
                var rewrite=await handle.createWritable();
                try{
                  await rewrite.write(merged.u8);
                }finally{
                  try{await rewrite.close();}catch(ce){}
                }
                return merged.bytesWritten;
                }catch(e){
                  if(e&&e.name==='NotFoundError'){
                    throw vcErr('stale_handle','Partial file no longer on disk.');
                  }
                  throw e;
                }
              }
              async function readResponseToBuffer(res,existingU8,onProgress){
                var parts=existingU8&&existingU8.byteLength?[existingU8]:[];
                var bytesWritten=existingU8?existingU8.byteLength:0;
                if(!res.body||!res.body.getReader){
                  var buf=await res.arrayBuffer();
                  if(buf.byteLength){
                    parts.push(new Uint8Array(buf));
                    bytesWritten+=buf.byteLength;
                    if(onProgress) onProgress(bytesWritten);
                  }
                  return {u8:mergeUint8Arrays(parts),bytesWritten:bytesWritten};
                }
                var reader=res.body.getReader();
                while(true){
                  var part;
                  try{part=await reader.read();}
                  catch(readErr){
                    throw vcErr('truncated','Download interrupted: '+(readErr&&readErr.message?readErr.message:String(readErr)));
                  }
                  if(part.done) break;
                  if(!part.value||!part.value.length) continue;
                  parts.push(part.value);
                  bytesWritten+=part.value.length;
                  if(onProgress) onProgress(bytesWritten);
                }
                return {u8:mergeUint8Arrays(parts),bytesWritten:bytesWritten};
              }
              async function resolveFileTotal(url,total,finalFilename){
                var head=await vcFetchServer(url,{method:'HEAD',credentials:'include'});
                if(!head.ok) throw vcErr('network','Phone server not ready (HTTP '+head.status+'). Wait for connection, then try again.');
                return parseFileTotalHeaders(head,total,finalFilename);
              }
              async function vcPreflightDownload(url,total,finalFilename){
                return resolveFileTotal(url,total,finalFilename);
              }
              function fetchRangeHeaders(bytesWritten,etag){
                var h={};
                if(bytesWritten>0) h['Range']='bytes='+bytesWritten+'-';
                if(bytesWritten>0&&etag) h['If-Range']=etag;
                return h;
              }
              async function removePartialFromDir(dirHandle,tempName){
                if(!dirHandle||!tempName||typeof dirHandle.removeEntry!=='function') return;
                try{await dirHandle.removeEntry(tempName);}catch(re){}
              }
              async function checkResumeRangeResponse(res,bytesWritten,sentRange,dirHandle,tempName){
                if(bytesWritten<=0||!sentRange||res.status!==200) return;
                await removePartialFromDir(dirHandle,tempName);
                throw new Error('File changed on phone — partial download cleared. Please start again.');
              }
              function vcE2eMode(){
                try{
                  if(new URLSearchParams(location.search).get('rc_e2e')==='1'){
                    try{sessionStorage.setItem('rc_e2e','1');}catch(se){}
                    return true;
                  }
                  try{return sessionStorage.getItem('rc_e2e')==='1';}catch(se2){return false;}
                }catch(e){return false;}
              }
              function vcAgentDiskMode(){
                try{
                  if(new URLSearchParams(location.search).get('rc_agent_disk')==='1'){
                    try{sessionStorage.setItem('rc_agent_disk','1');}catch(se){}
                    return true;
                  }
                  try{return sessionStorage.getItem('rc_agent_disk')==='1';}catch(se2){return false;}
                }catch(e){return false;}
              }
              async function mirrorPartialToDownloads(tempName,handle,bytesWritten){
                if(!vcAgentDiskMode()||!handle||bytesWritten<=0) return;
                try{
                  var agentFile=await handle.getFile();
                  var blob=agentFile.slice(0,bytesWritten);
                  await fetch('http://127.0.0.1:9876/mirror?'+new URLSearchParams({name:tempName}),{
                    method:'POST',body:blob
                  });
                }catch(mirErr){console.warn('agent disk mirror failed',mirErr);}
              }
              function diskDownloadSupported(){
                return !!(window.showDirectoryPicker||window.showSaveFilePicker||vcE2eMode()||vcAgentDiskMode());
              }
              async function verifyHandlePermission(handle,requestIfNeeded){
                if(requestIfNeeded===undefined) requestIfNeeded=true;
                if(!handle||typeof handle.queryPermission!=='function') return true;
                var mode={mode:'readwrite'};
                if((await handle.queryPermission(mode))==='granted') return true;
                if(!requestIfNeeded) return false;
                if(typeof handle.requestPermission!=='function') return false;
                return (await handle.requestPermission(mode))==='granted';
              }
              async function createPartialInDir(dirHandle,tempName){
                if(!dirHandle) throw new Error('Downloads folder not available.');
                if(!await verifyHandlePermission(dirHandle)) throw new Error('Downloads folder permission denied.');
                return dirHandle.getFileHandle(tempName,{create:true});
              }
              async function finalizePartialHandle(dirHandle,handle,finalFilename,tempName,ctx,expectedSize){
                expectedSize=expectedSize||0;
                if(ctx&&ctx.mode==='file'){
                  return finalizePartialHandleFileMode(handle,finalFilename,expectedSize);
                }
                if(typeof handle.move==='function'){
                  try{
                    await handle.move(finalFilename);
                    var movedOk=await verifyFinalInDir(dirHandle,finalFilename,expectedSize);
                    if(!movedOk.ok){
                      throw vcErr('finalize_failed','Final file missing or wrong size after rename.');
                    }
                    return {name:finalFilename,partialRemoved:true,verified:true,finalSize:movedOk.size};
                  }catch(moveErr){
                    if(moveErr&&moveErr.vcCode==='finalize_failed') throw moveErr;
                    console.warn('handle.move failed, falling back to copy',moveErr);
                  }
                }
                if(dirHandle){
                  try{
                    var dest=await dirHandle.getFileHandle(finalFilename,{create:true});
                    var srcFile=await handle.getFile();
                    await copyFileToHandle(srcFile,dest);
                    var copiedOk=await verifyFinalInDir(dirHandle,finalFilename,expectedSize||srcFile.size);
                    if(!copiedOk.ok){
                      throw vcErr('finalize_failed','Copy to final file failed (partial kept on disk).');
                    }
                    var dirPartialRemoved=false;
                    try{
                      if(typeof handle.remove==='function'){
                        await handle.remove();
                        dirPartialRemoved=true;
                      }
                    }catch(re){}
                    return {name:finalFilename,partialRemoved:dirPartialRemoved,verified:true,finalSize:copiedOk.size};
                  }catch(e){
                    if(e&&e.vcCode==='finalize_failed') throw e;
                    console.warn('dir finalize copy failed',e);
                  }
                }
                throw vcErr('finalize_failed','Could not save final file. Your .vcpartial is unchanged — click Finish again.');
              }
              async function vcDownloadLoop(url,handle,bytesWritten,total,fileEtag,ctx,dirHandle,tempName,finalFilename){
                while(total==null||bytesWritten<total){
                  var rangeHdrs=fetchRangeHeaders(bytesWritten,fileEtag);
                  var sentRange=bytesWritten>0;
                  var opts={credentials:'include',headers:rangeHdrs};
                  var res;
                  try{res=await vcFetchServer(url,opts);}
                  catch(netErr){
                    await mirrorPartialToDownloads(tempName,handle,bytesWritten);
                    throw netErr.vcCode?netErr:vcErr('truncated','Network error: '+(netErr&&netErr.message?netErr.message:String(netErr)));
                  }
                  if(res.status===416){
                    if(bytesWritten<=0){
                      await removePartialFromDir(dirHandle,tempName);
                      bytesWritten=0;
                      if(ctx.mode==='dir'){
                        handle=await createPartialInDir(dirHandle,tempName);
                      }else{
                        vcStatus('Select the existing .vcpartial file in Downloads to resume.');
                        handle=await resolvePartialHandleFileMode(tempName,finalFilename,null,true);
                        if(!handle) return null;
                      }
                      res=await vcFetchServer(url,{credentials:'include'});
                      sentRange=false;
                    }else{
                      throw vcErr('truncated','Server cannot satisfy Range; try again.');
                    }
                  }
                  if(res.status!==200&&res.status!==206) throw new Error('HTTP '+res.status);
                  if(bytesWritten===0){
                    await storeFileHandle(META_FILE_PARTIAL_PREFIX+tempName,handle);
                  }
                  await checkResumeRangeResponse(res,bytesWritten,sentRange,dirHandle,tempName);
                  if(total==null){
                    var cr=res.headers.get('Content-Range');
                    if(cr){
                      var slash=cr.lastIndexOf('/');
                      if(slash>=0) total=parseInt(cr.substring(slash+1),10);
                    }
                    if(total==null){
                      var lh=res.headers.get('Content-Length');
                      if(lh&&(res.status===200||bytesWritten===0)) total=bytesWritten+parseInt(lh,10);
                      else if(lh&&res.status===206) total=bytesWritten+parseInt(lh,10);
                    }
                    var pf2=res.headers.get('X-RubyCam-Plain-Filename');
                    if(pf2){finalFilename=pf2;tempName=tempFilename(finalFilename);}
                  }
                  var before=bytesWritten;
                  bytesWritten=await appendResponseToHandle(handle,res,bytesWritten,total,function(bw,t){
                    vcSetProgress(bytesWritten>0?'Resuming…':'Saving…',bw,t);
                  });
                  await mirrorPartialToDownloads(tempName,handle,bytesWritten);
                  if(res.status===200&&bytesWritten>=total) break;
                  if(res.status===200&&sentRange) break;
                  if(bytesWritten===before) break;
                }
                return {handle:handle,bytesWritten:bytesWritten,total:total,tempName:tempName,finalFilename:finalFilename,fileEtag:fileEtag};
              }
              async function downloadPlainToDisk(url,finalFilename,total,ctx,diskPartial,targetFinalHandle){
                if(!ctx) throw vcErr('unsupported','Downloads folder not available.');
                var dirHandle=ctx.mode==='dir'?ctx.dirHandle:null;
                var handle=null;
                var bytesWritten=0;
                var tempName=tempFilename(finalFilename);
                var fileEtag=null;
                var skipFinalize=false;
                if(targetFinalHandle){
                  handle=targetFinalHandle;
                  bytesWritten=0;
                  skipFinalize=true;
                  var metaReplace=await resolveFileTotal(url,total,finalFilename);
                  total=metaReplace.total;
                  finalFilename=metaReplace.finalFilename;
                  tempName=tempFilename(finalFilename);
                  fileEtag=metaReplace.etag||null;
                }else{
                var recovered=await recoverPartialHandle(ctx,tempName,finalFilename,diskPartial);
                if(recovered){
                  handle=recovered.handle;
                  bytesWritten=recovered.bytesWritten;
                  tempName=recovered.tempName||tempName;
                }else{
                  var metaHead=await resolveFileTotal(url,total,finalFilename);
                  total=metaHead.total;
                  finalFilename=metaHead.finalFilename;
                  tempName=tempFilename(finalFilename);
                  fileEtag=metaHead.etag||null;
                  if(ctx.mode==='dir'){
                    handle=await createPartialInDir(dirHandle,tempName);
                  }else{
                    var tryOpen=vcResumeNeeded(finalFilename);
                    if(tryOpen){
                      vcStatus('Select the existing .vcpartial file in Downloads to resume.');
                    }else if(preferSavePickerMode()){
                      vcStatus('Navigate to Downloads and save '+tempName+' there.');
                    }
                    handle=await resolvePartialHandleFileMode(tempName,finalFilename,null,tryOpen);
                    if(!handle) return null;
                  }
                  bytesWritten=0;
                }
                }
                if(!skipFinalize){
                if(ctx.mode==='file'&&diskPartial&&diskPartial.kind==='partial_complete'){
                  var finalPick=await ensureFinalSaveHandle(finalFilename,handle);
                  if(!finalPick){
                    throw vcErr('finalize_failed','Choose where to save the final file, or click Finish again later.');
                  }
                }
                if(bytesWritten>0){
                  await storeFileHandle(META_FILE_PARTIAL_PREFIX+tempName,handle);
                }
                }
                if(bytesWritten>0&&(!total||!fileEtag)){
                  var headR=await vcFetchServer(url,{method:'HEAD',credentials:'include'});
                  if(headR.ok){
                    if(!fileEtag) fileEtag=headR.headers.get('ETag');
                    var clR=headR.headers.get('Content-Length');
                    if(clR&&!total) total=parseInt(clR,10);
                    var plR=headR.headers.get('X-RubyCam-Plain-Length');
                    if(plR&&!total) total=parseInt(plR,10);
                    var pfH=headR.headers.get('X-RubyCam-Plain-Filename');
                    if(pfH){finalFilename=pfH;tempName=tempFilename(finalFilename);}
                  }
                }
                try{
                  var loopResult=await vcDownloadLoop(url,handle,bytesWritten,total,fileEtag,ctx,dirHandle,tempName,finalFilename);
                  if(!loopResult) return null;
                  handle=loopResult.handle;
                  bytesWritten=loopResult.bytesWritten;
                  total=loopResult.total;
                  tempName=loopResult.tempName;
                  finalFilename=loopResult.finalFilename;
                }catch(e){
                  await mirrorPartialToDownloads(tempName,handle,bytesWritten);
                  throw e;
                }
                if(total&&bytesWritten<total){
                  await mirrorPartialToDownloads(tempName,handle,bytesWritten);
                  throw vcErr('truncated','Download incomplete: '+bytesWritten+' of '+total+' bytes');
                }
                var finResult;
                if(skipFinalize){
                  finResult={name:finalFilename,partialRemoved:true,verified:true};
                  vcWriteFinalCache(finalFilename,total||bytesWritten);
                }else{
                finResult=await finalizePartialHandle(dirHandle,handle,finalFilename,tempName,ctx,total||bytesWritten);
                if(!finResult||!finResult.name||!finResult.verified){
                  throw vcErr('finalize_failed','Could not save final file. Your .vcpartial is unchanged — click Finish again.');
                }
                vcWriteFinalCache(finalFilename,finResult.finalSize||total||bytesWritten);
                }
                if(!finResult||!finResult.name) return null;
                var savedName=finResult.name;
                vcClearResumeNeeded(finalFilename);
                if(!skipFinalize){
                await idbDel(META_FILE_PARTIAL_PREFIX+tempName);
                }
                if(vcAgentDiskMode()&&handle){
                  try{
                    var doneFile=await handle.getFile();
                    await fetch('http://127.0.0.1:9876/mirror?'+new URLSearchParams({name:savedName}),{
                      method:'POST',body:doneFile
                    });
                    if(finResult.partialRemoved){
                      await fetch('http://127.0.0.1:9876/delete?'+new URLSearchParams({name:tempName}),{method:'POST'});
                    }
                  }catch(agentFinErr){console.warn('agent disk finalize mirror failed',agentFinErr);}
                }
                await notifyFileComplete(url);
                if(!finResult.partialRemoved){
                  return {
                    bytes:bytesWritten,
                    warnPartial:true,
                    warnAnchor:false
                  };
                }
                return bytesWritten;
              }
              async function downloadOneShotPlain(url,finalFilename,total){
                vcSetProgress('Downloading…',0,total);
                var res=await fetch(url,{credentials:'include'});
                if(!res.ok) throw new Error('HTTP '+res.status);
                var pf=res.headers.get('X-RubyCam-Plain-Filename');
                if(pf) finalFilename=pf;
                var pl=res.headers.get('X-RubyCam-Plain-Length');
                if(pl) total=parseInt(pl,10);
                if(!res.body||!res.body.getReader){
                  var buf=await res.arrayBuffer();
                  triggerBrowserDownload(new Blob([buf]),finalFilename);
                  await notifyFileComplete(url);
                  return buf.byteLength;
                }
                var reader=res.body.getReader();
                var parts=[];
                var received=0;
                while(true){
                  var part=await reader.read();
                  if(part.done) break;
                  if(part.value&&part.value.length){
                    parts.push(part.value);
                    received+=part.value.length;
                    vcSetProgress('Downloading…',received,total);
                  }
                }
                triggerBrowserDownload(new Blob(parts),finalFilename);
                await notifyFileComplete(url);
                return received;
              }
              async function saveStreamToDisk(filename,bodyReader,total){
                var handle;
                try{
                  handle=await window.showSaveFilePicker(savePickerOpts(filename,null,true));
                }catch(e){
                  if(e&&e.name==='AbortError') return null;
                  throw e;
                }
                var writable=await handle.createWritable();
                var bytesWritten=0;
                try{
                  if(bodyReader&&bodyReader.getReader){
                    var reader=bodyReader.getReader();
                    while(true){
                      var part=await reader.read();
                      if(part.done) break;
                      if(!part.value||!part.value.length) continue;
                      await writable.write(part.value);
                      bytesWritten+=part.value.length;
                      vcSetProgress('Saving…',bytesWritten,total);
                    }
                  }
                }finally{
                  await writable.close();
                }
                return bytesWritten;
              }
              var vcDownloadBusy=false;
              window.vcDownload=async function(ev,el){
                ev.preventDefault();
                if(vcDownloadBusy) return false;
                vcDownloadBusy=true;
                var url=el.getAttribute('href');
                var name=el.getAttribute('data-filename')||'download';
                var total=parseInt(el.getAttribute('data-plain-length')||'0',10)||null;
                vcClearProgress();
                try{
                  var ctx=await resolveDiskContext();
                  if(!ctx){
                    if(!diskDownloadSupported()){
                      if(!confirm('This browser cannot resume downloads. Download in one session?')){
                        vcClearProgress();
                        return false;
                      }
                      var oneShot=await downloadOneShotPlain(url,name,total);
                      vcClearProgress();
                      vcStatus('Saved '+name+' ('+fmtBytes(oneShot)+')');
                      vcRefreshPartialUi();
                      setTimeout(function(){location.assign('/');},200);
                      return false;
                    }
                    vcClearProgress();
                    vcStatus('Downloads access required for resume.');
                    return false;
                  }
                  var disk=await probeDiskState(ctx,name,total);
                  if(disk.kind==='complete'){
                    vcStatus('Already on disk: '+(disk.finalFilename||name));
                    vcRefreshPartialUi();
                    return false;
                  }
                  if(disk.kind==='wrong_final'){
                    vcUnpinOnDisk(name);
                    vcClearFinalCache(name);
                    var retryProbe=await probeDiskState(ctx,name,total);
                    if(retryProbe.kind==='partial'||retryProbe.kind==='partial_complete'){
                      disk=retryProbe;
                    }else{
                      vcClearProgress();
                      alert('File on disk has wrong size. Delete '+name+' or its .vcpartial file and try again.');
                      vcRefreshPartialUi();
                      return false;
                    }
                  }
                  var targetFinalHandle=null;
                  if(ctx.mode==='file'&&!vcIsResuming(disk,name)&&total&&disk.kind==='complete_unverified'){
                    vcStatus('If already downloaded, select the existing file (Cancel to download again).');
                    var openedFinal=await openExistingFinalHandle(name,total,{offerReplace:true});
                    if(openedFinal&&openedFinal.kind==='complete'){
                      vcPinOnDisk(name,total);
                      vcStatus('Already on disk: '+(openedFinal.finalFilename||name));
                      vcRefreshPartialUi();
                      return false;
                    }
                    if(openedFinal&&openedFinal.kind==='replace'){
                      targetFinalHandle=openedFinal.handle;
                      disk={kind:'none'};
                    }else{
                      disk={kind:'none'};
                    }
                  }
                  var diskPartial=null;
                  if(disk.kind==='partial'||disk.kind==='partial_complete'){
                    if(disk.kind==='partial_complete'){
                      vcSetProgress('Finishing…',disk.size,total);
                    }else{
                      vcSetProgress('Resuming…',disk.size,total);
                    }
                    diskPartial=disk;
                  }else if(disk.kind==='stale_partial'){
                    vcMarkResumeNeeded(name);
                    vcSetProgress('Resuming…',0,total);
                  }else if(ctx.mode==='file'&&vcResumeNeeded(name)){
                    vcSetProgress('Resuming…',0,total);
                  }else{
                    vcSetProgress('Saving…',0,total);
                  }
                  if(vcIsResuming(disk,name)){
                    try{
                      await vcPreflightDownload(url,total,name);
                    }catch(prefErr){
                      vcMarkResumeNeeded(name);
                      vcClearProgress();
                      vcStatus('Phone unreachable — wait for server, then click Download again.');
                      vcRefreshPartialUi();
                      var prefMsg=(prefErr&&prefErr.message)?prefErr.message:String(prefErr);
                      alert('Cannot reach the phone yet.\n\nWait until the RubyCam server is running, then click Download again.\nYour partial file on disk is unchanged.\n\n('+prefMsg+')');
                      return false;
                    }
                  }
                  var saved=await downloadPlainToDisk(url,name,total,ctx,diskPartial,targetFinalHandle);
                  if(saved===null){vcClearProgress();return false;}
                  vcClearProgress();
                  var savedBytes=typeof saved==='object'?saved.bytes:saved;
                  var statusMsg='Saved '+name+' ('+fmtBytes(savedBytes)+')';
                  if(typeof saved==='object'&&saved.warnPartial){
                    statusMsg+=' If a leftover .vcpartial remains in Downloads, delete it manually.';
                  }
                  vcStatus(statusMsg);
                  if(total) vcPinOnDisk(name,total);
                  vcRefreshPartialUi();
                  setTimeout(function(){location.assign('/');},200);
                }catch(e){
                  console.error('vcDownload',e);
                  var msg=(e&&e.message)?e.message:String(e);
                  if(e&&e.vcCode==='truncated'){
                    vcUnpinOnDisk(name);
                    vcMarkResumeNeeded(name);
                    vcStatus('Interrupted — click Download again to resume from disk.');
                    vcRefreshPartialUi();
                    alert('Download interrupted: '+msg+'\n\nClick Download again to resume from the .vcpartial file in Downloads.');
                  }else if(e&&e.vcCode==='stale_handle'){
                    vcUnpinOnDisk(name);
                    var staleTemp=tempFilename(name);
                    await idbDel(META_FILE_PARTIAL_PREFIX+staleTemp);
                    vcMarkResumeNeeded(name);
                    vcStatus('Partial file not found — click Download and select the .vcpartial file.');
                    vcRefreshPartialUi();
                    alert('Partial file not found on disk. Click Download again and select the .vcpartial file in Downloads.');
                  }else if(e&&e.vcCode==='finalize_failed'){
                    vcMarkResumeNeeded(name);
                    vcClearProgress();
                    vcStatus('Click Finish to save from your .vcpartial file.');
                    vcRefreshPartialUi();
                    alert(msg);
                  }else if(e&&(e.vcCode==='network'||vcIsNetworkError(e))){
                    vcMarkResumeNeeded(name);
                    vcClearProgress();
                    vcStatus('Phone unreachable — wait for server, then click Download again.');
                    vcRefreshPartialUi();
                    alert('Cannot reach the phone yet.\n\nWait until the RubyCam server is running, then click Download again.\nYour partial file on disk is unchanged.');
                  }else{
                    vcClearProgress();
                    vcStatus('');
                    if(vcResumeNeeded(name)||msg.indexOf('File changed on phone')>=0){
                      vcMarkResumeNeeded(name);
                      vcStatus('Click Download again to resume from disk.');
                    }
                    alert('Download failed: '+msg);
                  }
                  vcRefreshPartialUi();
                }finally{
                  vcDownloadBusy=false;
                }
                return false;
              };
              window.vcDownloadAll=async function(ev,el){
                ev.preventDefault();
                var url=el.getAttribute('href');
                var name=el.getAttribute('data-filename')||'RubyCam.zip';
                vcClearProgress();
                vcSetProgress('Downloading…',0,null);
                try{
                  var res=await fetch(url,{credentials:'include'});
                  if(!res.ok) throw new Error('HTTP '+res.status);
                  var plainHdr=res.headers.get('X-RubyCam-Plain-Filename');
                  if(plainHdr) name=plainHdr;
                  var lenHdr=res.headers.get('X-RubyCam-Plain-Length');
                  var plainTotal=lenHdr?parseInt(lenHdr,10):null;
                  var saved;
                  if(window.showSaveFilePicker&&res.body){
                    saved=await saveStreamToDisk(name,res.body,plainTotal);
                  }else if(res.body){
                    var parts=[];
                    var reader=res.body.getReader();
                    var received=0;
                    while(true){
                      var part=await reader.read();
                      if(part.done) break;
                      if(part.value&&part.value.length){
                        parts.push(part.value);
                        received+=part.value.length;
                        vcSetProgress('Saving…',received,plainTotal);
                      }
                    }
                    triggerBrowserDownload(new Blob(parts,{type:'application/zip'}),name);
                    saved=received;
                  }else{
                    throw new Error('Empty response body');
                  }
                  if(saved===null){vcClearProgress();return false;}
                  vcSetProgress('Confirming…',saved,plainTotal);
                  var done=await fetch('/download-all/complete',{method:'POST',credentials:'include'});
                  if(!done.ok) throw new Error('Complete failed: HTTP '+done.status);
                  vcClearProgress();
                  vcStatus('Saved '+name+' ('+fmtBytes(saved)+')');
                  setTimeout(function(){location.assign('/');},200);
                }catch(e){
                  console.error('vcDownloadAll',e);
                  vcClearProgress();
                  vcStatus('');
                  var msg=(e&&e.message)?e.message:String(e);
                  alert('Download failed: '+msg+'\n\nIf interrupted, click Download all again to restart.');
                }
                return false;
              };
              window.vcConfirmDownloadAll=function(ev,count){
                if(!confirm('Download ALL '+count+' file(s) and DELETE them from the phone?'))return false;
                return window.vcDownloadAll(ev,ev.currentTarget);
              };
              window.vcDeleteFile=async function(ev,btn){
                ev.preventDefault();
                ev.stopPropagation();
                var name=btn.getAttribute('data-filename')||'this file';
                if(!confirm('Delete "'+name+'" from the phone?'))return false;
                btn.disabled=true;
                try{
                  var url=btn.getAttribute('data-delete-url');
                  var res=await fetch(url,{method:'POST',credentials:'include'});
                  if(!res.ok){
                    var txt=await res.text();
                    throw new Error(txt||('HTTP '+res.status));
                  }
                  vcStatus('Deleted '+name);
                  location.reload();
                }catch(e){
                  btn.disabled=false;
                  alert('Delete failed: '+(e&&e.message?e.message:String(e)));
                }
                return false;
              };
              window.vcResumeDownload=function(ev,btn){
                ev.preventDefault();
                ev.stopPropagation();
                var row=btn&&btn.closest?btn.closest('li.file-row'):null;
                if(!row) return false;
                var link=row.querySelector('a.file.vc-dl[href^="/file/"]');
                if(!link) return false;
                return vcDownload(ev,link);
              };
              window.vcLocateOnDisk=async function(ev,btn){
                ev.preventDefault();
                ev.stopPropagation();
                var row=btn&&btn.closest?btn.closest('li.file-row'):null;
                if(!row) return false;
                var link=row.querySelector('a.file.vc-dl[href^="/file/"]');
                if(!link) return false;
                var name=link.getAttribute('data-filename')||'download';
                var total=parseInt(link.getAttribute('data-plain-length')||'0',10)||null;
                if(!total){
                  alert('File size unknown — try Download instead.');
                  return false;
                }
                vcClearProgress();
                try{
                  vcStatus('Open the file that matches this row: '+name);
                  var opened=await openExistingFinalHandle(name,total,{offerReplace:false});
                  if(opened&&opened.kind==='complete'){
                    markFileRowOnDisk(row);
                    vcStatus('Already on disk: '+(opened.finalFilename||name));
                  }else if(opened===null){
                    vcStatus('File not recognized — name and size must match the list.');
                  }else{
                    vcStatus('');
                  }
                }catch(e){
                  alert('Locate failed: '+(e&&e.message?e.message:String(e)));
                }
                return false;
              };
              var vcRefreshGen=0;
              async function vcRefreshPartialUi(){
                var gen=++vcRefreshGen;
                var top=document.getElementById('vc-resume-top');
                var any=false;
                var ctx=null;
                if(vcE2eMode()||vcAgentDiskMode()){
                  var testDir=await getOpfsDownloadsDir();
                  if(testDir) ctx={mode:'dir',dirHandle:testDir};
                }else{
                  var dirHandle=await getDownloadsDirIfGranted();
                  if(dirHandle) ctx={mode:'dir',dirHandle:dirHandle};
                  else if(preferSavePickerMode()||window.showSaveFilePicker) ctx={mode:'file',dirHandle:null};
                }
                var links=document.querySelectorAll('li.file-row a.file.vc-dl[href^="/file/"]');
                for(let il=0;il<links.length;il++){
                  if(gen!==vcRefreshGen) return;
                  let el=links[il];
                  let row=el.closest('li.file-row');
                  if(!row) continue;
                  let label=el.getAttribute('data-filename')||'file';
                  let fileTotal=parseInt(el.getAttribute('data-plain-length')||'0',10)||null;
                  row.querySelectorAll('.vc-resume-banner').forEach(function(b){b.remove();});
                  row.classList.remove('vc-has-partial','vc-on-disk');
                  if(!ctx) continue;
                  var disk=await probeDiskState(ctx,label,fileTotal);
                  if(gen!==vcRefreshGen) return;
                  if(disk.kind==='none'){
                    vcUnpinOnDisk(label);
                  }
                  if(disk.kind==='complete'){
                    vcUnpinOnDisk(label);
                    row.classList.add('vc-on-disk');
                    continue;
                  }
                  if(disk.kind==='wrong_final'){
                    vcUnpinOnDisk(label);
                  }
                  let hasActivePartial=disk.kind==='partial'||disk.kind==='partial_complete';
                  let hasStale=disk.kind==='stale_partial';
                  if(hasActivePartial||hasStale){
                    vcUnpinOnDisk(label);
                  }
                  if(vcPinnedOnDiskActive(label,fileTotal)&&disk.kind!=='wrong_final'&&disk.kind!=='none'&&!hasActivePartial&&!hasStale){
                    row.classList.add('vc-on-disk');
                    continue;
                  }
                  if(disk.kind!=='partial'&&disk.kind!=='partial_complete'){
                    if(ctx.mode==='file'&&vcResumeNeeded(label)&&
                        (disk.kind==='none'||disk.kind==='stale_partial')){
                      any=true;
                      row.classList.add('vc-has-partial');
                      let hintBanner=document.createElement('div');
                      hintBanner.className='vc-resume-banner';
                      hintBanner.appendChild(document.createTextNode(
                        'Partial may exist in Downloads — click Resume and select the .vcpartial file'));
                      let hintBtn=document.createElement('button');
                      hintBtn.type='button';
                      hintBtn.className='vc-resume-btn';
                      hintBtn.textContent='Resume';
                      hintBtn.setAttribute('aria-label','Resume download of '+label);
                      hintBtn.addEventListener('click',function(ev){
                        window.vcResumeDownload(ev,hintBtn);
                      });
                      hintBanner.appendChild(hintBtn);
                      row.insertBefore(hintBanner,row.firstChild);
                    }else if(ctx.mode==='file'&&disk.kind==='none'&&fileTotal){
                      let locateBanner=document.createElement('div');
                      locateBanner.className='vc-resume-banner vc-locate-banner';
                      locateBanner.appendChild(document.createTextNode(
                        'Have '+label+' saved on this PC? '));
                      let locateBtn=document.createElement('button');
                      locateBtn.type='button';
                      locateBtn.className='vc-resume-btn';
                      locateBtn.textContent='Locate on disk';
                      locateBtn.setAttribute('aria-label','Locate '+label+' on disk');
                      locateBtn.addEventListener('click',function(ev){
                        window.vcLocateOnDisk(ev,locateBtn);
                      });
                      locateBanner.appendChild(locateBtn);
                      row.insertBefore(locateBanner,row.firstChild);
                    }
                    continue;
                  }
                  if(disk.kind==='partial_complete'){
                    any=true;
                    row.classList.add('vc-has-partial');
                    let finBanner=document.createElement('div');
                    finBanner.className='vc-resume-banner';
                    finBanner.appendChild(document.createTextNode(
                      'Partial complete ('+fmtBytes(disk.size)+') — click Finish to save as .mp4'));
                    let finBtn=document.createElement('button');
                    finBtn.type='button';
                    finBtn.className='vc-resume-btn';
                    finBtn.textContent='Finish';
                    finBtn.setAttribute('aria-label','Finish download of '+label);
                    finBtn.addEventListener('click',function(ev){
                      window.vcResumeDownload(ev,finBtn);
                    });
                    finBanner.appendChild(finBtn);
                    row.insertBefore(finBanner,row.firstChild);
                    continue;
                  }
                  if(fileTotal&&disk.size>=fileTotal) continue;
                  any=true;
                  row.classList.add('vc-has-partial');
                  let banner=document.createElement('div');
                  banner.className='vc-resume-banner';
                  banner.appendChild(document.createTextNode('Partial on disk: '+fmtBytes(disk.size)+
                    (fileTotal?' / '+fmtBytes(fileTotal):'')+' — click Resume to continue'));
                  let btn=document.createElement('button');
                  btn.type='button';
                  btn.className='vc-resume-btn';
                  btn.textContent='Resume';
                  btn.setAttribute('aria-label','Resume download of '+label);
                  btn.addEventListener('click',function(ev){
                    window.vcResumeDownload(ev,btn);
                  });
                  banner.appendChild(btn);
                  row.insertBefore(banner,row.firstChild);
                }
                if(gen===vcRefreshGen&&top) top.style.display=any?'block':'none';
              }
              if(document.readyState==='loading'){
                document.addEventListener('DOMContentLoaded',vcRefreshPartialUi);
              }else{
                vcRefreshPartialUi();
              }
            })();
            </script>
        """.trimIndent()

    }
}
