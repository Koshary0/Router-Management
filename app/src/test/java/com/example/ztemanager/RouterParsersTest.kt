package com.example.ztemanager

import com.example.ztemanager.network.extractSessionToken
import com.example.ztemanager.network.formatTenths
import com.example.ztemanager.network.normalizeHost
import com.example.ztemanager.network.parseTransferMeaning
import com.example.ztemanager.network.sha256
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
