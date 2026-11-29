package com.example.ztemanager.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    /** DSL modulation from the status table (e.g. "ADSL_2plus"). */
    val modulation: String = "--",
    /** CRC errors exactly as printed by the router, "up/down" (e.g. "3/81"). */
    val crcErrors: String = "--",
    val rawMap: Map<String, String> = emptyMap()
)

data class ConnectedDevice(
    val hostName: String,
    val ipAddress: String,
    val macAddress: String,
    val leaseTime: String
)

/**
 * Snapshot of the Wi-Fi configuration read from the router's three WLAN
 * pages (essid, secrity, 11n). Values come from parseObjectFields, i.e.
 * the LAST Transfer_meaning value per key, because on this firmware the
 * raw input values are empty and the real values live only in the
 * Transfer_meaning script calls. Option lists come from the pages'
 * static selects (Frm_DataRates / Frm_TxPower / Frm_BandWidth), which sit
 * OUTSIDE fSubmit. The Wi-Fi password itself is NEVER included here —
 * only whether the KeyPassphrase field exists.
 */
data class WifiSettings(
    val ssid: String = "",
    val ssidHidden: Boolean = false,
    val wifiEnabled: Boolean = false,
    val maxUsers: String = "",
    val securityMode: String? = null,
    val passwordFieldPresent: Boolean = false,
    val standard: String = "",
    val standardOptions: List<String> = emptyList(),
    val txPower: String = "",
    val txPowerOptions: List<String> = emptyList(),
    val bandWidth: String = "",
    val bandWidthOptions: List<String> = emptyList(),
    val channel: String = "",
    val channelOptions: List<String> = emptyList(),
    val mode11n: String = "",
    val rawFields: Map<String, String> = emptyMap()
)

/**
 * Result of reading the WLAN MAC filter page: the ACL policy
 * (Disabled / Ban / Allow — blocking only works in Ban mode) and the
 * rule MAC addresses in rule order.
 */
data class BlockedMacs(
    val macs: List<String> = emptyList(),
    val aclPolicy: String = "Unknown"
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
    // Nullable so JVM unit tests can construct the client with a null
    // context (no Android framework); on device a real Context is passed.
    private val context: Context?,
    private val onLog: (String, LogType) -> Unit
) {
    // OkHttp's CookieJar callbacks can arrive on several connection threads
    // while our own suspending calls run on Dispatchers.IO, so the cookie
    // store must be thread-safe: ConcurrentHashMap + synchronized lists.
    private val cookieStore = ConcurrentHashMap<String, MutableList<Cookie>>()

    private var baseUrl: String = "http://192.168.1.1"
    private var targetHost: String = "192.168.1.1"

    // Credentials of the last successful login, kept in memory only so a
    // dropped session can be restored with ONE automatic re-login.
    private var lastIp: String? = null
    private var lastUsername: String? = null
    private var lastPassword: String? = null

    // Fast path for re-login: the route that worked for the first login of
    // this client instance (plain HTTP, or HTTPS with one specific TLS
    // mode). Auto re-login tries the remembered route FIRST and skips the
    // probe / mode negotiation; it falls back to the full sequence only
    // when the remembered route fails.
    @Volatile
    private var rememberedTlsMode: TlsMode? = null

    @Volatile
    private var rememberedPlainHttp: Boolean = false

    // Short-lived cache of fetched .gch pages (page -> (timestamp, body)).
    // Wi-Fi / MAC reads hit several pages per operation and the router is
    // slow, so reads reuse a copy for a few seconds. Any POST to a page
    // replaces its entry with the POST response (the fresh state).
    private val pageCache = ConcurrentHashMap<String, Pair<Long, String>>()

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
            context?.let { ctx ->
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val wifiNetwork = cm.allNetworks.firstOrNull { net ->
                    cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }
                if (wifiNetwork != null) {
                    builder.socketFactory(wifiNetwork.socketFactory)
                }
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
        pageCache.clear()
        lastIp = null
        lastUsername = null
        lastPassword = null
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
                pageCache.clear()

                var initHtml = ""
                var needsHttpsProbe = normalized.useHttps
                var connectedMode: TlsMode? = null
                var fastPathUsed = false

                // FAST PATH: an earlier login in this client instance found
                // a working route, so try it first and skip the probe / TLS
                // mode negotiation. Any failure falls through to the full
                // sequence below, unchanged.
                if (rememberedPlainHttp && !normalized.useHttps) {
                    try {
                        onLog("FAST PATH -> PLAIN HTTP (SKIPPING PROBE)", LogType.SYS)
                        val fastClient = buildClient(TlsMode.TLS10_COMPACT, followRedirects = true)
                        val html = fastClient.newCall(
                            Request.Builder().url("$baseUrl/").get().build()
                        ).execute().use { it.body?.string() ?: "" }
                        if (html.isNotEmpty()) {
                            client = fastClient
                            initHtml = html
                            fastPathUsed = true
                            onLog("FAST PATH OK: PLAIN HTTP LOGIN PAGE LOADED", LogType.OK)
                        }
                    } catch (e: Exception) {
                        onLog("FAST PATH FAILED (${e.message}) - FULL LOGIN SEQUENCE", LogType.WARN)
                    }
                }
                val fastMode = rememberedTlsMode
                if (!fastPathUsed && fastMode != null) {
                    try {
                        onLog("FAST PATH -> HTTPS (${fastMode.label}, SKIPPING PROBE)", LogType.SYS)
                        val hostPart = normalized.baseUrl
                            .removePrefix("http://")
                            .removePrefix("https://")
                        val httpsNorm = normalizeHost("https://$hostPart")
                        if (httpsNorm != null) {
                            baseUrl = httpsNorm.baseUrl
                            targetHost = httpsNorm.host
                            val candidate = buildClient(fastMode, followRedirects = true)
                            val html = candidate.newCall(
                                Request.Builder().url("$baseUrl/").get().build()
                            ).execute().use { it.body?.string() ?: "" }
                            if (html.isNotEmpty()) {
                                client = candidate
                                initHtml = html
                                connectedMode = fastMode
                                needsHttpsProbe = false
                                fastPathUsed = true
                                onLog("FAST PATH OK: HTTPS CONNECTED USING ${fastMode.label}", LogType.OK)
                            }
                        }
                    } catch (e: Exception) {
                        onLog("FAST PATH FAILED (${e.message}) - FULL LOGIN SEQUENCE", LogType.WARN)
                    }
                    if (!fastPathUsed) {
                        // Restore the user-typed address; the full sequence
                        // re-derives everything from the probe.
                        baseUrl = normalized.baseUrl
                        targetHost = normalized.host
                        needsHttpsProbe = normalized.useHttps
                    }
                }

                if (!fastPathUsed && !needsHttpsProbe) {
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

                if (!fastPathUsed && needsHttpsProbe) {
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
                                connectedMode = mode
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
                    lastIp = ip
                    lastUsername = username
                    lastPassword = password
                    // Remember the winning route so the next (auto) re-login
                    // can skip the probe and the TLS mode negotiation.
                    rememberedTlsMode = connectedMode
                    rememberedPlainHttp = connectedMode == null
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
            val html = fetchWithAutoRelogin("status_dsl_info_t.gch")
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
            val html = fetchWithAutoRelogin("net_dhcp_dynamic_t.gch")
            val map = parseTransferMeaning(html)

            val indices = map.keys
                .mapNotNull {
                    Regex("""^(?:MACAddr|IPAddr)(\d+)$""").find(it)?.groupValues?.get(1)?.toIntOrNull()
                }
                .distinct()
                .sorted()

            val devices = indices.mapNotNull { idx ->
                val mac = decodeZteEscapes(map["MACAddr$idx"].orEmpty())
                // The firmware \xHH-escapes IPs too (192\x2e168\x2e1\x2e2) —
                // decode exactly like MAC/hostname or the list shows raw escapes.
                val ip = decodeZteEscapes(map["IPAddr$idx"].orEmpty())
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

    // ================= Wi-Fi settings (Transfer_meaning object model) =================

    /**
     * Reads the Wi-Fi configuration from the three real WLAN pages of this
     * firmware (essid, secrity, 11n). On this firmware the raw input values
     * are EMPTY: every value lives in Transfer_meaning script calls, with
     * the real instance block LAST, so all reads go through
     * [parseObjectFields]. Option lists come from the pages' static
     * selects (Frm_DataRates / Frm_TxPower / Frm_BandWidth), which are
     * rendered outside fSubmit. The Wi-Fi password value is never read
     * into the result or the logs.
     */
    suspend fun getWifiSettings(): WifiSettings = withContext(Dispatchers.IO) {
        try {
            onLog("READING WI-FI -> net_wlan_essid_t.gch, net_wlan_secrity_t.gch, net_11n_conf_t.gch", LogType.SYS)
            val essidHtml = fetchWithAutoRelogin(PAGE_ESSID, useCache = true)
            val secHtml = fetchWithAutoRelogin(PAGE_SECRITY, useCache = true)
            val nHtml = fetchWithAutoRelogin(PAGE_11N, useCache = true)

            val essidObj = parseObjectFields(essidHtml)
            val secObj = parseObjectFields(secHtml)
            val nObj = parseObjectFields(nHtml)

            val standardOptions = parseStaticSelectOptions(nHtml, "Frm_DataRates")
                .ifEmpty { listOf("b", "g", "n", "g,n", "b,g", "b,g,n") }
            val txPowerOptions = parseStaticSelectOptions(nHtml, "Frm_TxPower")
                .ifEmpty { listOf("100%", "80%", "60%", "40%", "20%") }
            val bandWidthOptions = parseStaticSelectOptions(nHtml, "Frm_BandWidth")
                .ifEmpty { listOf("20Mhz", "40Mhz") }
            val channelOptions = expandChannelOptions(
                nObj["ChannelsInUse"] ?: essidObj["ChannelsInUse"] ?: ""
            )

            val securityMode = listOfNotNull(secObj["BeaconType"], secObj["WPAAuthMode"])
                .filter { it.isNotBlank() }
                .joinToString(" / ")
                .ifEmpty { null }

            // Raw fields are for diagnostics only: password-carrying values
            // are redacted before they can reach any log or dump.
            val raw = LinkedHashMap<String, String>()
            raw.putAll(essidObj)
            secObj.forEach { (k, v) ->
                raw[k] = if (k == "KeyPassphrase" || k == "PreSharedKey") "***" else v
            }
            raw.putAll(nObj)

            val settings = WifiSettings(
                ssid = essidObj["ESSID"] ?: "",
                ssidHidden = essidObj["ESSIDHideEnable"] == "1",
                wifiEnabled = essidObj["Enable"] == "1",
                maxUsers = essidObj["MaxUserNum"] ?: "",
                securityMode = securityMode,
                passwordFieldPresent = secObj.containsKey("KeyPassphrase"),
                standard = nObj["Standard"] ?: essidObj["Standard"] ?: "",
                standardOptions = standardOptions,
                txPower = nObj["TxPower"] ?: "",
                txPowerOptions = txPowerOptions,
                bandWidth = nObj["BandWidth"] ?: "",
                bandWidthOptions = bandWidthOptions,
                channel = nObj["Channel"] ?: "",
                channelOptions = channelOptions,
                mode11n = nObj["11nMode"] ?: "",
                rawFields = raw
            )
            onLog(
                "WI-FI READ: SSID=${settings.ssid} HIDDEN=${settings.ssidHidden} " +
                    "ENABLED=${settings.wifiEnabled} STANDARD=${settings.standard} " +
                    "BW=${settings.bandWidth} TX=${settings.txPower} CH=${settings.channel} " +
                    "11N=${settings.mode11n} KEY_FIELD=${if (settings.passwordFieldPresent) "KeyPassphrase" else "NONE"}",
                LogType.OK
            )
            settings
        } catch (e: Exception) {
            onLog("WI-FI READ FAILED: ${e.message}", LogType.ERR)
            WifiSettings()
        }
    }

    /**
     * Changes the SSID and its visibility with a full-object POST of the
     * essid page: every fSubmit field is sent with its last
     * Transfer_meaning value, only ESSID / ESSIDHideEnable are overridden,
     * and the page applies with IF_ACTION=apply (+ IF_CONFIGTAG=Y, exactly
     * like the page's own pageSubmit()). Success is verified by parsing
     * the object out of the POST response body.
     */
    suspend fun updateSsid(newSsid: String, hidden: Boolean?): Boolean = withContext(Dispatchers.IO) {
        try {
            val html = fetchWithAutoRelogin(PAGE_ESSID, useCache = true)
            val fields = parseObjectFields(html)
            if (!fields.containsKey("ESSID")) {
                onLog("ESSID FIELD NOT FOUND ON ESSID PAGE - NOTHING SENT", LogType.ERR)
                return@withContext false
            }
            fields["ESSID"] = newSsid
            if (hidden != null) {
                if (fields.containsKey("ESSIDHideEnable")) {
                    fields["ESSIDHideEnable"] = if (hidden) "1" else "0"
                } else {
                    onLog("ESSIDHideEnable FIELD NOT FOUND - SSID ONLY", LogType.WARN)
                }
            }
            if (fields.containsKey("IF_ACTION")) fields["IF_ACTION"] = "apply"
            if (fields.containsKey("IF_CONFIGTAG")) fields["IF_CONFIGTAG"] = "Y"
            ensureSessionToken(fields, html)
            onLog("UPDATING SSID -> $newSsid (HIDDEN=$hidden)", LogType.ACT)
            val response = postFormFields(PAGE_ESSID, fields)
            val respObj = parseObjectFields(effectiveHtml(PAGE_ESSID, response))
            val ok = respObj["ESSID"] == newSsid
            onLog(
                if (ok) "SSID UPDATE VERIFIED: ESSID IS NOW $newSsid"
                else "SSID UPDATE NOT VERIFIED: RESPONSE ESSID=${respObj["ESSID"] ?: "?"}",
                if (ok) LogType.OK else LogType.ERR
            )
            ok
        } catch (e: Exception) {
            onLog("SSID UPDATE ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    /**
     * Changes the Wi-Fi password on the secrity page. The WPA passphrase
     * object field on this firmware is KeyPassphrase (PSK_PARA =
     * PreSharedKey, KeyPassphrase, AssociatedDeviceMACAddress).
     * PreSharedKey is set to the same value ONLY when its current value is
     * non-empty and not 64 chars (a 64-char value is a raw hex PSK, which
     * must be left alone). The password value is never logged. Success is
     * verified by the KeyPassphrase key being present in the response
     * object — its value is not compared (the firmware may hide it).
     */
    suspend fun updateWifiPassword(newPassword: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val html = fetchWithAutoRelogin(PAGE_SECRITY, useCache = true)
            val fields = parseObjectFields(html)
            if (!fields.containsKey("KeyPassphrase")) {
                onLog("KeyPassphrase FIELD NOT FOUND ON SECRITY PAGE - NOTHING SENT", LogType.ERR)
                return@withContext false
            }
            val currentPsk = fields["PreSharedKey"] ?: ""
            fields["KeyPassphrase"] = newPassword
            val syncPsk = currentPsk.isNotEmpty() && currentPsk.length != 64
            if (syncPsk) {
                fields["PreSharedKey"] = newPassword
            }
            if (fields.containsKey("IF_ACTION")) fields["IF_ACTION"] = "apply"
            ensureSessionToken(fields, html)
            onLog(
                "UPDATING WI-FI PASSWORD VIA FIELD KeyPassphrase " +
                    "(PreSharedKey ${if (syncPsk) "SYNCED" else "LEFT UNCHANGED"}) - VALUE NEVER LOGGED",
                LogType.ACT
            )
            val response = postFormFields(PAGE_SECRITY, fields)
            val respObj = parseObjectFields(effectiveHtml(PAGE_SECRITY, response))
            val ok = respObj.containsKey("KeyPassphrase")
            onLog(
                if (ok) "WI-FI PASSWORD UPDATE VERIFIED (KeyPassphrase PRESENT IN RESPONSE)"
                else "WI-FI PASSWORD UPDATE NOT VERIFIED (NO KeyPassphrase IN RESPONSE)",
                if (ok) LogType.OK else LogType.ERR
            )
            ok
        } catch (e: Exception) {
            onLog("WI-FI PASSWORD ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    /**
     * Applies WLAN standard / channel bandwidth / TX power / channel on
     * the 11n page as a full-object POST with IF_ACTION=apply. 11nMode is
     * derived from the standard: "1" when the standard contains 'n',
     * otherwise "0" (the user's router sat in 802.11b-only mode with
     * 11nMode=0, which is a real speed problem). Only the provided values
     * are overridden. The result is verified against the response object.
     */
    suspend fun applyWifiAdvanced(
        standard: String?,
        bandWidth: String?,
        txPower: String?,
        channel: String?
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val html = fetchWithAutoRelogin(PAGE_11N, useCache = true)
            val fields = parseObjectFields(html)
            val expected = LinkedHashMap<String, String>()
            fun setField(name: String, value: String?) {
                if (value == null) return
                if (fields.containsKey(name)) {
                    fields[name] = value
                    expected[name] = value
                    onLog("11N FIELD $name -> $value", LogType.ACT)
                } else {
                    onLog("11N FIELD $name NOT FOUND - SKIPPED", LogType.WARN)
                }
            }
            setField("Standard", standard)
            setField("BandWidth", bandWidth)
            setField("TxPower", txPower)
            setField("Channel", channel)
            if (standard != null) {
                setField("11nMode", if (standard.contains('n')) "1" else "0")
                if (bandWidth == "40Mhz" && !standard.contains('n')) {
                    onLog(
                        "HINT: 40Mhz WIDTH WITH A NON-N STANDARD ($standard) MAY BE IGNORED BY THE FIRMWARE",
                        LogType.WARN
                    )
                }
            }
            if (expected.isEmpty()) {
                onLog("NO WI-FI ADVANCED FIELD APPLIED - NOTHING SENT", LogType.ERR)
                return@withContext false
            }
            if (fields.containsKey("IF_ACTION")) fields["IF_ACTION"] = "apply"
            ensureSessionToken(fields, html)
            val response = postFormFields(PAGE_11N, fields)
            val respObj = parseObjectFields(effectiveHtml(PAGE_11N, response))
            val mismatches = expected.filter { (k, v) -> respObj.containsKey(k) && respObj[k] != v }
            val verifiable = expected.keys.count { respObj.containsKey(it) }
            val ok = mismatches.isEmpty()
            onLog(
                when {
                    !ok -> "WI-FI ADVANCED NOT VERIFIED: MISMATCH $mismatches"
                    verifiable == 0 -> "WI-FI ADVANCED SENT (RESPONSE HAD NO VERIFIABLE FIELDS)"
                    else -> "WI-FI ADVANCED VERIFIED (${expected.size} FIELD(S) APPLIED)"
                },
                if (ok) LogType.OK else LogType.ERR
            )
            ok
        } catch (e: Exception) {
            onLog("WI-FI ADVANCED ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    // ================= WLAN MAC filter: block / unblock / kick =================

    /**
     * Extracts the MAC filter rules from a MacFilter page: the ordered
     * MACAddress Transfer_meaning values, minus the empty new-rule
     * template and the 00:00:00:00:00:00 / FF:FF:FF:FF:FF:FF placeholders
     * (which the old generic MAC scan mistook for real rules). Rule order
     * is significant: rule i is deleted with IF_INDEX=i.
     */
    private fun macRulesFromHtml(html: String): List<String> {
        return parseTransferValues(html, "MACAddress")
            .map { it.trim().replace('-', ':').uppercase() }
            .filter {
                it.isNotEmpty() &&
                    it != "00:00:00:00:00:00" &&
                    it != "FF:FF:FF:FF:FF:FF"
            }
            .distinct()
    }

    /** Reads the ACL policy and the current rules from the MAC filter page. */
    suspend fun getBlockedMacs(): BlockedMacs = withContext(Dispatchers.IO) {
        try {
            val html = fetchWithAutoRelogin(PAGE_MAC_FILTER, useCache = true)
            val obj = parseObjectFields(html)
            val policy = obj["ACLPolicy"]?.takeIf { it.isNotBlank() } ?: "Unknown"
            val rules = macRulesFromHtml(html)
            onLog("BLOCKED MACS READ: ${rules.size} RULE(S), ACL POLICY=$policy", LogType.OK)
            BlockedMacs(macs = rules, aclPolicy = policy)
        } catch (e: Exception) {
            onLog("BLOCKED MACS READ FAILED: ${e.message}", LogType.ERR)
            BlockedMacs()
        }
    }

    /**
     * Blocks a MAC on the real WLAN MAC filter page
     * (net_wlan_MacFilter_t.gch), using the page's own JS mechanics:
     * blocking only works with ACLPolicy=Ban (Frm_Mode options are
     * Disabled / Ban / Allow — there is no "Block"), so the mode is set
     * first when needed (ACLPolicy + IF_ACTION=apply). The rule itself is
     * added with MACAddress + Interface (0-based index derived from
     * IF_VIEWID: WLAN1 -> 0) + IF_ACTION=new + IF_INDEX=-1, as a
     * full-object POST. Success is verified against the rules parsed from
     * the POST response (with one refetch fallback).
     */
    suspend fun blockMacAddress(mac: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val target = mac.replace('-', ':').uppercase()
            onLog("BLOCKING MAC $target -> $PAGE_MAC_FILTER", LogType.ACT)
            var html = fetchWithAutoRelogin(PAGE_MAC_FILTER, useCache = true)
            var fields = parseObjectFields(html)

            if (target in macRulesFromHtml(html)) {
                onLog("BLOCK: $target IS ALREADY BLOCKED - NOTHING TO DO", LogType.OK)
                return@withContext true
            }

            if (fields["ACLPolicy"] != "Ban") {
                onLog("ACL POLICY IS ${fields["ACLPolicy"] ?: "?"} - SETTING IT TO Ban FIRST", LogType.WARN)
                fields["ACLPolicy"] = "Ban"
                if (fields.containsKey("IF_ACTION")) fields["IF_ACTION"] = "apply"
                ensureSessionToken(fields, html)
                val modeResponse = postFormFields(PAGE_MAC_FILTER, fields)
                html = effectiveHtml(PAGE_MAC_FILTER, modeResponse)
                fields = parseObjectFields(html)
                onLog("ACL MODE SET TO Ban (POLICY NOW ${fields["ACLPolicy"] ?: "?"})", LogType.OK)
            }

            fields["MACAddress"] = target
            fields["Interface"] = interfaceIndexFor(fields["IF_VIEWID"]).toString()
            fields["IF_ACTION"] = "new"
            fields["IF_INDEX"] = "-1"
            ensureSessionToken(fields, html)
            onLog(
                "MAC ADD SENT: MACAddress=$target Interface=${fields["Interface"]} IF_ACTION=new IF_INDEX=-1",
                LogType.ACT
            )
            val response = postFormFields(PAGE_MAC_FILTER, fields)
            val rules = macRulesFromHtml(effectiveHtml(PAGE_MAC_FILTER, response))
            val verified = target in rules
            onLog(
                if (verified) "BLOCK VERIFIED: $target IS RULE #${rules.indexOf(target)} OF ${rules.size}"
                else "BLOCK NOT VERIFIED: $target NOT AMONG ${rules.size} RULE(S) IN RESPONSE",
                if (verified) LogType.OK else LogType.ERR
            )
            verified
        } catch (e: Exception) {
            onLog("MAC BLOCK ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    /**
     * Removes one MAC rule using the page's own Delete(i) mechanics:
     * IF_ACTION=delete with IF_INDEX set to the rule's 0-based position
     * in the ordered MACAddress Transfer_meaning list. Success is
     * verified by the MAC being absent from the response's rule list
     * (with one refetch fallback).
     */
    suspend fun unblockMac(mac: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val target = mac.replace('-', ':').uppercase()
            val html = fetchWithAutoRelogin(PAGE_MAC_FILTER, useCache = true)
            val rules = macRulesFromHtml(html)
            val index = rules.indexOf(target)
            if (index < 0) {
                onLog("UNBLOCK: $target NOT FOUND AMONG ${rules.size} RULE(S)", LogType.WARN)
                return@withContext false
            }
            val fields = parseObjectFields(html)
            fields["IF_ACTION"] = "delete"
            fields["IF_INDEX"] = index.toString()
            ensureSessionToken(fields, html)
            onLog("UNBLOCK SENT FOR $target: IF_ACTION=delete IF_INDEX=$index", LogType.ACT)
            val response = postFormFields(PAGE_MAC_FILTER, fields)
            val remaining = macRulesFromHtml(effectiveHtml(PAGE_MAC_FILTER, response))
            val verified = target !in remaining
            onLog(
                if (verified) "UNBLOCK VERIFIED: $target REMOVED (${remaining.size} RULE(S) LEFT)"
                else "UNBLOCK NOT VERIFIED: $target STILL PRESENT AMONG ${remaining.size} RULE(S)",
                if (verified) LogType.OK else LogType.ERR
            )
            verified
        } catch (e: Exception) {
            onLog("UNBLOCK ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    /**
     * Kicks a device off the network WITHOUT permanently blocking it:
     * this model has no native deauth function, so a MAC filter rule is
     * added, held for 5 seconds, then deleted again. Every step is
     * verified against the router's own responses.
     */
    suspend fun kickDevice(mac: String): Boolean = withContext(Dispatchers.IO) {
        val target = mac.replace('-', ':').uppercase()
        onLog("KICKING $target FOR 5s (TEMPORARY MAC RULE, NOT A PERMANENT BLOCK)", LogType.ACT)
        // Safety: a kick ends by DELETING the rule. If the device is
        // already permanently blocked, kicking would silently lift that
        // block — refuse and say so instead.
        val before = getBlockedMacs()
        if (target in before.macs) {
            onLog("KICK REFUSED: $target IS ALREADY PERMANENTLY BLOCKED - KICK WOULD REMOVE THAT BLOCK", LogType.ERR)
            return@withContext false
        }
        val blocked = blockMacAddress(target)
        if (!blocked) {
            onLog("KICK FAILED: TEMPORARY RULE WAS NOT VERIFIED - ABORTING", LogType.ERR)
            return@withContext false
        }
        onLog("KICK: $target IS BLOCKED - HOLDING 5s", LogType.OK)
        delay(5000)
        val removed = unblockMac(target)
        onLog(
            if (removed) "KICK COMPLETE: TEMPORARY RULE REMOVED AND VERIFIED"
            else "KICK: TEMP RULE REMOVAL UNCONFIRMED - CHECK THE BLOCKED MACS LIST",
            if (removed) LogType.OK else LogType.WARN
        )
        removed
    }

    /** 0-based WLAN interface index for a view id like "IGD.LD1.WLAN1" -> 0. */
    private fun interfaceIndexFor(viewId: String?): Int {
        val n = viewId?.let {
            Regex("""WLAN(\d+)""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.toIntOrNull()
        } ?: return 0
        return (n - 1).coerceIn(0, 3)
    }

    // ================= Router HTML export =================

    /**
     * Fetches ONLY the known pages of this firmware and concatenates them
     * with headers, for diagnostics. Password-looking values are redacted.
     * Quicksetup/PPPoE pages are deliberately never fetched, so ISP
     * credentials cannot leak into the export.
     */
    suspend fun exportRouterHtml(): String = withContext(Dispatchers.IO) {
        val pages = listOf(
            "status_dsl_info_t.gch",
            "net_dhcp_dynamic_t.gch",
            PAGE_ASSOC,
            PAGE_ESSID,
            PAGE_SECRITY,
            PAGE_11N,
            PAGE_MAC_FILTER
        )
        val sb = StringBuilder()
        sb.append("ZTE ZXHN H108N V2.5 - ROUTER HTML EXPORT\n")
        sb.append("Pages: ${pages.size} - password-looking values are redacted as ***\n\n")
        for (page in pages) {
            sb.append("===== PAGE: ").append(page).append(" =====\n")
            try {
                sb.append(redactSecrets(fetchWithAutoRelogin(page)))
            } catch (e: Exception) {
                sb.append("[FETCH FAILED: ").append(e.message).append("]")
            }
            sb.append("\n\n")
        }
        onLog("ROUTER HTML EXPORT PREPARED (${pages.size} PAGES, SECRETS REDACTED)", LogType.OK)
        sb.toString()
    }

    /** Redacts values of fields whose name/id mentions pass/key/psk/secret. */
    private fun redactSecrets(html: String): String {
        var out = html
        val nameFirst = Regex(
            """((?:name|id)\s*=\s*["'][^"']*(?:pass|key|psk|secret)[^"']*["'][^>]*?\bvalue\s*=\s*["'])[^"']*(["'])""",
            RegexOption.IGNORE_CASE
        )
        out = nameFirst.replace(out) { m -> m.groupValues[1] + "***" + m.groupValues[2] }
        val valueFirst = Regex(
            """(\bvalue\s*=\s*["'])[^"']*(["'][^>]*?(?:name|id)\s*=\s*["'][^"']*(?:pass|key|psk|secret)[^"']*["'])""",
            RegexOption.IGNORE_CASE
        )
        out = valueFirst.replace(out) { m -> m.groupValues[1] + "***" + m.groupValues[2] }
        val tmPattern = Regex(
            """(Transfer_meaning\(\s*['"][^'"]*(?:pass|key|psk|secret)[^'"]*['"]\s*,\s*['"])[^'"]*(['"])""",
            RegexOption.IGNORE_CASE
        )
        out = tmPattern.replace(out) { m -> m.groupValues[1] + "***" + m.groupValues[2] }
        val sessionVar = Regex(
            """(session_token\s*=\s*["'])[^"']*(["'])""",
            RegexOption.IGNORE_CASE
        )
        out = sessionVar.replace(out) { m -> m.groupValues[1] + "***" + m.groupValues[2] }
        return out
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

            executePost(req)
            onLog("REBOOT COMMAND TRANSMITTED", LogType.OK)
            true
        } catch (e: Exception) {
            onLog("REBOOT ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    // ================= Session safety + form plumbing =================

    /** True when a page is actually the login page (dropped session). */
    private fun isLoginPage(html: String): Boolean =
        html.contains("Frm_Logintoken") ||
            html.contains("please login again", ignoreCase = true)

    /** One automatic re-login with the last successful credentials. */
    private suspend fun tryAutoRelogin(): Boolean {
        val ip = lastIp
        val user = lastUsername
        val pass = lastPassword
        if (ip == null || user == null || pass == null) {
            onLog("AUTO RE-LOGIN UNAVAILABLE (NO STORED SESSION CREDENTIALS)", LogType.ERR)
            return false
        }
        return login(ip, user, pass)
    }

    /**
     * Fetches a page; if the router dropped the session and returned the
     * login page instead (HTTP 200 with a login form), performs ONE
     * automatic re-login and retries the fetch once. Never loops.
     */
    private suspend fun fetchWithAutoRelogin(
        nextPage: String,
        useCache: Boolean = false
    ): String {
        var html = if (useCache) cachedFetchPage(nextPage) else fetchPage(nextPage)
        if (isLoginPage(html)) {
            pageCache.remove(nextPage)
            onLog("SESSION DROPPED ON $nextPage - ATTEMPTING ONE AUTO RE-LOGIN", LogType.WARN)
            if (tryAutoRelogin()) {
                html = fetchPage(nextPage)
                if (useCache) {
                    pageCache[nextPage] = System.currentTimeMillis() to html
                }
            } else {
                onLog("AUTO RE-LOGIN FAILED - RETURNING LOGIN PAGE AS-IS", LogType.ERR)
            }
        }
        return html
    }

    /** GET through the short-lived page cache (Wi-Fi / MAC reads only). */
    private fun cachedFetchPage(nextPage: String): String {
        val hit = pageCache[nextPage]
        if (hit != null &&
            System.currentTimeMillis() - hit.first < PAGE_CACHE_TTL_MS
        ) {
            return hit.second
        }
        val html = fetchPage(nextPage)
        pageCache[nextPage] = System.currentTimeMillis() to html
        return html
    }

    /**
     * The page state after a POST: the response body when it is a real
     * page (it contains Transfer_meaning calls), otherwise one fresh
     * refetch. Verification reads the new state from the POST response
     * without an extra round trip; the close_notify case produces an
     * empty body, which is exactly when the refetch happens.
     */
    private fun effectiveHtml(nextPage: String, response: String): String {
        if (response.isNotBlank() && !isLoginPage(response) &&
            response.contains("Transfer_meaning")
        ) {
            return response
        }
        val fresh = fetchPage(nextPage)
        pageCache[nextPage] = System.currentTimeMillis() to fresh
        return fresh
    }

    /**
     * POSTs a full form field set to a .gch page via [executePost] and
     * returns the response body (empty when the router closed the
     * connection without close_notify). The response is the freshest copy
     * of the page, so it replaces the page's cache entry; an empty or
     * login body just invalidates the entry instead of poisoning it.
     */
    private fun postFormFields(nextPage: String, fields: Map<String, String>): String {
        val builder = FormBody.Builder()
        fields.forEach { (k, v) -> builder.add(k, v) }
        val req = Request.Builder()
            .url("$baseUrl/getpage.gch?pid=1002&nextpage=$nextPage")
            .post(builder.build())
            .build()
        val body = executePost(req)
        if (body.isNotBlank() && !isLoginPage(body) &&
            body.contains("Transfer_meaning")
        ) {
            pageCache[nextPage] = System.currentTimeMillis() to body
        } else {
            pageCache.remove(nextPage)
        }
        return body
    }

    /**
     * Makes sure a session token field is present in a form about to be
     * posted: pages print the token at the bottom, and it may sit outside
     * the fSubmit block the form engine read.
     */
    private fun ensureSessionToken(fields: MutableMap<String, String>, pageHtml: String) {
        if (fields.keys.any { it.contains("SESSION_TOKEN", ignoreCase = true) }) return
        val token = extractSessionToken(pageHtml) ?: return
        fields["_SESSION_TOKEN"] = token
    }

    /**
     * POSTs a command to the router. This firmware closes the TLS
     * connection right after executing a POST without sending the
     * close_notify alert, which makes BouncyCastle throw even though the
     * command WAS executed (this was the "SPEED ERR / BLOCK ERR" failure).
     * That specific failure is therefore treated as success (with a
     * warning) and yields an empty body, so callers that verify state
     * refetch the page once instead.
     */
    private fun executePost(req: Request): String {
        return try {
            client.newCall(req).execute().use { resp ->
                onLog("POST ${req.url.encodedPath} -> HTTP ${resp.code}", LogType.ACT)
                val body = resp.body?.string() ?: ""
                if (!(resp.isSuccessful || resp.code in 300..399)) {
                    throw IOException("HTTP ${resp.code} on POST ${req.url.encodedPath}")
                }
                body
            }
        } catch (e: Exception) {
            val msg = e.message ?: ""
            if (msg.contains("close_notify", ignoreCase = true) ||
                msg.contains("close notify", ignoreCase = true)
            ) {
                onLog("ROUTER CLOSED WITHOUT close_notify - COMMAND ASSUMED EXECUTED", LogType.WARN)
                ""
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

    companion object {
        // The ONLY WLAN page names verified for this firmware (from the
        // user's own router dump). Requesting a non-existent page name
        // drops the router session, so never guess or probe page names.
        const val PAGE_ESSID = "net_wlan_essid_t.gch"
        const val PAGE_SECRITY = "net_wlan_secrity_t.gch" // sic: no "u" in the firmware
        const val PAGE_11N = "net_11n_conf_t.gch"
        const val PAGE_MAC_FILTER = "net_wlan_MacFilter_t.gch" // capital M, capital F
        const val PAGE_ASSOC = "net_wlan_assoc_t.gch"

        /** How long a fetched page may be reused by Wi-Fi / MAC reads. */
        const val PAGE_CACHE_TTL_MS = 15_000L
    }
}
