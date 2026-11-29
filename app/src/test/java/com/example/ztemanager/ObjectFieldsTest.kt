package com.example.ztemanager

import com.example.ztemanager.network.expandChannelOptions
import com.example.ztemanager.network.parseObjectFields
import com.example.ztemanager.network.parseStaticSelectOptions
import com.example.ztemanager.network.parseTransferValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the Transfer_meaning object model of the ZXHN H108N V2.5.
 * Fixtures replicate the pattern of the user's real router dump:
 * fSubmit holds hidden inputs with EMPTY value attributes, and the real
 * values arrive via two Transfer_meaning blocks — a template block with
 * empty values first, then the real instance block. Visible controls are
 * static selects OUTSIDE fSubmit.
 */
class ObjectFieldsTest {

    // Miniature of net_wlan_essid_t.gch as found in the dump.
    private val essidPage = """
        <html><head><script>
        Transfer_meaning('IF_ACTION','');
        Transfer_meaning('ESSID','');
        Transfer_meaning('ESSIDHideEnable','');
        Transfer_meaning('Enable','');
        Transfer_meaning('TxPower','');
        Transfer_meaning('Channel','');
        Transfer_meaning('IF_ACTION','');
        Transfer_meaning('ESSID','AAH');
        Transfer_meaning('ESSIDHideEnable','1');
        Transfer_meaning('Enable','1');
        Transfer_meaning('TxPower','100\x25');
        Transfer_meaning('Channel','11');
        </script></head><body>
        <form id="fSubmit" method="post" action="">
          <INPUT type='hidden' name=IF_ACTION ID=IF_ACTION value=''>
          <INPUT type='hidden' name=ESSID ID=ESSID value=''>
          <INPUT type='hidden' name=ESSIDHideEnable ID=ESSIDHideEnable value=''>
          <INPUT type='hidden' name=Enable ID=Enable value=''>
          <INPUT type='hidden' name=TxPower ID=TxPower value=''>
          <INPUT type='hidden' name=Channel ID=Channel value=''>
          <INPUT type='submit' name=Btn_Submit value='Apply'>
        </form>
        </body></html>
    """.trimIndent()

    @Test
    fun lastTransferMeaningBlockWins() {
        val obj = parseObjectFields(essidPage)
        assertEquals("AAH", obj["ESSID"])
        assertEquals("1", obj["ESSIDHideEnable"])
        assertEquals("1", obj["Enable"])
        assertEquals("11", obj["Channel"])
    }

    @Test
    fun transferValuesAreDecoded() {
        // '100\x25' in the page is the firmware's encoding of "100%".
        val obj = parseObjectFields(essidPage)
        assertEquals("100%", obj["TxPower"])
        assertEquals(
            listOf("", "IGD.LD1.WLAN1"),
            parseTransferValues(
                """Transfer_meaning('IF_VIEWID','');Transfer_meaning('IF_VIEWID','IGD\x2eLD1\x2eWLAN1');""",
                "IF_VIEWID"
            )
        )
    }

    @Test
    fun objectFieldsUseFormInputNamesInDocumentOrder() {
        val obj = parseObjectFields(essidPage)
        assertEquals(
            listOf("IF_ACTION", "ESSID", "ESSIDHideEnable", "Enable", "TxPower", "Channel"),
            obj.keys.toList()
        )
        // Submit buttons are not object fields.
        assertFalse(obj.containsKey("Btn_Submit"))
    }

    @Test
    fun objectFieldsFallBackToInputValueWithoutTransferMeaning() {
        val obj = parseObjectFields(
            """<form id="fSubmit"><input type="hidden" name="Channel" value="6"></form>"""
        )
        assertEquals("6", obj["Channel"])
    }

    @Test
    fun checkboxRulesFollowTransferValueThenCheckedState() {
        val html = """
            <script>
            Transfer_meaning('TmFlag','0');
            </script>
            <form id="fSubmit">
              <input type="checkbox" name="TmFlag" value="1">
              <input type="checkbox" name="CheckedFlag" value="1" checked>
              <input type="checkbox" name="UncheckedFlag" value="1">
            </form>
        """.trimIndent()
        val obj = parseObjectFields(html)
        // A Transfer_meaning value wins even for an unchecked checkbox.
        assertEquals("0", obj["TmFlag"])
        assertEquals("1", obj["CheckedFlag"])
        assertFalse(obj.containsKey("UncheckedFlag"))
    }

    // Miniature of net_wlan_MacFilter_t.gch: one empty MACAddress template
    // (the new-rule slot) followed by one value per existing rule.
    private val macFilterPage = """
        <html><head><script>
        Transfer_meaning('MACAddress','');
        Transfer_meaning('MACAddress','AA\x3aBB\x3aCC\x3aDD\x3aEE\x3aFF');
        Transfer_meaning('MACAddress','11:22:33:44:55:66');
        Transfer_meaning('ACLPolicy','Ban');
        </script></head><body>
        <form id="fSubmit" method="post" action="">
          <INPUT type='hidden' name=IF_ACTION ID=IF_ACTION value=''>
          <INPUT type='hidden' name=IF_INDEX ID=IF_INDEX value=''>
          <INPUT type='hidden' name=MACAddress ID=MACAddress value=''>
          <INPUT type='hidden' name=ACLPolicy ID=ACLPolicy value=''>
        </form>
        <select id="Frm_Mode" name="Frm_Mode">
          <option value="Disabled">Disabled</option>
          <option value="Ban">Ban</option>
          <option value="Allow">Allow</option>
        </select>
        </body></html>
    """.trimIndent()

    @Test
    fun transferValuesKeepDocumentOrderForMacRules() {
        // Rule order is significant: rule i is deleted with IF_INDEX=i,
        // and the empty first value is the new-rule template slot.
        assertEquals(
            listOf("", "AA:BB:CC:DD:EE:FF", "11:22:33:44:55:66"),
            parseTransferValues(macFilterPage, "MACAddress")
        )
        assertEquals(
            listOf("Ban"),
            parseTransferValues(macFilterPage, "ACLPolicy")
        )
        assertTrue(parseTransferValues(macFilterPage, "NoSuchKey").isEmpty())
    }

    @Test
    fun staticSelectOptionsComeFromOutsideTheForm() {
        assertEquals(
            listOf("Disabled", "Ban", "Allow"),
            parseStaticSelectOptions(macFilterPage, "Frm_Mode")
        )
    }

    // Miniature of net_11n_conf_t.gch static selects (outside fSubmit).
    private val nPage = """
        <html><body>
        <form id="fSubmit" method="post" action="">
          <INPUT type='hidden' name=Standard ID=Standard value=''>
        </form>
        <select id="Frm_DataRates" name="Frm_DataRates">
          <option value="b">802.11b</option>
          <option value="g">802.11g</option>
          <option value="n">802.11n</option>
          <option value="g,n">802.11g/n</option>
          <option value="b,g">802.11b/g</option>
          <option value="b,g,n">802.11b/g/n</option>
        </select>
        <select id="Frm_TxPower" name="Frm_TxPower">
          <option value="100%">100%</option>
          <option value="80%">80%</option>
          <option value="60%">60%</option>
          <option value="40%">40%</option>
          <option value="20%">20%</option>
        </select>
        <select id="Frm_BandWidth" name="Frm_BandWidth">
          <option value="20Mhz">20Mhz</option>
          <option value="40Mhz">40Mhz</option>
        </select>
        </body></html>
    """.trimIndent()

    @Test
    fun staticSelectOptionsMatchTheRealFirmwareLists() {
        assertEquals(
            listOf("b", "g", "n", "g,n", "b,g", "b,g,n"),
            parseStaticSelectOptions(nPage, "Frm_DataRates")
        )
        assertEquals(
            listOf("100%", "80%", "60%", "40%", "20%"),
            parseStaticSelectOptions(nPage, "Frm_TxPower")
        )
        assertEquals(
            listOf("20Mhz", "40Mhz"),
            parseStaticSelectOptions(nPage, "Frm_BandWidth")
        )
        // Lookup also works by name when the id differs, and misses are empty.
        assertTrue(parseStaticSelectOptions(nPage, "Frm_Channel").isEmpty())
    }

    // Miniature of net_wlan_secrity_t.gch: the PSK object is printed by
    // Transfer_meaning like everything else on this firmware.
    private val secrityPage = """
        <html><head><script>
        Transfer_meaning('PreSharedKey','');
        Transfer_meaning('KeyPassphrase','');
        Transfer_meaning('PreSharedKey','oldpassword1');
        Transfer_meaning('KeyPassphrase','oldpassword1');
        Transfer_meaning('BeaconType','WPAand11i');
        Transfer_meaning('WPAAuthMode','PSKAuthentication');
        </script></head><body>
        <form id="fSubmit" method="post" action="">
          <INPUT type='hidden' name=PreSharedKey ID=PreSharedKey value=''>
          <INPUT type='hidden' name=KeyPassphrase ID=KeyPassphrase value=''>
          <INPUT type='hidden' name=AssociatedDeviceMACAddress ID=AssociatedDeviceMACAddress value=''>
          <INPUT type='hidden' name=BeaconType ID=BeaconType value=''>
          <INPUT type='hidden' name=WPAAuthMode ID=WPAAuthMode value=''>
        </form>
        </body></html>
    """.trimIndent()

    @Test
    fun keyPassphrasePresenceIsDetectedInTheObject() {
        val obj = parseObjectFields(secrityPage)
        assertTrue(obj.containsKey("KeyPassphrase"))
        assertEquals("oldpassword1", obj["KeyPassphrase"])
        assertEquals("oldpassword1", obj["PreSharedKey"])
        assertEquals("WPAand11i", obj["BeaconType"])
        assertEquals("PSKAuthentication", obj["WPAAuthMode"])
        // Present as an input but never printed: empty string, still a key.
        assertEquals("", obj["AssociatedDeviceMACAddress"])
    }

    @Test
    fun channelOptionsExpandRangesAndFallBack() {
        assertEquals(
            listOf("Auto", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13"),
            expandChannelOptions("1-13")
        )
        assertEquals(
            listOf("Auto", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13"),
            expandChannelOptions("")
        )
        assertEquals(listOf("Auto", "6"), expandChannelOptions("6"))
        // Malformed ranges with overflowing digits must fall back, not throw.
        assertEquals(
            listOf("Auto", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13"),
            expandChannelOptions("99999999999999999999-99999999999999999999")
        )
        assertEquals(
            listOf("Auto", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13"),
            expandChannelOptions("99999999999999999999")
        )
    }
}
