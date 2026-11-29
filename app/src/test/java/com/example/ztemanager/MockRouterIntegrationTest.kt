package com.example.ztemanager

import com.example.ztemanager.network.ZteRouterClient
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Integration test: runs the REAL [ZteRouterClient] (constructed with a
 * null Context, so no Android framework is needed) against an in-process
 * mock of the ZXHN H108N V2.5 firmware served over a raw
 * [java.net.ServerSocket] on 127.0.0.1 with an ephemeral port.
 *
 * The mock mirrors the real firmware protocol exactly:
 * - GET / returns a login page whose script sets Frm_Logintoken to "7"
 *   (and never mentions sha256, so the client uses the plain form login).
 * - POST / with admin/admin123 + token 7 sets a SID=ok session cookie and
 *   answers with a page that has no Frm_Logintoken; anything else gets
 *   the login page again.
 * - GET /getpage.gch?nextpage=X returns the login page when the session
 *   is missing/expired (HTTP 200 + login form, like the real session
 *   timeout), otherwise it renders page X from the mock state.
 * - POST /getpage.gch?nextpage=X applies the state change implied by
 *   IF_ACTION (apply / new / delete) and answers with the re-rendered
 *   page, like the real firmware.
 *
 * Pages are small synthetic HTML strings that faithfully replicate the
 * firmware patterns the client parses: hidden fSubmit inputs whose real
 * values exist only in Transfer_meaning script calls (empty template
 * block first, real instance block last), static Frm_* selects outside
 * the form, the DSL status table rows (tdleft/tdright) plus hidden
 * noise-margin inputs, and \xHH-escaped DHCP Transfer_meaning values.
 */
class MockRouterIntegrationTest {

    // ---------------- Mock firmware state ----------------

    private val state = LinkedHashMap<String, String>()
    private val rules = mutableListOf<String>()
    private val expireNextGet = AtomicBoolean(false)

    @Volatile
    private var sessionValid = false

    private lateinit var serverSocket: ServerSocket
    private lateinit var executor: ExecutorService
    private lateinit var acceptThread: Thread

    @Volatile
    private var accepting = false

    private lateinit var client: ZteRouterClient
    private var port: Int = 0

    private val loginPage: String = """
        <html><head><title>ZXHN H108N V2.5</title></head><body>
        <form name="fLogin" id="fLogin" method="post" action="/">
          <input type="hidden" name="Frm_Logintoken" value="">
          <script language="javascript">getObj("Frm_Logintoken").value = "7";</script>
          <input type="text" name="Username" value="">
          <input type="password" name="Password" value="">
        </form>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        state.clear()
        state.putAll(DEFAULT_STATE)
        rules.clear()
        sessionValid = false
        expireNextGet.set(false)

        serverSocket = ServerSocket()
        serverSocket.bind(InetSocketAddress("127.0.0.1", 0))
        port = serverSocket.localPort
        executor = Executors.newCachedThreadPool()
        accepting = true
        acceptThread = Thread {
            while (accepting) {
                try {
                    val socket = serverSocket.accept()
                    executor.execute { handleConnection(socket) }
                } catch (e: Exception) {
                    // Socket closed during tearDown: stop accepting.
                    if (!accepting) break
                }
            }
        }
        acceptThread.isDaemon = true
        acceptThread.start()

        client = ZteRouterClient(null) { _, _ -> }
    }

    @After
    fun tearDown() {
        accepting = false
        try {
            serverSocket.close()
        } catch (_: Exception) {
        }
        executor.shutdownNow()
    }

    // ---------------- HTTP plumbing (raw ServerSocket) ----------------

    /**
     * Handles one connection: reads the request line and headers, answers
     * an Expect: 100-continue if present, reads exactly Content-Length
     * body bytes, routes to the same firmware logic as before, and
     * replies with Connection: close.
     */
    private fun handleConnection(socket: Socket) {
        try {
            socket.use { sock ->
                val input = BufferedInputStream(sock.getInputStream())
                val output = BufferedOutputStream(sock.getOutputStream())

                val requestLine = readHeaderLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0]
                val target = parts[1]

                var contentLength = 0
                var cookieHeader: String? = null
                var expectContinue = false
                while (true) {
                    val line = readHeaderLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val name = line.substring(0, colon).trim()
                    val value = line.substring(colon + 1).trim()
                    when {
                        name.equals("Content-Length", ignoreCase = true) ->
                            contentLength = value.toIntOrNull() ?: 0
                        name.equals("Cookie", ignoreCase = true) ->
                            cookieHeader = value
                        name.equals("Expect", ignoreCase = true) &&
                            value.equals("100-continue", ignoreCase = true) ->
                            expectContinue = true
                    }
                }

                if (expectContinue) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    output.flush()
                }

                val bodyBytes = if (contentLength > 0) {
                    readExactly(input, contentLength)
                } else {
                    ByteArray(0)
                }
                val requestBody = bodyBytes.toString(Charsets.UTF_8)

                val qIdx = target.indexOf('?')
                val path = if (qIdx >= 0) target.substring(0, qIdx) else target
                val rawQuery = if (qIdx >= 0) target.substring(qIdx + 1) else null
                val query = parseParams(rawQuery)
                val isGet = method.equals("GET", ignoreCase = true)
                val isPost = method.equals("POST", ignoreCase = true)

                var setCookie: String? = null
                val response: String = when {
                    path == "/" && isGet -> loginPage
                    path == "/" && isPost -> {
                        val form = parseParams(requestBody)
                        if (form["Username"] == "admin" &&
                            form["Password"] == "admin123" &&
                            form["Frm_Logintoken"] == "7"
                        ) {
                            sessionValid = true
                            setCookie = "SID=ok; Path=/"
                            LOGIN_OK_PAGE
                        } else {
                            loginPage
                        }
                    }
                    path == "/getpage.gch" && isGet -> {
                        // One-shot session expiry, consumed by the next GET.
                        if (expireNextGet.getAndSet(false)) {
                            sessionValid = false
                        }
                        if (isAuthed(cookieHeader)) renderPage(query["nextpage"] ?: "") else loginPage
                    }
                    path == "/getpage.gch" && isPost -> {
                        if (isAuthed(cookieHeader)) {
                            val page = query["nextpage"] ?: ""
                            applyPost(page, parseParams(requestBody))
                            renderPage(page)
                        } else {
                            loginPage
                        }
                    }
                    else -> loginPage
                }

                writeResponse(output, response, setCookie)
            }
        } catch (e: Exception) {
            // Never let a handler failure hang the client mid-test: the
            // socket is closed by `use`, which unblocks the client.
        }
    }

    /** Writes a minimal HTTP/1.1 200 response with Connection: close. */
    private fun writeResponse(output: BufferedOutputStream, body: String, setCookie: String?) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
        head.append("HTTP/1.1 200 OK\r\n")
        head.append("Content-Type: text/html\r\n")
        head.append("Content-Length: ").append(bytes.size).append("\r\n")
        if (setCookie != null) {
            head.append("Set-Cookie: ").append(setCookie).append("\r\n")
        }
        head.append("Connection: close\r\n")
        head.append("\r\n")
        output.write(head.toString().toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    /**
     * Reads one CRLF-terminated header line byte-by-byte from [input], so
     * the body bytes that follow are never consumed. Returns null on EOF
     * before any byte, and the line without its trailing CRLF otherwise.
     */
    private fun readHeaderLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buffer.size() == 0) null else buffer.toString("UTF-8")
            }
            if (prev == '\r'.code && b == '\n'.code) {
                val bytes = buffer.toByteArray()
                val len = if (bytes.isNotEmpty()) bytes.size - 1 else 0
                return String(bytes, 0, len, Charsets.UTF_8)
            }
            buffer.write(b)
            prev = b
        }
    }

    /** Reads exactly [count] bytes (fewer only if the stream ends early). */
    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(out, read, count - read)
            if (n == -1) break
            read += n
        }
        return if (read == count) out else out.copyOf(read)
    }

    private fun isAuthed(cookieHeader: String?): Boolean {
        if (!sessionValid) return false
        val cookie = cookieHeader ?: return false
        return cookie.contains("SID=ok")
    }

    /** Parses an URL-encoded query string or form body. */
    private fun parseParams(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (part in raw.split('&')) {
            if (part.isEmpty()) continue
            val idx = part.indexOf('=')
            val name = if (idx >= 0) part.substring(0, idx) else part
            val value = if (idx >= 0) part.substring(idx + 1) else ""
            result[URLDecoder.decode(name, "UTF-8")] = URLDecoder.decode(value, "UTF-8")
        }
        return result
    }

    // ---------------- Firmware behaviour ----------------

    private fun applyPost(page: String, form: Map<String, String>) {
        val action = form["IF_ACTION"] ?: ""
        when (page) {
            "net_wlan_essid_t.gch" -> if (action == "apply") {
                form["ESSID"]?.let { state["ESSID"] = it }
                form["ESSIDHideEnable"]?.let { state["ESSIDHideEnable"] = it }
            }
            "net_wlan_secrity_t.gch" -> if (action == "apply") {
                form["KeyPassphrase"]?.let { state["KeyPassphrase"] = it }
                form["PreSharedKey"]?.let { state["PreSharedKey"] = it }
            }
            "net_11n_conf_t.gch" -> if (action == "apply") {
                for (key in listOf("Standard", "TxPower", "BandWidth", "Channel", "11nMode")) {
                    form[key]?.let { state[key] = it }
                }
            }
            "net_wlan_MacFilter_t.gch" -> when (action) {
                "apply" -> form["ACLPolicy"]?.let { state["ACLPolicy"] = it }
                "new" -> {
                    val mac = form["MACAddress"]?.uppercase().orEmpty()
                    if (mac.isNotEmpty()) {
                        synchronized(rules) {
                            if (!rules.contains(mac)) rules.add(mac)
                        }
                    }
                }
                "delete" -> {
                    val idx = form["IF_INDEX"]?.toIntOrNull()
                    if (idx != null) {
                        synchronized(rules) {
                            if (idx in rules.indices) rules.removeAt(idx)
                        }
                    }
                }
            }
        }
    }

    private fun renderPage(page: String): String = when (page) {
        "status_dsl_info_t.gch" -> dslPage()
        "net_dhcp_dynamic_t.gch" -> dhcpPage()
        "net_wlan_assoc_t.gch" -> assocPage()
        "net_wlan_essid_t.gch" -> essidPage()
        "net_wlan_secrity_t.gch" -> secrityPage()
        "net_11n_conf_t.gch" -> n11Page()
        "net_wlan_MacFilter_t.gch" -> macFilterPage()
        else -> "<html><body>unknown page</body></html>"
    }

    /**
     * Renders one WLAN page the way this firmware does: an fSubmit form
     * of hidden inputs with EMPTY values, each followed by its (empty)
     * template Transfer_meaning script, then — after the form — the real
     * instance Transfer_meaning block, plus the session token script.
     */
    private fun wlanPage(
        keys: List<String>,
        instance: Map<String, String>,
        extra: String = ""
    ): String {
        val sb = StringBuilder()
        sb.append("<html><head><title>ZXHN H108N V2.5</title></head><body>\n")
        sb.append("<FORM NAME=fSubmit ID=fSubmit METHOD='POST' action=>\n")
        for (key in keys) {
            sb.append("<INPUT type='hidden' name=").append(key)
                .append(" ID=").append(key).append(" value=''> ")
                .append("<script language=javascript>Transfer_meaning('")
                .append(key).append("','');</script>\n")
        }
        sb.append("</FORM>\n<script language=javascript>\n")
        for (key in keys) {
            sb.append("Transfer_meaning('").append(key).append("','")
                .append(instance[key] ?: "").append("');\n")
        }
        sb.append("</script>\n")
        sb.append(extra)
        sb.append("<script language=javascript>var session_token = \"99887766\";</script>\n")
        sb.append("</body></html>")
        return sb.toString()
    }

    private fun selectHtml(id: String, options: List<String>): String {
        val sb = StringBuilder()
        sb.append("<select id=\"").append(id).append("\">")
        for (opt in options) {
            sb.append("<option value=\"").append(opt).append("\">")
                .append(opt).append("</option>")
        }
        sb.append("</select>\n")
        return sb.toString()
    }

    private fun essidPage(): String {
        val instance = linkedMapOf(
            "IF_ACTION" to "",
            "IF_ERRORSTR" to "SUCC",
            "IF_ERRORTYPE" to "-1",
            "IF_CONFIGTAG" to "",
            "IF_VIEWID" to "IGD.LD1.WLAN1",
            "Enable" to "1",
            "ESSID" to state.getValue("ESSID"),
            "ESSIDHideEnable" to state.getValue("ESSIDHideEnable"),
            "MaxUserNum" to "10",
            "Priority" to "1"
        )
        return wlanPage(instance.keys.toList(), instance)
    }

    private fun secrityPage(): String {
        val instance = linkedMapOf(
            "IF_ACTION" to "",
            "IF_VIEWID" to "IGD.LD1.WLAN1",
            "BeaconType" to "WPA2-PSK",
            "WPAAuthMode" to "PSK",
            "KeyPassphrase" to state.getValue("KeyPassphrase"),
            "PreSharedKey" to state.getValue("PreSharedKey"),
            "AssociatedDeviceMACAddress" to "00:00:00:00:00:00"
        )
        return wlanPage(instance.keys.toList(), instance)
    }

    private fun n11Page(): String {
        val instance = linkedMapOf(
            "IF_ACTION" to "",
            "Standard" to state.getValue("Standard"),
            "TxPower" to state.getValue("TxPower"),
            "BandWidth" to state.getValue("BandWidth"),
            "Channel" to state.getValue("Channel"),
            "11nMode" to state.getValue("11nMode"),
            "ChannelsInUse" to "1-13"
        )
        val extra = selectHtml("Frm_DataRates", listOf("b", "g", "n", "g,n", "b,g", "b,g,n")) +
            selectHtml("Frm_TxPower", listOf("100%", "80%", "60%", "40%", "20%")) +
            selectHtml("Frm_BandWidth", listOf("20Mhz", "40Mhz"))
        return wlanPage(instance.keys.toList(), instance, extra)
    }

    private fun macFilterPage(): String {
        val instance = linkedMapOf(
            "IF_ACTION" to "",
            "IF_INDEX" to "-1",
            "IF_INSTNUM" to rules.size.toString(),
            "IF_VIEWID" to "IGD.LD1.WLAN1",
            "Interface" to "",
            "MACAddress" to "",
            "ACLPolicy" to state.getValue("ACLPolicy")
        )
        val extra = StringBuilder()
        extra.append(selectHtml("Frm_Mode", listOf("Disabled", "Ban", "Allow")))
        synchronized(rules) {
            for (rule in rules) {
                extra.append("<script language=javascript>Transfer_meaning('MACAddress','")
                    .append(rule).append("');</script>\n")
            }
        }
        return wlanPage(instance.keys.toList(), instance, extra.toString())
    }

    private fun dslPage(): String = """
        <html><head><title>ZXHN H108N V2.5</title></head><body>
        <form name="fSubmit" method="post">
          <input type="hidden" name="Upstream_noise_margin" value="105">
          <input type="hidden" name="Downstream_noise_margin" value="62">
          <input type="hidden" name="Upstream_attenuation" value="159">
          <input type="hidden" name="Downstream_attenuation" value="155">
        </form>
        <table>
          <tr><td class="tdleft">Link Status</td><td class="tdright">Connected</td></tr>
          <tr><td class="tdleft">Modulation Type</td><td class="tdright">ADSL_2plus</td></tr>
          <tr><td class="tdleft">Actual Rate (Up/Down)</td><td class="tdright">2016/18431 kbps</td></tr>
          <tr><td class="tdleft">Attainable Rate (Up/Down)</td><td class="tdright">2204/21840 kbps</td></tr>
          <tr><td class="tdleft">CRC Errors (Up/Down)</td><td class="tdright">3/81</td></tr>
        </table>
        </body></html>
    """.trimIndent()

    private fun dhcpPage(): String = """
        <html><head><title>ZXHN H108N V2.5</title></head><body>
        <script language=javascript>Transfer_meaning('HostName0','Pixel');</script>
        <script language=javascript>Transfer_meaning('IPAddr0','192\x2e168\x2e1\x2e5');</script>
        <script language=javascript>Transfer_meaning('MACAddr0','AA\x3aBB\x3aCC\x3aDD\x3aEE\x3a01');</script>
        <script language=javascript>Transfer_meaning('ExpiredTime0','3600');</script>
        </body></html>
    """.trimIndent()

    private fun assocPage(): String =
        "<html><body><script language=javascript>" +
            "Transfer_meaning('TotalAssociations','1');</script></body></html>"

    // ---------------- End-to-end scenarios ----------------

    private fun ip(): String = "127.0.0.1:$port"

    /** Logs the shared client in with the mock's admin credentials. */
    private suspend fun loginOk() {
        assertTrue(client.login(ip(), "admin", "admin123"))
    }

    @Test
    fun loginAndDslAndDevices() {
        runBlocking {
            // Login: a wrong password is rejected, the right one works.
            assertFalse(client.login(ip(), "admin", "wrongpass"))
            loginOk()

            // DSL stats: rates from the table pairs, SNR/attenuation
            // from hidden inputs, status/modulation/CRC from the rows.
            val dsl = client.getDslStats()
            assertEquals("18431", dsl.downRateKbps)
            assertEquals("2016", dsl.upRateKbps)
            assertEquals("21840", dsl.maxDownKbps)
            assertTrue(dsl.downSnrDb.contains("6.2"))
            assertTrue(dsl.upSnrDb.contains("10.5"))
            assertEquals("Connected", dsl.status)
            assertEquals("ADSL_2plus", dsl.modulation)
            assertEquals("3/81", dsl.crcErrors)

            // DHCP devices, with the firmware's \xHH escapes decoded.
            val devices = client.getConnectedDevices()
            assertEquals(1, devices.size)
            assertEquals("Pixel", devices[0].hostName)
            assertEquals("192.168.1.5", devices[0].ipAddress)
            assertEquals("AA:BB:CC:DD:EE:01", devices[0].macAddress)
        }
    }

    @Test
    fun wifiReadAndApplyAndSsidAndPassword() {
        runBlocking {
            loginOk()

            // Wi-Fi settings from the Transfer_meaning object model,
            // option lists from the static Frm_* selects.
            val wifi = client.getWifiSettings()
            assertEquals("AAH", wifi.ssid)
            assertTrue(wifi.ssidHidden)
            assertTrue(wifi.wifiEnabled)
            assertEquals("b", wifi.standard)
            assertTrue(wifi.standardOptions.contains("b,g,n"))
            assertTrue(wifi.bandWidthOptions.contains("40Mhz"))
            assertTrue(wifi.txPowerOptions.contains("20%"))
            assertEquals("11", wifi.channel)
            assertTrue(wifi.passwordFieldPresent)

            // Advanced Wi-Fi apply (the "Max" preset values), verified
            // by reading the settings back.
            assertTrue(client.applyWifiAdvanced("b,g,n", "40Mhz", "100%", "11"))
            val wifiAfter = client.getWifiSettings()
            assertEquals("b,g,n", wifiAfter.standard)
            assertEquals("40Mhz", wifiAfter.bandWidth)
            assertEquals("1", wifiAfter.mode11n)

            // SSID change + unhide.
            assertTrue(client.updateSsid("TestNet", false))
            val wifiRenamed = client.getWifiSettings()
            assertEquals("TestNet", wifiRenamed.ssid)
            assertFalse(wifiRenamed.ssidHidden)

            // Wi-Fi password change lands in the router state
            // (KeyPassphrase, with PreSharedKey synced by the client).
            assertTrue(client.updateWifiPassword("newpass456"))
            assertEquals("newpass456", state["KeyPassphrase"])
            assertEquals("newpass456", state["PreSharedKey"])
        }
    }

    @Test
    fun macFilterBlockKickUnblock() {
        runBlocking {
            loginOk()

            // MAC filter starts empty + Disabled; blocking switches
            // the ACL policy to Ban first, then adds the rule.
            val blocked0 = client.getBlockedMacs()
            assertTrue(blocked0.macs.isEmpty())
            assertEquals("Disabled", blocked0.aclPolicy)
            assertTrue(client.blockMacAddress("AA:BB:CC:DD:EE:FF"))
            assertEquals("Ban", state["ACLPolicy"])
            val blocked1 = client.getBlockedMacs()
            assertEquals("Ban", blocked1.aclPolicy)
            assertTrue(blocked1.macs.contains("AA:BB:CC:DD:EE:FF"))

            // Blocking the same MAC again is a verified no-op (still
            // exactly one rule), and kicking a permanently blocked
            // device is refused so the permanent block survives.
            assertTrue(client.blockMacAddress("AA:BB:CC:DD:EE:FF"))
            assertEquals(1, client.getBlockedMacs().macs.size)
            assertFalse(client.kickDevice("AA:BB:CC:DD:EE:FF"))
            assertTrue(client.getBlockedMacs().macs.contains("AA:BB:CC:DD:EE:FF"))

            // Kick adds a temporary rule and removes it again; the
            // permanent rule from the block step must survive.
            assertTrue(client.kickDevice("11:22:33:44:55:66"))
            val afterKick = client.getBlockedMacs()
            assertFalse(afterKick.macs.contains("11:22:33:44:55:66"))
            assertTrue(afterKick.macs.contains("AA:BB:CC:DD:EE:FF"))

            // Unblock removes the rule; unknown MACs report false.
            assertTrue(client.unblockMac("AA:BB:CC:DD:EE:FF"))
            assertTrue(client.getBlockedMacs().macs.isEmpty())
            assertFalse(client.unblockMac("22:33:44:55:66:77"))
        }
    }

    @Test
    fun sessionExpiryAutoReloginAndExport() {
        runBlocking {
            loginOk()

            // Set a new Wi-Fi password (the export must never contain
            // it) and block a MAC so the ACL policy becomes Ban.
            assertTrue(client.updateWifiPassword("newpass456"))
            assertTrue(client.blockMacAddress("AA:BB:CC:DD:EE:FF"))
            assertEquals("Ban", state["ACLPolicy"])

            // Dropped session: the next fetch hits the expired
            // session, the client re-logs in once automatically, and
            // reads keep working.
            expireNextGet.set(true)
            val dslAfterExpiry = client.getDslStats()
            assertEquals("18431", dslAfterExpiry.downRateKbps)
            assertEquals("Ban", client.getBlockedMacs().aclPolicy)

            // The HTML export contains the fetched pages but never
            // the Wi-Fi password (current or previous).
            val export = client.exportRouterHtml()
            assertTrue(export.contains("status_dsl_info_t"))
            assertTrue(export.contains("net_wlan_MacFilter_t"))
            assertFalse(export.contains("newpass456"))
            assertFalse(export.contains("oldpass123"))
        }
    }

    companion object {
        private const val LOGIN_OK_PAGE =
            "<html><head><title>start</title></head><body>Login successful</body></html>"

        /** Mock router state at boot, mirroring the user's real router. */
        private val DEFAULT_STATE: Map<String, String> = linkedMapOf(
            "ESSID" to "AAH",
            "ESSIDHideEnable" to "1",
            "Standard" to "b",
            "TxPower" to "100%",
            "BandWidth" to "20Mhz",
            "Channel" to "11",
            "11nMode" to "0",
            "ACLPolicy" to "Disabled",
            "KeyPassphrase" to "oldpass123",
            "PreSharedKey" to "oldpass123"
        )
    }
}
