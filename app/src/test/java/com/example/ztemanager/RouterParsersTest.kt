package com.example.ztemanager

import com.example.ztemanager.network.extractSessionToken
import com.example.ztemanager.network.formatTenths
import com.example.ztemanager.network.normalizeHost
import com.example.ztemanager.network.parseTransferMeaning
import com.example.ztemanager.network.sha256
import com.example.ztemanager.network.decodeZteEscapes
import com.example.ztemanager.network.parseDslStats
import com.example.ztemanager.network.parseHiddenInputs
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
}
