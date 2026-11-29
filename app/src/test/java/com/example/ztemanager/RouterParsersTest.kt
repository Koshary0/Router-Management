package com.example.ztemanager

import com.example.ztemanager.network.extractSessionToken
import com.example.ztemanager.network.formatTenths
import com.example.ztemanager.network.normalizeHost
import com.example.ztemanager.network.parseTransferMeaning
import com.example.ztemanager.network.sha256
import com.example.ztemanager.network.decodeZteEscapes
import com.example.ztemanager.network.parseDslStats
import com.example.ztemanager.network.parseTableRows
import com.example.ztemanager.network.parseHiddenInputs
import com.example.ztemanager.network.findField
import com.example.ztemanager.network.parseFormFields
import com.example.ztemanager.network.parseMacAddresses
import com.example.ztemanager.network.parseSelectOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouterParsersTest {

    // ---------------- parseTransferMeaning ----------------

    @Test
    fun `parseTransferMeaning extracts key value pairs`() {
        val html = """
            <script>
            Transfer_meaning('DownstreamCurrRate','9936');
            Transfer_meaning('UpstreamCurrRate', '1020');
            Transfer_meaning("LinkStatus","Connected");
            </script>
        """.trimIndent()

        val map = parseTransferMeaning(html)

        assertEquals(3, map.size)
        assertEquals("9936", map["DownstreamCurrRate"])
        assertEquals("1020", map["UpstreamCurrRate"])
        assertEquals("Connected", map["LinkStatus"])
    }

    @Test
    fun `parseTransferMeaning keeps empty values`() {
        val map = parseTransferMeaning("Transfer_meaning('HostName3','')")
        assertEquals("", map["HostName3"])
    }

    @Test
    fun `parseTransferMeaning returns empty map for unrelated html`() {
        assertTrue(parseTransferMeaning("<html><body>login</body></html>").isEmpty())
        assertTrue(parseTransferMeaning("").isEmpty())
    }

    @Test
    fun `parseTransferMeaning later duplicate key wins`() {
        val map = parseTransferMeaning(
            "Transfer_meaning('LinkStatus','Down') Transfer_meaning('LinkStatus','Up')"
        )
        assertEquals("Up", map["LinkStatus"])
    }

    // ---------------- extractSessionToken ----------------

    @Test
    fun `extractSessionToken finds var assignment`() {
        val html = """<script>var _SESSION_TOKEN = "a1b2c3d4";</script>"""
        assertEquals("a1b2c3d4", extractSessionToken(html))
    }

    @Test
    fun `extractSessionToken finds lowercase session_token`() {
        val html = """session_token = 'xyz-789'"""
        assertEquals("xyz-789", extractSessionToken(html))
    }

    @Test
    fun `extractSessionToken finds hidden input value`() {
        val html = """<input type="hidden" name="_SESSION_TOKEN" value="tok123">"""
        assertEquals("tok123", extractSessionToken(html))
    }

    @Test
    fun `extractSessionToken returns null when absent`() {
        assertNull(extractSessionToken("<html>no token here</html>"))
        assertNull(extractSessionToken(""))
    }

    // ---------------- formatTenths ----------------

    @Test
    fun `formatTenths converts tenths of dB`() {
        assertEquals("12.3 dB", formatTenths("123"))
        assertEquals("0.5 dB", formatTenths("5"))
        assertEquals("-4.5 dB", formatTenths("-45"))
        assertEquals("0.0 dB", formatTenths("0"))
    }

    @Test
    fun `formatTenths falls back to dashes`() {
        assertEquals("--", formatTenths(null))
        assertEquals("--", formatTenths(""))
        assertEquals("--", formatTenths("not-a-number"))
    }

    // ---------------- sha256 ----------------

    @Test
    fun `sha256 matches known vectors`() {
        // Well-known FIPS 180-4 test vectors.
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256("abc")
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256("")
        )
    }

    @Test
    fun `sha256 output is 64 lowercase hex chars`() {
        val out = sha256("admin12345678")
        assertEquals(64, out.length)
        assertTrue(out.all { it in '0'..'9' || it in 'a'..'f' })
    }

    // ---------------- normalizeHost ----------------

    @Test
    fun `normalizeHost accepts bare IPv4`() {
        val n = normalizeHost("192.168.1.1")
        assertEquals("192.168.1.1", n?.host)
        assertEquals("http://192.168.1.1", n?.baseUrl)
        assertFalse(n?.useHttps ?: true)
    }

    @Test
    fun `normalizeHost strips scheme trailing slash and path`() {
        assertEquals("http://192.168.1.1", normalizeHost("http://192.168.1.1/")?.baseUrl)
        assertEquals("http://192.168.1.1", normalizeHost("http://192.168.1.1/login.html")?.baseUrl)
        assertEquals("192.168.0.1", normalizeHost("  192.168.0.1  ")?.host)
    }

    @Test
    fun `normalizeHost keeps https and port`() {
        val n = normalizeHost("https://192.168.1.254:8443/login")
        assertEquals("192.168.1.254", n?.host)
        assertEquals("https://192.168.1.254:8443", n?.baseUrl)
        assertTrue(n?.useHttps ?: false)
    }

    @Test
    fun `normalizeHost keeps http port in baseUrl but not in host`() {
        val n = normalizeHost("192.168.1.1:8080")
        assertEquals("192.168.1.1", n?.host)
        assertEquals("http://192.168.1.1:8080", n?.baseUrl)
    }

    @Test
    fun `normalizeHost accepts hostnames`() {
        val n = normalizeHost("router.local")
        assertEquals("router.local", n?.host)
        assertEquals("http://router.local", n?.baseUrl)
    }

    @Test
    fun `normalizeHost rejects empty and blank input`() {
        assertNull(normalizeHost(""))
        assertNull(normalizeHost("   "))
        assertNull(normalizeHost("http://"))
        assertNull(normalizeHost("https://"))
        assertNull(normalizeHost("/"))
    }

    @Test
    fun `normalizeHost rejects whitespace and illegal characters`() {
        assertNull(normalizeHost("192.168. 1.1"))
        assertNull(normalizeHost("bad host"))
        assertNull(normalizeHost("192.168.1.1;rm"))
        assertNull(normalizeHost("user@192.168.1.1"))
    }

    @Test
    fun `normalizeHost rejects invalid ports`() {
        assertNull(normalizeHost("192.168.1.1:abc"))
        assertNull(normalizeHost("192.168.1.1:0"))
        assertNull(normalizeHost("192.168.1.1:99999"))
    }
}

class DslFirmwareParsingTest {
    // Sample modelled on the real H108N V2.5 (WE) status_dsl_info_t.gch page
    // from the user's router dump: rates as "Up/Down kbps" table text,
    // SNR/attenuation ONLY in hidden inputs, nothing in Transfer_meaning.
    private val firmwareHtml = """
        <html><body>
        <table>
          <tr><td>DSL Current Rate (Up/Down)</td><td>2016/18431 kbps</td></tr>
          <tr><td>DSL Max Rate (Up/Down)</td><td>2204/22672 kbps</td></tr>
        </table>
        <form name="fSubmit">
          <input type="hidden" name="Upstream_noise_margin" value="105">
          <input type="hidden" name="Downstream_noise_margin" value="62">
          <input type="hidden" name="Upstream_attenuation" value="159">
          <input type="hidden" name="Downstream_attenuation" value="155">
        </form>
        </body></html>
    """.trimIndent()

    @org.junit.Test
    fun dslRatesComeFromTablePairsUpFirst() {
        val stats = parseDslStats(firmwareHtml)
        org.junit.Assert.assertEquals("18431", stats.downRateKbps)
        org.junit.Assert.assertEquals("2016", stats.upRateKbps)
        org.junit.Assert.assertEquals("22672", stats.maxDownKbps)
        org.junit.Assert.assertEquals("2204", stats.maxUpKbps)
    }

    @org.junit.Test
    fun dslSnrAndAttenuationComeFromHiddenInputs() {
        val stats = parseDslStats(firmwareHtml)
        org.junit.Assert.assertEquals("6.2 dB", stats.downSnrDb)
        org.junit.Assert.assertEquals("10.5 dB", stats.upSnrDb)
        org.junit.Assert.assertEquals("15.5 dB", stats.downAttnDb)
        org.junit.Assert.assertEquals("15.9 dB", stats.upAttnDb)
    }

    @org.junit.Test
    fun zteHexEscapesAreDecoded() {
        org.junit.Assert.assertEquals("My-Phone: 5G", decodeZteEscapes("""My\x2dPhone\x3a\x205G"""))
        org.junit.Assert.assertEquals("plain", decodeZteEscapes("plain"))
    }

    @org.junit.Test
    fun hiddenInputsParseRegardlessOfAttributeOrder() {
        val map = parseHiddenInputs("""<input value="42" type="hidden" name="Answer">""")
        org.junit.Assert.assertEquals("42", map["Answer"])
    }

    // Second sample modelled on the real page's labelled status rows:
    // <td class="tdleft">LABEL</td><td class="tdright">VALUE</td>, with
    // SNR/attenuation still only in hidden inputs.
    private val tableRowHtml = """
        <html><body>
        <table>
          <tr><td class="tdleft">Link Status</td><td class="tdright">Connected</td></tr>
          <tr><td class="tdleft">Modulation Type</td><td class="tdright">ADSL_2plus</td></tr>
          <tr><td class="tdleft">Actual Rate (Up/Down)</td><td class="tdright">2016/18431 kbps</td></tr>
          <tr><td class="tdleft">Attainable Rate (Up/Down)</td><td class="tdright">2204/21840 kbps</td></tr>
          <tr><td class="tdleft">CRC Errors (Up/Down)</td><td class="tdright">3/81</td></tr>
        </table>
        <form name="fSubmit">
          <input type="hidden" name="Upstream_noise_margin" value="105">
          <input type="hidden" name="Downstream_noise_margin" value="62">
          <input type="hidden" name="Upstream_attenuation" value="159">
          <input type="hidden" name="Downstream_attenuation" value="155">
        </form>
        </body></html>
    """.trimIndent()

    @org.junit.Test
    fun tableRowsParseLabelsAndValues() {
        val rows = parseTableRows(tableRowHtml)
        org.junit.Assert.assertEquals("Connected", rows["Link Status"])
        org.junit.Assert.assertEquals("ADSL_2plus", rows["Modulation Type"])
        org.junit.Assert.assertEquals("2016/18431 kbps", rows["Actual Rate (Up/Down)"])
        org.junit.Assert.assertEquals("2204/21840 kbps", rows["Attainable Rate (Up/Down)"])
        org.junit.Assert.assertEquals("3/81", rows["CRC Errors (Up/Down)"])
    }

    @org.junit.Test
    fun dslLabelledRowsGiveStatusModulationAndCrc() {
        val stats = parseDslStats(tableRowHtml)
        org.junit.Assert.assertEquals("Connected", stats.status)
        org.junit.Assert.assertEquals("ADSL_2plus", stats.modulation)
        org.junit.Assert.assertEquals("3/81", stats.crcErrors)
        org.junit.Assert.assertEquals("18431", stats.downRateKbps)
        org.junit.Assert.assertEquals("2016", stats.upRateKbps)
        org.junit.Assert.assertEquals("21840", stats.maxDownKbps)
        org.junit.Assert.assertEquals("2204", stats.maxUpKbps)
        org.junit.Assert.assertEquals("6.2 dB", stats.downSnrDb)
        org.junit.Assert.assertEquals("10.5 dB", stats.upSnrDb)
    }
}

class FormEngineTest {

    // A miniature router page with all three forms, modelled on the real
    // firmware layout: only fSubmit fields may ever be collected.
    private val page = """
        <html><body>
        <form name="fLogin" method="post">
          <input type="text" name="Username" value="admin">
          <input type="password" name="Password" value="should-not-leak">
          <input type="hidden" name="Frm_Logintoken" value="12345">
        </form>
        <form name="flogout" method="post">
          <input type="hidden" name="logout" value="1">
        </form>
        <form name="fSubmit" method="post">
          <input type="hidden" name="IF_ACTION" value="apply">
          <input type="hidden" name="_SESSION_TOKEN" value="tok-abc">
          <input type="text" name="ESSID" value="AAH">
          <input type="hidden" name="ESSIDHideEnable" value="0">
          <input type="checkbox" name="Enable" value="1" checked>
          <input type="checkbox" name="VapIsolationEnable" value="1">
          <input type="radio" name="Priority" value="0">
          <input type="radio" name="Priority" value="1" checked>
          <input type="submit" name="Submit" value="Apply">
          <select name="Standard">
            <option value="b">802.11b</option>
            <option value="g">802.11g</option>
            <option value="bgn" selected>802.11b/g/n</option>
          </select>
          <select name="BandWidth">
            <option value="20Mhz">20 MHz</option>
            <option value="40Mhz">40 MHz</option>
          </select>
          <textarea name="Remark">Tom &amp; Jerry&#39;s &quot;router&quot;</textarea>
        </form>
        </body></html>
    """.trimIndent()

    @org.junit.Test
    fun fSubmitIsolationExcludesLoginAndLogoutForms() {
        val fields = parseFormFields(page)
        org.junit.Assert.assertFalse(fields.containsKey("Username"))
        org.junit.Assert.assertFalse(fields.containsKey("Password"))
        org.junit.Assert.assertFalse(fields.containsKey("Frm_Logintoken"))
        org.junit.Assert.assertFalse(fields.containsKey("logout"))
        org.junit.Assert.assertTrue(fields.containsKey("ESSID"))
    }

    @org.junit.Test
    fun formFieldsCollectInputsInDocumentOrder() {
        val fields = parseFormFields(page)
        org.junit.Assert.assertEquals("apply", fields["IF_ACTION"])
        org.junit.Assert.assertEquals("tok-abc", fields["_SESSION_TOKEN"])
        org.junit.Assert.assertEquals("AAH", fields["ESSID"])
        org.junit.Assert.assertEquals("0", fields["ESSIDHideEnable"])
        org.junit.Assert.assertEquals(
            listOf("IF_ACTION", "_SESSION_TOKEN", "ESSID", "ESSIDHideEnable",
                "Enable", "Priority", "Standard", "BandWidth", "Remark"),
            fields.keys.toList()
        )
    }

    @org.junit.Test
    fun uncheckedCheckboxAndRadioAreExcluded() {
        val fields = parseFormFields(page)
        org.junit.Assert.assertEquals("1", fields["Enable"])
        org.junit.Assert.assertFalse(fields.containsKey("VapIsolationEnable"))
        org.junit.Assert.assertEquals("1", fields["Priority"])
        org.junit.Assert.assertFalse(fields.containsKey("Submit"))
    }

    @org.junit.Test
    fun checkedCheckboxWithoutValueDefaultsToOn() {
        val fields = parseFormFields(
            """<form name="fSubmit"><input type="checkbox" name="Flag" checked></form>"""
        )
        org.junit.Assert.assertEquals("on", fields["Flag"])
    }

    @org.junit.Test
    fun selectUsesSelectedOptionElseFirst() {
        val fields = parseFormFields(page)
        org.junit.Assert.assertEquals("bgn", fields["Standard"])
        org.junit.Assert.assertEquals("20Mhz", fields["BandWidth"])
    }

    @org.junit.Test
    fun textareaAndEntitiesAreDecoded() {
        val fields = parseFormFields(page)
        org.junit.Assert.assertEquals("Tom & Jerry's \"router\"", fields["Remark"])
    }

    @org.junit.Test
    fun hexEscapesInValuesAreDecoded() {
        val fields = parseFormFields(
            """<form name="fSubmit"><input type="text" name="ESSID" value="My\x2dWiFi"></form>"""
        )
        org.junit.Assert.assertEquals("My-WiFi", fields["ESSID"])
    }

    @org.junit.Test
    fun missingNamedFormFallsBackToWholePage() {
        val fields = parseFormFields(
            """<input type="hidden" name="Only" value="1">""", formName = "fSubmit"
        )
        org.junit.Assert.assertEquals("1", fields["Only"])
    }

    @org.junit.Test
    fun selectOptionsReturnValueLabelPairs() {
        val options = parseSelectOptions(page, "fSubmit", "Standard")
        org.junit.Assert.assertEquals(
            listOf("b" to "802.11b", "g" to "802.11g", "bgn" to "802.11b/g/n"),
            options
        )
        org.junit.Assert.assertTrue(parseSelectOptions(page, "fSubmit", "NoSuchField").isEmpty())
    }

    @org.junit.Test
    fun findFieldMatchesCaseInsensitivelyByPatternOrderOfKeys() {
        val fields = parseFormFields(page)
        org.junit.Assert.assertEquals("ESSID", findField(fields, "ESSID", "SSID"))
        org.junit.Assert.assertEquals("ESSIDHideEnable", findField(fields, "ESSIDHideEnable", "Hide"))
        org.junit.Assert.assertEquals("Standard", findField(fields, "Standard", "CardMode", "Mode"))
        org.junit.Assert.assertNull(findField(fields, "TxPower"))
    }

    @org.junit.Test
    fun macAddressesAreNormalizedAndDeduplicated() {
        val macs = parseMacAddresses(
            "rule1 aa:bb:cc:dd:ee:ff rule2 AA-BB-CC-DD-EE-FF other 00:11:22:33:44:55 bad zz:11:22:33:44:55"
        )
        org.junit.Assert.assertEquals(listOf("AA:BB:CC:DD:EE:FF", "00:11:22:33:44:55"), macs)
    }
}
