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
 * pages (essid, secrity, 11n). Field values come from the fSubmit form
 * engine, so they reflect exactly what the firmware exposes. The Wi-Fi
 * password itself is NEVER included here — only whether a password field
 * exists. In [rawFields] the password field's value is redacted as well.
 */
data class WifiSettings(
    val ssid: String = "",
    val ssidHidden: Boolean? = null,
    val securityMode: String? = null,
    val hasPasswordField: Boolean = false,
    val txPower: String? = null,
    val wlanMode: String? = null,
    val bandWidth: String? = null,
    val modeOptions: List<Pair<String, String>> = emptyList(),
    val bandWidthOptions: List<Pair<String, String>> = emptyList(),
    val txPowerOptions: List<Pair<String, String>> = emptyList(),
    val rawFields: Map<String, String> = emptyMap()
)

/** Result of reading the WLAN MAC filter page. */
data class BlockedMacs(
    val macs: List<String> = emptyList(),
    val filterEnabled: Boolean? = null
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

    // Credentials of the last successful login, kept in memory only so a
    // dropped session can be restored with ONE automatic re-login.
    private var lastIp: String? = null
    private var lastUsername: String? = null
    private var lastPassword: String? = null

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
                    lastIp = ip
                    lastUsername = username
                    lastPassword = password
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

    // ================= Wi-Fi settings (read-modify-write) =================

    /**
     * Reads the Wi-Fi configuration from the three real WLAN pages of this
     * firmware, in a fixed order: essid, secrity, 11n. All values come from
     * each page's fSubmit form via the form engine, so they match exactly
     * what the firmware would submit itself. The Wi-Fi password value is
     * never read into the result or the logs.
     */
    suspend fun getWifiSettings(): WifiSettings = withContext(Dispatchers.IO) {
        try {
            onLog("READING WI-FI -> net_wlan_essid_t.gch, net_wlan_secrity_t.gch, net_11n_conf_t.gch", LogType.SYS)
            val essidHtml = fetchWithAutoRelogin(PAGE_ESSID)
            val secHtml = fetchPage(PAGE_SECRITY)
            val nHtml = fetchPage(PAGE_11N)

            val essidFields = parseFormFields(essidHtml)
            val secFields = parseFormFields(secHtml)
            val nFields = parseFormFields(nHtml)

            val ssidField = findField(essidFields, "ESSID", "SSID")
            val hideField = findField(essidFields, "ESSIDHideEnable", "Hide")
            val hideRaw = hideField?.let { essidFields[it] }
            val hidden = when (hideRaw?.lowercase()) {
                "1", "true", "on", "yes" -> true
                "0", "false", "off", "no" -> false
                else -> null
            }

            val passField = findField(secFields, "Key", "Psk", "Passphrase", "Password")
            val secModeField = findField(secFields, "Security", "AuthMode", "Encrypt", "Wpa")

            val modeField = findField(nFields, "Standard", "CardMode", "11nMode", "Mode")
            val bwField = findField(nFields, "BandWidth")
            val powerField = findField(nFields, "TxPower", "TransPower", "Power")

            // Raw fields are for diagnostics only: the password field's
            // value is redacted before it can reach any log or dump.
            val raw = LinkedHashMap<String, String>()
            raw.putAll(essidFields)
            secFields.forEach { (k, v) -> raw[k] = if (k == passField) "***" else v }
            raw.putAll(nFields)

            val settings = WifiSettings(
                ssid = ssidField?.let { essidFields[it] } ?: "",
                ssidHidden = hidden,
                securityMode = secModeField?.let { secFields[it] },
                hasPasswordField = passField != null,
                txPower = powerField?.let { nFields[it] },
                wlanMode = modeField?.let { nFields[it] },
                bandWidth = bwField?.let { nFields[it] },
                modeOptions = modeField?.let { parseSelectOptions(nHtml, "fSubmit", it) } ?: emptyList(),
                bandWidthOptions = bwField?.let { parseSelectOptions(nHtml, "fSubmit", it) } ?: emptyList(),
                txPowerOptions = powerField?.let { parseSelectOptions(nHtml, "fSubmit", it) } ?: emptyList(),
                rawFields = raw
            )
            onLog(
                "WI-FI READ: SSID=${settings.ssid} HIDDEN=${settings.ssidHidden} " +
                    "MODE=${settings.wlanMode} BW=${settings.bandWidth} TX=${settings.txPower} " +
                    "PASS_FIELD=${passField ?: "NONE"}",
                LogType.OK
            )
            settings
        } catch (e: Exception) {
            onLog("WI-FI READ FAILED: ${e.message}", LogType.ERR)
            WifiSettings()
        }
    }

    /**
     * Changes the SSID (and optionally its visibility) with a
     * read-modify-write of the essid page's fSubmit form: this firmware
     * POSTs the ENTIRE WLAN object, so every untouched field is sent back
     * unchanged and only ESSID / ESSIDHideEnable are overridden.
     */
    suspend fun updateSsid(newSsid: String, hidden: Boolean?): Boolean = withContext(Dispatchers.IO) {
        try {
            val html = fetchWithAutoRelogin(PAGE_ESSID)
            val fields = LinkedHashMap(parseFormFields(html))
            val ssidField = findField(fields, "ESSID", "SSID")
            if (ssidField == null) {
                onLog("SSID FIELD NOT FOUND ON ESSID PAGE - NOTHING SENT", LogType.ERR)
                return@withContext false
            }
            fields[ssidField] = newSsid
            if (hidden != null) {
                val hideField = findField(fields, "ESSIDHideEnable", "Hide")
                if (hideField != null) {
                    fields[hideField] = if (hidden) "1" else "0"
                } else {
                    onLog("HIDE-SSID FIELD NOT FOUND - SSID ONLY", LogType.WARN)
                }
            }
            // Confirmed from a real V2.5 capture: this page applies with
            // IF_ACTION=apply.
            if (fields.containsKey("IF_ACTION")) fields["IF_ACTION"] = "apply"
            ensureSessionToken(fields, html)
            onLog("UPDATING SSID (FIELD $ssidField) -> $newSsid", LogType.ACT)
            val ok = postFormFields(PAGE_ESSID, fields)
            onLog(if (ok) "SSID UPDATE SENT" else "SSID UPDATE FAILED", if (ok) LogType.OK else LogType.ERR)
            ok
        } catch (e: Exception) {
            onLog("SSID UPDATE ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    /**
     * Changes the Wi-Fi password with a read-modify-write of the secrity
     * page's fSubmit form. The exact WPA passphrase field name is not
     * publicly documented for this firmware, so it is detected with
     * [findField]; the DETECTED FIELD NAME is logged (never the value) so
     * it can be verified in the terminal.
     */
    suspend fun updateWifiPassword(newPassword: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val html = fetchWithAutoRelogin(PAGE_SECRITY)
            val fields = LinkedHashMap(parseFormFields(html))
            val passField = findField(fields, "Key", "Psk", "Passphrase", "Password")
            if (passField == null) {
                onLog("NO WI-FI PASSWORD FIELD DETECTED ON SECRITY PAGE - NOTHING SENT", LogType.ERR)
                return@withContext false
            }
            onLog("WI-FI PASSWORD FIELD DETECTED: $passField (VALUE NEVER LOGGED)", LogType.ACT)
            fields[passField] = newPassword
            if (fields.containsKey("IF_ACTION")) fields["IF_ACTION"] = "apply"
            ensureSessionToken(fields, html)
            val ok = postFormFields(PAGE_SECRITY, fields)
            onLog(if (ok) "WI-FI PASSWORD UPDATE SENT" else "WI-FI PASSWORD UPDATE FAILED", if (ok) LogType.OK else LogType.ERR)
            ok
        } catch (e: Exception) {
            onLog("WI-FI PASSWORD ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    /**
     * Applies WLAN mode / channel bandwidth / TX power on the 11n page.
     * Only the provided values are overridden; a value whose field cannot
     * be detected is skipped with a warning.
     */
    suspend fun applyWifiAdvanced(
        modeValue: String?,
        bandWidthValue: String?,
        txPowerValue: String?
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val html = fetchWithAutoRelogin(PAGE_11N)
            val fields = LinkedHashMap(parseFormFields(html))
            var applied = 0
            if (modeValue != null) {
                val f = findField(fields, "Standard", "CardMode", "11nMode", "Mode")
                if (f != null) { fields[f] = modeValue; applied++; onLog("WLAN MODE FIELD $f -> $modeValue", LogType.ACT) }
                else onLog("WLAN MODE FIELD NOT FOUND - SKIPPED", LogType.WARN)
            }
            if (bandWidthValue != null) {
                val f = findField(fields, "BandWidth")
                if (f != null) { fields[f] = bandWidthValue; applied++; onLog("BANDWIDTH FIELD $f -> $bandWidthValue", LogType.ACT) }
                else onLog("BANDWIDTH FIELD NOT FOUND - SKIPPED", LogType.WARN)
            }
            if (txPowerValue != null) {
                val f = findField(fields, "TxPower", "TransPower", "Power")
                if (f != null) { fields[f] = txPowerValue; applied++; onLog("TX POWER FIELD $f -> $txPowerValue", LogType.ACT) }
                else onLog("TX POWER FIELD NOT FOUND - SKIPPED", LogType.WARN)
            }
            if (applied == 0) {
                onLog("NO WI-FI ADVANCED FIELD APPLIED - NOTHING SENT", LogType.ERR)
                return@withContext false
            }
            if (fields.containsKey("IF_ACTION")) fields["IF_ACTION"] = "apply"
            ensureSessionToken(fields, html)
            val ok = postFormFields(PAGE_11N, fields)
            onLog(if (ok) "WI-FI ADVANCED SETTINGS SENT" else "WI-FI ADVANCED SETTINGS FAILED", if (ok) LogType.OK else LogType.ERR)
            ok
        } catch (e: Exception) {
            onLog("WI-FI ADVANCED ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    // ================= WLAN MAC filter: block / unblock / kick =================

    /** Reads the current MAC filter rules from the real filter page. */
    suspend fun getBlockedMacs(): BlockedMacs = withContext(Dispatchers.IO) {
        try {
            val html = fetchWithAutoRelogin(PAGE_MAC_FILTER)
            val fields = parseFormFields(html)
            val formBlock = extractFormBlock(html, "fSubmit")
            var macs = parseMacAddresses(formBlock)
            if (macs.isEmpty()) macs = parseMacAddresses(html)
            val enableField = findField(fields, "MacFilterEnable") ?: findField(fields, "Enable")
            val enabled = enableField?.let { fields[it] }?.lowercase()?.let {
                when (it) { "1", "true", "on", "yes" -> true; "0", "false", "off", "no" -> false; else -> null }
            }
            onLog("BLOCKED MACS READ: ${macs.size} RULE(S), FILTER ENABLED=$enabled", LogType.OK)
            BlockedMacs(macs = macs, filterEnabled = enabled)
        } catch (e: Exception) {
            onLog("BLOCKED MACS READ FAILED: ${e.message}", LogType.ERR)
            BlockedMacs()
        }
    }

    /**
     * Blocks a MAC on the REAL WLAN MAC filter page of this firmware
     * (net_wlan_MacFilter_t.gch). The previous implementation used
     * sec_macfilter_t.gch, which does not exist on this firmware and risks
     * dropping the session, so it was replaced. Fields are taken from the
     * page's own fSubmit form (read-modify-write).
     */
    suspend fun blockMacAddress(mac: String, alias: String): Boolean = withContext(Dispatchers.IO) {
        try {
            onLog("BLOCKING MAC ($mac) -> $PAGE_MAC_FILTER", LogType.ACT)
            val html = fetchWithAutoRelogin(PAGE_MAC_FILTER)
            val fields = LinkedHashMap(parseFormFields(html))

            val macField = findMacAddressField(fields)
            if (macField != null) {
                fields[macField] = mac
            } else {
                onLog("NO MAC ADDRESS FIELD FOUND ON MAC FILTER PAGE", LogType.WARN)
            }
            val nameField = findField(fields, "Name", "Alias", "Remark")
            if (nameField != null && fields[nameField].isNullOrBlank()) {
                fields[nameField] = alias.take(15).ifBlank { "Blocked" }
            }
            val enableField = findField(fields, "MacFilterEnable") ?: findField(fields, "Enable")
            if (enableField != null) fields[enableField] = "1"
            fields["IF_ACTION"] = "new"
            ensureSessionToken(fields, html)
            onLog(
                "MAC BLOCK FIELDS SENT: MAC_FIELD=${macField ?: "NONE"} ENABLE_FIELD=${enableField ?: "NONE"} IF_ACTION=new",
                LogType.ACT
            )
            val ok = postFormFields(PAGE_MAC_FILTER, fields)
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

    /**
     * Best-effort removal of one MAC rule. ZTE pages expose per-rule
     * deletion as IF_ACTION=delete plus an instance/index field, but the
     * exact field names are not publicly documented for this firmware, so
     * the index is derived from the rule's position in the page and every
     * field that is sent is logged explicitly.
     */
    suspend fun unblockMac(mac: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val html = fetchWithAutoRelogin(PAGE_MAC_FILTER)
            val target = mac.replace('-', ':').uppercase()
            val formBlock = extractFormBlock(html, "fSubmit")
            var macs = parseMacAddresses(formBlock)
            if (macs.isEmpty()) macs = parseMacAddresses(html)
            val index = macs.indexOf(target)
            if (index < 0) {
                onLog("UNBLOCK: $target NOT FOUND AMONG ${macs.size} RULE(S)", LogType.WARN)
                return@withContext false
            }
            val fields = LinkedHashMap(parseFormFields(html))
            var controlFound = false
            if (fields.containsKey("IF_ACTION")) {
                fields["IF_ACTION"] = "delete"
                controlFound = true
            }
            val idxField = findField(fields, "IF_INSTNUM", "InstNum", "Index")
            if (idxField != null) {
                fields[idxField] = index.toString()
                controlFound = true
            }
            // Some firmwares carry one checkbox per rule named after the MAC
            // or its instance; check the matching one if present.
            val checkField = fields.keys.firstOrNull {
                it.contains("check", ignoreCase = true) || it.contains("del", ignoreCase = true)
            }
            if (checkField != null) {
                fields[checkField] = target
                controlFound = true
            }
            ensureSessionToken(fields, html)
            if (!controlFound) {
                onLog(
                    "UNBLOCK: FIRMWARE DID NOT EXPOSE A DELETE CONTROL " +
                        "(NO IF_ACTION / INSTNUM / CHECK FIELD) - NOTHING SENT",
                    LogType.WARN
                )
                return@withContext false
            }
            onLog(
                "UNBLOCK SENT FOR $target: IF_ACTION=${fields["IF_ACTION"] ?: "-"} " +
                    "INDEX_FIELD=${idxField ?: "-"} INDEX_VALUE=${idxField?.let { fields[it] } ?: "-"} " +
                    "CHECK_FIELD=${checkField ?: "-"} RULE_INDEX=$index",
                LogType.ACT
            )
            val ok = postFormFields(PAGE_MAC_FILTER, fields)
            onLog(if (ok) "UNBLOCK SENT" else "UNBLOCK FAILED", if (ok) LogType.OK else LogType.ERR)
            ok
        } catch (e: Exception) {
            onLog("UNBLOCK ERR: ${e.message}", LogType.ERR)
            false
        }
    }

    /**
     * Kicks a device off the network WITHOUT permanently blocking it:
     * this model has no native deauth, so a temporary MAC filter rule is
     * added, held for 8 seconds, then removed again.
     */
    suspend fun kickDevice(mac: String, alias: String): Boolean = withContext(Dispatchers.IO) {
        onLog("KICKING $mac FOR 8s (TEMPORARY MAC RULE, NOT A PERMANENT BLOCK)", LogType.ACT)
        val blocked = blockMacAddress(mac, alias)
        if (!blocked) {
            onLog("KICK FAILED: COULD NOT ADD TEMPORARY RULE", LogType.ERR)
            return@withContext false
        }
        delay(8000)
        val removed = unblockMac(mac)
        onLog(
            if (removed) "KICK COMPLETE: TEMPORARY RULE REMOVED"
            else "KICK: TEMP RULE REMOVAL UNCONFIRMED - CHECK THE BLOCKED MACS LIST",
            if (removed) LogType.OK else LogType.WARN
        )
        removed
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
                sb.append(redactSecrets(fetchPage(page)))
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
    private suspend fun fetchWithAutoRelogin(nextPage: String): String {
        var html = fetchPage(nextPage)
        if (isLoginPage(html)) {
            onLog("SESSION DROPPED ON $nextPage - ATTEMPTING ONE AUTO RE-LOGIN", LogType.WARN)
            if (tryAutoRelogin()) {
                html = fetchPage(nextPage)
            } else {
                onLog("AUTO RE-LOGIN FAILED - RETURNING LOGIN PAGE AS-IS", LogType.ERR)
            }
        }
        return html
    }

    /** POSTs a full form field set to a .gch page via [executePost]. */
    private fun postFormFields(nextPage: String, fields: Map<String, String>): Boolean {
        val builder = FormBody.Builder()
        fields.forEach { (k, v) -> builder.add(k, v) }
        val req = Request.Builder()
            .url("$baseUrl/getpage.gch?pid=1002&nextpage=$nextPage")
            .post(builder.build())
            .build()
        return executePost(req)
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
     * Locates the field that carries a rule's MAC address, preferring
     * *Addr*-style names and ignoring enable/filter/mode switches whose
     * names also contain "mac".
     */
    private fun findMacAddressField(fields: Map<String, String>): String? {
        val candidates = fields.keys.filter { key ->
            key.contains("mac", ignoreCase = true) &&
                !key.contains("enable", ignoreCase = true) &&
                !key.contains("filter", ignoreCase = true) &&
                !key.contains("mode", ignoreCase = true)
        }
        return candidates.firstOrNull { it.contains("addr", ignoreCase = true) }
            ?: candidates.firstOrNull()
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

    companion object {
        // The ONLY WLAN page names verified for this firmware (from the
        // user's own router dump). Requesting a non-existent page name
        // drops the router session, so never guess or probe page names.
        const val PAGE_ESSID = "net_wlan_essid_t.gch"
        const val PAGE_SECRITY = "net_wlan_secrity_t.gch" // sic: no "u" in the firmware
        const val PAGE_11N = "net_11n_conf_t.gch"
        const val PAGE_MAC_FILTER = "net_wlan_MacFilter_t.gch" // capital M, capital F
        const val PAGE_ASSOC = "net_wlan_assoc_t.gch"
    }
}
