package app.arrow

import org.junit.Assert.*
import org.junit.Test

class PairingCodeTest {
    private val fp = "SHA256%3A47DEQpj8HBSa%2B%2FTImW%2B5JCeuQeRkm5NMpJWZG3hSuFU"
    private val good = "arrow://pair?v=1&name=Office%20PC&addr=office.example.ts.net&user=ana&os=windows&screen=rdp:3389&fp=$fp"
    private fun fails(text: String) { assertThrows(text, PairingCodeError::class.java) { parsePairingCode(text) } }

    @Test fun readsEveryField() {
        val c = parsePairingCode("$good&port=2222&mac=AA-BB-CC-00-11-22")
        assertEquals("Office PC", c.name); assertEquals("office.example.ts.net", c.address); assertEquals("ana", c.user)
        assertEquals(Platform.WINDOWS, c.platform); assertEquals(2222, c.port)
        assertEquals(ScreenMethod(ScreenKind.RDP, 3389), c.screen); assertEquals("aa:bb:cc:00:11:22", c.mac)
        assertEquals(setOf("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"), c.pins)
    }
    @Test fun defaultsAndSeveralFingerprints() {
        val c = parsePairingCode("arrow://pair?v=1&name=a&addr=fd7a:115c::1&user=DOM%5Cana&os=macos&fp=$fp&fp=SHA256%3A${"A".repeat(43)}")
        assertEquals(22, c.port); assertNull(c.screen); assertNull(c.mac); assertEquals(2, c.pins.size); assertEquals("DOM\\ana", c.user)
    }
    @Test fun keepsAnUnescapedPlus() = assertEquals("a+b", parsePairingCode(good.replace("ana", "a+b")).user)
    @Test fun rejectsWhatIsNotACode() = listOf("", "https://example.com", "pluggedin://pair?v=1", "arrow://other?v=1", "arrow://pair?", good + "x".repeat(2048)).forEach(::fails)
    @Test fun theWindowsSetupFileTakesThePhonesKey() {
        val setup = java.io.File("../setup/Arrow-Setup.bat").readText(); val line = "ecdsa-sha2-nistp256 AAAA arrow-phone"
        assertEquals(1, Regex("(?m)^\\\$PhoneKey = 'ecdsa-sha2-nistp256 AAAA arrow-phone'\\r?$").findAll(withPhoneKey(setup, line)).count())
    }
    @Test fun rejectsBadFields() {
        fails(good.replace("v=1", "v=2")); fails(good.replace("os=windows", "os=beos")); fails(good.replace(fp, "MD5%3Aabc"))
        fails(good.replace("&fp=$fp", "")); fails(good.replace("rdp:3389", "rdp:0")); fails(good.replace("rdp:3389", "ssh:22"))
        fails(good.replace("rdp:3389", "vnc:5900:1")); fails(good.replace("office.example.ts.net", "-oProxyCommand")); fails(good.replace("office.example.ts.net", "a%20b"))
        fails(good.replace("ana", "a%0Ab")); fails(good.replace("ana", "")); fails("$good&user=eve"); fails("$good&port=99999"); fails("$good&port=%2B22"); fails("$good&mac=12"); fails(good.replace("ana", "%zz"))
    }
}
