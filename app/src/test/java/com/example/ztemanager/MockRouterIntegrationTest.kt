package com.example.ztemanager

import com.example.ztemanager.network.ZteRouterClient
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Integration test: runs the REAL [ZteRouterClient] (constructed with a
 * null Context, so no Android framework is needed) against an in-process
 * mock of the ZXHN H108N V2.5 firmware served by the JDK's HttpServer on
 * 127.0.0.1 with an ephemeral port.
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

    private lateinit var server: HttpServer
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

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange -> handleExchange(exchange) }
        server.executor = Executors.newCachedThreadPool()
        server.start()
        port = server.address.port

        client = ZteRouterClient(null) { _, _ -> }
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    // ---------------- HTTP plumbing ----------------

    private fun handleExchange(exchange: HttpExchange) {
        try {
            val path = exchange.requestURI.path ?: "/"
            val query = parseParams(exchange.requestURI.rawQuery)
            val requestBody = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val isGet = exchange.requestMethod.equals("GET", ignoreCase = true)
            val isPost = exchange.requestMethod.equals("POST", ignoreCase = true)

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
                    if (isAuthed(exchange)) renderPage(query["nextpage"] ?: "") else loginPage
                }
                path == "/getpage.gch" && isPost -> {
                    if (isAuthed(exchange)) {
                        val page = query["nextpage"] ?: ""
                        applyPost(page, parseParams(requestBody))
                        renderPage(page)
                    } else {
                        loginPage
                    }
                }
                else -> loginPage
            }

            val bytes = response.toByteArray(Charsets.UTF_8)
            setCookie?.let { exchange.responseHeaders.add("Set-Cookie", it) }
            exchange.responseHeaders.set("Content-Type", "text/html")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { out -> out.write(bytes) }
        } catch (e: Exception) {
            // Never let a handler failure hang the client mid-test.
            try {
                val bytes = loginPage.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { out -> out.write(bytes) }
            } catch (_: Exception) {
            }
        } finally {
            exchange.close()
        }
    }

    private fun isAuthed(exchange: HttpExchange): Boolean {
        if (!sessionValid) return false
        val cookie = exchange.requestHeaders.getFirst("Cookie") ?: return false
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
        <script language=javascript>Transfer_meaning('IPAddr0','192.168.1.5');</script>
        <script language=javascript>Transfer_meaning('MACAddr0','AA\x3aBB\x3aCC\x3aDD\x3aEE\x3a01');</script>
        <script language=javascript>Transfer_meaning('ExpiredTime0','3600');</script>
        </body></html>
    """.trimIndent()

    private fun assocPage(): String =
        "<html><body><script language=javascript>" +
            "Transfer_meaning('TotalAssociations','1');</script></body></html>"

    // ---------------- End-to-end scenario ----------------

    @Test
    fun clientAgainstMockFirmware() {
        runBlocking {
            val ip = "127.0.0.1:$port"

            // 1. Login: a wrong password is rejected, the right one works.
            assertFalse(client.login(ip, "admin", "wrongpass"))
            assertTrue(client.login(ip, "admin", "admin123"))

            // 2. DSL stats: rates from the table pairs, SNR/attenuation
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

            // 3. DHCP devices, with the firmware's \xHH escapes decoded.
            val devices = client.getConnectedDevices()
            assertEquals(1, devices.size)
            assertEquals("Pixel", devices[0].hostName)
            assertEquals("192.168.1.5", devices[0].ipAddress)
            assertEquals("AA:BB:CC:DD:EE:01", devices[0].macAddress)

            // 4. Wi-Fi settings from the Transfer_meaning object model,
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

            // 5. Advanced Wi-Fi apply (the "Max" preset values), verified
            // by reading the settings back.
            assertTrue(client.applyWifiAdvanced("b,g,n", "40Mhz", "100%", "11"))
            val wifiAfter = client.getWifiSettings()
            assertEquals("b,g,n", wifiAfter.standard)
            assertEquals("40Mhz", wifiAfter.bandWidth)
            assertEquals("1", wifiAfter.mode11n)

            // 6. SSID change + unhide.
            assertTrue(client.updateSsid("TestNet", false))
            val wifiRenamed = client.getWifiSettings()
            assertEquals("TestNet", wifiRenamed.ssid)
            assertFalse(wifiRenamed.ssidHidden)

            // 7. Wi-Fi password change lands in the router state
            // (KeyPassphrase, with PreSharedKey synced by the client).
            assertTrue(client.updateWifiPassword("newpass456"))
            assertEquals("newpass456", state["KeyPassphrase"])
            assertEquals("newpass456", state["PreSharedKey"])

            // 8. MAC filter starts empty + Disabled; blocking switches
            // the ACL policy to Ban first, then adds the rule.
            val blocked0 = client.getBlockedMacs()
            assertTrue(blocked0.macs.isEmpty())
            assertEquals("Disabled", blocked0.aclPolicy)
            assertTrue(client.blockMacAddress("AA:BB:CC:DD:EE:FF"))
            assertEquals("Ban", state["ACLPolicy"])
            val blocked1 = client.getBlockedMacs()
            assertEquals("Ban", blocked1.aclPolicy)
            assertTrue(blocked1.macs.contains("AA:BB:CC:DD:EE:FF"))

            // 9. Kick adds a temporary rule and removes it again; the
            // permanent rule from step 8 must survive.
            assertTrue(client.kickDevice("11:22:33:44:55:66"))
            val afterKick = client.getBlockedMacs()
            assertFalse(afterKick.macs.contains("11:22:33:44:55:66"))
            assertTrue(afterKick.macs.contains("AA:BB:CC:DD:EE:FF"))

            // 10. Unblock removes the rule; unknown MACs report false.
            assertTrue(client.unblockMac("AA:BB:CC:DD:EE:FF"))
            assertTrue(client.getBlockedMacs().macs.isEmpty())
            assertFalse(client.unblockMac("22:33:44:55:66:77"))

            // 11. Dropped session: the next fetch hits the expired
            // session, the client re-logs in once automatically, and
            // reads keep working.
            expireNextGet.set(true)
            val dslAfterExpiry = client.getDslStats()
            assertEquals("18431", dslAfterExpiry.downRateKbps)
            assertEquals("Ban", client.getBlockedMacs().aclPolicy)

            // 12. The HTML export contains the fetched pages but never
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
