package com.example.ztemanager.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.TlsVersion
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.Security
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

enum class LogType { SYS, OK, ERR, WARN, ACT }

private enum class TlsMode(
    val label: String,
    val okHttpVersions: Array<TlsVersion>,
    val socketProtocols: Set<String>,
    val compactLegacySuites: Boolean = false
) {
    TLS10_COMPACT(
        "BC TLS 1.0 (Compact Legacy)",
        arrayOf(TlsVersion.TLS_1_0),
        setOf("TLSv1"),
        compactLegacySuites = true
    ),
    TLS10_ALL(
        "BC TLS 1.0 (All Ciphers)",
        arrayOf(TlsVersion.TLS_1_0),
        setOf("TLSv1"),
        compactLegacySuites = false
    ),
    TLS_MULTI(
        "BC TLS 1.0 / 1.1 / 1.2",
        arrayOf(TlsVersion.TLS_1_2, TlsVersion.TLS_1_1, TlsVersion.TLS_1_0),
        setOf("TLSv1.2", "TLSv1.1", "TLSv1"),
        compactLegacySuites = false
    )
}

data class DslStats(
    val status: String = "Unknown",
    val downRateKbps: String = "--",
    val upRateKbps: String = "--",
    val maxDownKbps: String = "--",
    val maxUpKbps: String = "--",
    val downSnrDb: String = "--",
    val upSnrDb: String = "--",
    val downAttnDb: String = "--",
    val upAttnDb: String = "--",
    val uptime: String = "--",
    val rawMap: Map<String, String> = emptyMap()
)

data class ConnectedDevice(
    val hostName: String,
    val ipAddress: String,
    val macAddress: String,
    val leaseTime: String
)

/**
 * HTTP client for the ZTE ZXHN H108N V2.5 router admin pages.
 *
 * The old firmware only speaks legacy TLS (TLS 1.0 with classic cipher
 * suites) over HTTPS, which modern Android/Conscrypt refuses. That is why
 * this client uses the BouncyCastle JSSE provider with a custom socket
 * factory — this legacy support is the core purpose of the app and must
 * not be removed. It is only ever used to talk to the user's own router
 * on the local network.
 */
class ZteRouterClient(
    private val context: Context,
    private val onLog: (String, LogType) -> Unit
) {
    // OkHttp's CookieJar callbacks can arrive on several connection threads
    // while our own suspending calls run on Dispatchers.IO, so the cookie
    // store must be thread-safe: ConcurrentHashMap + synchronized lists.
    private val cookieStore = ConcurrentHashMap<String, MutableList<Cookie>>()

    private var baseUrl: String = "http://192.168.1.1"
    private var targetHost: String = "192.168.1.1"

    private val bcJsseProvider: BouncyCastleJsseProvider by lazy {
        try {
            // BouncyCastle JSSE honours the JVM-wide "jdk.tls.disabledAlgorithms"
            // security property, which on Android disables exactly the legacy
            // algorithms this old router needs (TLSv1, 3DES, RSA key exchange).
            // Clearing it is therefore required for the handshake to succeed.
            //
            // Scope note: this property is process-global, so this weakens TLS
            // policy for the whole app process. That is acceptable here because
            // this app only ever connects to the user's own LAN router, and the
            // socket factory below still pins every socket to the negotiated
            // legacy protocol set. We deliberately do NOT clear
            // "jdk.certpath.disabledAlgorithms": certificate path validation is
            // not needed for this (we use a dedicated trust manager for the
            // router's self-signed cert), so those restrictions stay in place.
            Security.setProperty("jdk.tls.disabledAlgorithms", "")
            // The router's web server drops POST connections without a TLS
            // close_notify alert. Ask every JSSE engine that honours these
            // properties not to require it (executePost also tolerates the
            // exception, as a belt-and-braces measure).
            System.setProperty("com.sun.net.ssl.requireCloseNotify", "false")
            System.setProperty("org.bouncycastle.jsse.requireCloseNotify", "false")
        } catch (_: Exception) {
        }
        BouncyCastleJsseProvider(BouncyCastleProvider())
    }

    private val legacyClassicSuites = listOf(
        "TLS_RSA_WITH_AES_128_CBC_SHA",
        "TLS_RSA_WITH_AES_256_CBC_SHA",
        "TLS_RSA_WITH_3DES_EDE_CBC_SHA",
        "TLS_DHE_RSA_WITH_AES_128_CBC_SHA",
        "TLS_DHE_RSA_WITH_AES_256_CBC_SHA",
        "TLS_DHE_RSA_WITH_3DES_EDE_CBC_SHA",
        "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
        "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA"
    )

    private class BcTlsSocketFactory(
        private val delegate: SSLSocketFactory,
        private val allowedProtocols: Set<String>,
        private val preferredSuites: List<String>?
    ) : SSLSocketFactory() {

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(): Socket = patch(delegate.createSocket())
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            patch(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int): Socket =
            patch(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket =
            patch(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))

        private fun patch(socket: Socket): Socket {
            if (socket is SSLSocket) {
                val enabled = socket.supportedProtocols.filter { it in allowedProtocols }.toTypedArray()
                if (enabled.isNotEmpty()) {
                    socket.enabledProtocols = enabled
                }

                val supported = socket.supportedCipherSuites.toSet()
                val chosen = if (preferredSuites != null) {
                    val matched = preferredSuites.filter { it in supported }
                    if (matched.isNotEmpty()) matched.toTypedArray() else null
                } else {
                    null
                }

                socket.enabledCipherSuites = chosen ?: socket.supportedCipherSuites
                    .filterNot { it.contains("SCSV") || it.contains("NULL") || it.contains("anon") }
                    .toTypedArray()
            }
            return socket
        }
    }

    private fun buildClient(mode: TlsMode, followRedirects: Boolean = true): OkHttpClient {
        @SuppressLint("CustomX509TrustManager")
        val localTrustManager = object : X509TrustManager {
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = SSLContext.getInstance("TLS", bcJsseProvider).apply {
            init(null, arrayOf(localTrustManager), SecureRandom())
        }

        val tlsSpec = ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
            .tlsVersions(*mode.okHttpVersions)
            .allEnabledCipherSuites()
            .build()

        val builder = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .protocols(listOf(Protocol.HTTP_1_1))
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .connectionSpecs(listOf(tlsSpec, ConnectionSpec.CLEARTEXT))
            .sslSocketFactory(
                BcTlsSocketFactory(
                    delegate = sslContext.socketFactory,
                    allowedProtocols = mode.socketProtocols,
                    preferredSuites = if (mode.compactLegacySuites) legacyClassicSuites else null
                ),
                localTrustManager
            )
            .hostnameVerifier { hostname, _ ->
                hostname == targetHost ||
                    hostname.startsWith("192.168.") ||
                    hostname.startsWith("10.")
            }
            .cookieJar(object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                    val list = cookieStore.computeIfAbsent(url.host) {
                        Collections.synchronizedList(mutableListOf<Cookie>())
                    }
                    synchronized(list) {
                        cookies.forEach { newCookie ->
                            list.removeAll { it.name == newCookie.name }
                            list.add(newCookie)
                        }
                    }
                }

                override fun loadForRequest(url: HttpUrl): List<Cookie> {
                    val stored = cookieStore[url.host]
                    val saved = if (stored != null) {
                        synchronized(stored) { stored.toMutableList() }
                    } else {
                        mutableListOf()
                    }
                    if (saved.none { it.name == "_TESTCOOKIESUPPORT" }) {
                        saved.add(
                            Cookie.Builder()
                                .name("_TESTCOOKIESUPPORT")
                                .value("1")
                                .domain(url.host)
                                .build()
                        )
                    }
                    return saved
                }
            })

        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val wifiNetwork = cm.allNetworks.firstOrNull { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            if (wifiNetwork != null) {
                builder.socketFactory(wifiNetwork.socketFactory)
            }
        } catch (_: Exception) {
        }

        return builder.build()
    }

    // Reassigned during login (probe / HTTPS-mode negotiation) while other
    // calls may already hold a reference — @Volatile so every thread sees
    // the latest client.
    @Volatile
    private var client: OkHttpClient = buildClient(TlsMode.TLS10_COMPACT)

    /**
     * Points the client at a new router address. Invalid input is rejected
     * (and logged) instead of producing a malformed base URL.
     */
    fun setRouterIp(ip: String) {
        val normalized = normalizeHost(ip)
        if (normalized == null) {
            onLog("IGNORED INVALID ROUTER ADDRESS: '${ip.trim()}'", LogType.WARN)
            return
        }
        targetHost = normalized.host
        baseUrl = normalized.baseUrl
    }

    fun clearSession() {
        cookieStore.clear()
        onLog("SESSION CLEARED BY USER", LogType.WARN)
    }

    suspend fun login(ip: String, username: String, password: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val normalized = normalizeHost(ip)
                if (normalized == null) {
                    onLog("INVALID ROUTER ADDRESS: '${ip.trim()}'", LogType.ERR)
                    return@withContext false
                }
                targetHost = normalized.host
                baseUrl = normalized.baseUrl
                cookieStore.clear()

                var initHtml = ""
                var needsHttpsProbe = normalized.useHttps

                if (!needsHttpsProbe) {
                    onLog("PROBE -> GET $baseUrl/ (NO-REDIRECT)", LogType.SYS)
                    val probeClient = buildClient(TlsMode.TLS10_COMPACT, followRedirects = false)
                    val probeReq = Request.Builder().url("$baseUrl/").get().build()
                    probeClient.newCall(probeReq).execute().use { resp ->
                        val location = resp.header("Location")
                        onLog(
                            "HTTP ${resp.code}${if (location != null) " -> Location: $location" else ""}",
                            LogType.ACT
                        )
                        when {
                            // Router insists on HTTPS: switch base URL and let
                            // the TLS-mode negotiation below do the handshake.
                            resp.code in 300..399 && location != null &&
                                location.startsWith("https://", ignoreCase = true) -> {
                                needsHttpsProbe = true
                                normalizeHost(location)?.let { target ->
                                    baseUrl = target.baseUrl
                                    targetHost = target.host
                                }
                            }
                            // Plain-HTTP redirect (e.g. to a login path): re-request
                            // the root once with the redirect-following client,
                            // which lands on the same page the probe pointed at.
                            resp.code in 300..399 && location != null -> {
                                client = buildClient(TlsMode.TLS10_COMPACT, followRedirects = true)
                                initHtml = client.newCall(
                                    Request.Builder().url("$baseUrl/").get().build()
                                ).execute().use { it.body?.string() ?: "" }
                            }
                            // No redirect: the probe response already IS the login
                            // page — reuse its body, no second request needed.
                            else -> {
                                client = buildClient(TlsMode.TLS10_COMPACT, followRedirects = true)
                                initHtml = resp.body?.string() ?: ""
                            }
                        }
                    }
                }

                if (needsHttpsProbe) {
                    val bcProtocols = try {
                        SSLContext.getInstance("TLS", bcJsseProvider)
                            .apply { init(null, null, SecureRandom()) }
                            .supportedSSLParameters.protocols.joinToString(", ")
                    } catch (e: Exception) {
                        "err: ${e.message}"
                    }
                    onLog("BCTLS ENGINE PROTOCOLS: [$bcProtocols]", LogType.SYS)

                    var lastErr: String? = null
                    for (mode in TlsMode.entries) {
                        try {
                            onLog("TRY HTTPS (${mode.label}) -> $baseUrl/", LogType.ACT)
                            val candidate = buildClient(mode, followRedirects = true)
                            val html = candidate.newCall(Request.Builder().url("$baseUrl/").get().build())
                                .execute().use { it.body?.string() ?: "" }
                            if (html.isNotEmpty()) {
                                client = candidate
                                initHtml = html
                                onLog("HTTPS CONNECTED USING: ${mode.label}", LogType.OK)
                                break
                            }
                        } catch (e: Exception) {
                            lastErr = e.message
                            onLog("MODE FAILED (${mode.label}): ${e.message}", LogType.WARN)
                        }
                    }

                    if (initHtml.isEmpty()) {
                        onLog("ALL BCTLS MODES FAILED: $lastErr", LogType.ERR)
                        return@withContext false
                    }
                }

                if (initHtml.isEmpty()) {
                    onLog("EMPTY RESPONSE FROM ROUTER", LogType.ERR)
                    return@withContext false
                }

                val loginToken = Regex("""Frm_Logintoken["']\)\.value\s*=\s*["'](\d+)["']""")
                    .find(initHtml)?.groupValues?.get(1)
                    ?: Regex("""name=["']Frm_Logintoken["'][^>]*value=["'](\d+)["']""")
                        .find(initHtml)?.groupValues?.get(1)
                    ?: ""

                onLog(
                    "EXTRACTED LOGIN TOKEN: ${if (loginToken.isEmpty()) "NONE" else loginToken}",
                    LogType.SYS
                )

                val usesSha256 = initHtml.contains("sha256", ignoreCase = true)
                // Salt must come from a CSPRNG — it is part of the credential
                // exchange, so Kotlin's non-secure Random is not acceptable.
                val randomNum = if (usesSha256) {
                    (SecureRandom().nextInt(90_000_000) + 10_000_000).toString()
                } else {
                    ""
                }
                val finalPassword = if (usesSha256) {
                    onLog("FIRMWARE MODE: SHA-256 + SALT ($randomNum)", LogType.ACT)
                    sha256(password + randomNum)
                } else {
                    onLog("FIRMWARE MODE: STANDARD ZTE FORM", LogType.ACT)
                    password
                }

                val form = FormBody.Builder()
                    .add("action", "login")
                    .add("Username", username)
                    .add("Password", finalPassword)
                    .add("Frm_Logintoken", loginToken)
                    .add("frashnum", randomNum)
                    .build()

                val loginReq = Request.Builder()
                    .url("$baseUrl/")
                    .post(form)
                    .build()

                val responseHtml = client.newCall(loginReq).execute().use { resp ->
                    onLog("LOGIN POST -> HTTP ${resp.code}", LogType.ACT)
                    resp.body?.string() ?: ""
                }
                val success = responseHtml.isNotEmpty() &&
                    !responseHtml.contains("Frm_Logintoken") &&
                    !responseHtml.contains("Password is wrong", ignoreCase = true)

                if (success) {
                    onLog("AUTH SUCCESS -> SESSION ESTABLISHED", LogType.OK)
                } else {
                    onLog("AUTH REJECTED -> CHECK CREDENTIALS OR FIRMWARE", LogType.ERR)
                }
                success
            } catch (e: Exception) {
                onLog("NETWORK ERROR: ${e.message}", LogType.ERR)
                false
            }
        }

    suspend fun getDslStats(): DslStats = withContext(Dispatchers.IO) {
        try {
            onLog("FETCHING -> status_dsl_info_t.gch", LogType.SYS)
            val html = fetchPage("status_dsl_info_t.gch")
            // This firmware does NOT put DSL values in Transfer_meaning:
            // rates are plain "Up/Down kbps" table text and SNR/attenuation
            // are hidden inputs. parseDslStats reads all three sources.
            val stats = parseDslStats(html)
            onLog("PARSED ${stats.rawMap.size} DSL KEYS", LogType.OK)
            onLog(
                "DSL DOWN=${stats.downRateKbps} UP=${stats.upRateKbps} " +
                    "SNR D/U=${stats.downSnrDb}/${stats.upSnrDb} " +
                    "ATTN D/U=${stats.downAttnDb}/${stats.upAttnDb}",
                LogType.OK
            )
            stats
        } catch (e: Exception) {
            onLog("DSL FETCH FAILED: ${e.message}", LogType.ERR)
            DslStats()
        }
    }

    suspend fun getConnectedDevices(): List<ConnectedDevice> = withContext(Dispatchers.IO) {
        try {
            onLog("SCANNING DHCP -> net_dhcp_dynamic_t.gch", LogType.SYS)
            val html = fetchPage("net_dhcp_dynamic_t.gch")
            val map = parseTransferMeaning(html)

            val indices = map.keys
                .mapNotNull {
                    Regex("""^(?:MACAddr|IPAddr)(\d+)$""").find(it)?.groupValues?.get(1)?.toIntOrNull()
                }
                .distinct()
                .sorted()

            val devices = indices.mapNotNull { idx ->
                val mac = decodeZteEscapes(map["MACAddr$idx"].orEmpty())
                val ip = map["IPAddr$idx"].orEmpty()
                if (mac.isBlank() && ip.isBlank()) return@mapNotNull null
                ConnectedDevice(
                    hostName = decodeZteEscapes(map["HostName$idx"].orEmpty())
                        .ifBlank { "Unnamed Device" },
                    ipAddress = ip.ifBlank { "--" },
                    macAddress = mac.ifBlank { "--" },
                    leaseTime = map["ExpiredTime$idx"]?.let { "${it}s" } ?: "--"
                )
            }
            onLog("FOUND ${devices.size} ACTIVE DHCP CLIENTS", LogType.OK)
            devices
        } catch (e: Exception) {
            onLog("DEVICE SCAN FAILED: ${e.message}", LogType.ERR)
            emptyList()
        }
    }

    suspend fun blockMacAddress(mac: String, alias: String): Boolean = withContext(Dispatchers.IO) {
        try {
            onLog("BLOCKING MAC ($mac) -> sec_macfilter_t.gch", LogType.ACT)
            val pageHtml = fetchPage("sec_macfilter_t.gch")
            val token = extractSessionToken(pageHtml)
            if (token == null) {
                onLog("MISSING _SESSION_TOKEN ON MAC FILTER PAGE", LogType.ERR)
                return@withContext false
            }

            val form = FormBody.Builder()
                .add("IF_ACTION", "new")
                .add("IF_ERRORSTR", "SUCC")
                .add("IF_ERRORPARAM", "SUCC")
                .add("IF_ERRORTYPE", "-1")
                .add("Enable", "1")
                .add("Name", alias.take(15).ifBlank { "Blocked" })
                .add("SrcMacAddr", mac)
                .add("DstMacAddr", "")
                .add("_SESSION_TOKEN", token)
                .build()

            val req = Request.Builder()
                .url("$baseUrl/getpage.gch?pid=1002&nextpage=sec_macfilter_t.gch")
                .post(form)
                .build()

            val ok = executePost(req)
            onLog(
                if (ok) "MAC RULE SENT SUCCESSFULLY" else "MAC RULE FAILED",
                if (ok) LogType.OK else LogType.ERR
            )
            ok
        } catch (e: Exception) {
            onLog("MAC BLOCK ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    suspend fun rebootRouter(): Boolean = withContext(Dispatchers.IO) {
        try {
            onLog("REQUESTING REBOOT -> manager_dev_conf_t.gch", LogType.WARN)
            val pageHtml = fetchPage("manager_dev_conf_t.gch")
            val token = extractSessionToken(pageHtml)
            if (token == null) {
                onLog("FAILED TO EXTRACT _SESSION_TOKEN", LogType.ERR)
                return@withContext false
            }

            val form = FormBody.Builder()
                .add("IF_ACTION", "devrestart")
                .add("IF_ERRORSTR", "SUCC")
                .add("IF_ERRORPARAM", "SUCC")
                .add("IF_ERRORTYPE", "-1")
                .add("flag", "1")
                .add("_SESSION_TOKEN", token)
                .build()

            val req = Request.Builder()
                .url("$baseUrl/getpage.gch?pid=1002&nextpage=manager_dev_conf_t.gch")
                .post(form)
                .build()

            val ok = executePost(req)
            onLog(
                if (ok) "REBOOT COMMAND TRANSMITTED" else "REBOOT REJECTED",
                if (ok) LogType.OK else LogType.ERR
            )
            ok
        } catch (e: Exception) {
            onLog("REBOOT ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    /**
     * POSTs a command to the router. This firmware closes the TLS
     * connection right after executing a POST without sending the
     * close_notify alert, which makes BouncyCastle throw even though the
     * command WAS executed (this was the "SPEED ERR / BLOCK ERR" failure).
     * That specific failure is therefore treated as success, with a warning.
     */
    private fun executePost(req: Request): Boolean {
        return try {
            client.newCall(req).execute().use { resp ->
                onLog("POST ${req.url.encodedPath} -> HTTP ${resp.code}", LogType.ACT)
                resp.isSuccessful || resp.code in 300..399
            }
        } catch (e: Exception) {
            val msg = e.message ?: ""
            if (msg.contains("close_notify", ignoreCase = true) ||
                msg.contains("close notify", ignoreCase = true)
            ) {
                onLog("ROUTER CLOSED WITHOUT close_notify - COMMAND ASSUMED EXECUTED", LogType.WARN)
                true
            } else {
                throw e
            }
        }
    }

    /**
     * GETs one of the router's .gch pages. Unlike before, the HTTP status is
     * actually checked: anything outside 2xx/3xx is logged and thrown as an
     * [IOException] so callers report a real failure instead of silently
     * parsing an error/login page.
     */
    private fun fetchPage(nextPage: String): String {
        val req = Request.Builder()
            .url("$baseUrl/getpage.gch?pid=1002&nextpage=$nextPage")
            .get()
            .build()
        return client.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            if (resp.code !in 200..399) {
                onLog("HTTP ${resp.code} WHILE FETCHING $nextPage", LogType.ERR)
                throw IOException("HTTP ${resp.code} while fetching $nextPage")
            }
            body
        }
    }
}
