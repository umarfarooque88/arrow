package app.arrow

import org.junit.Assert.*
import org.junit.Test

class TerminalTest {
    @Test fun aSwipeReachesProgramsThatScrollThemselves() {
        val filter = OutputFilter(); fun wheel(up: Boolean) = String(wheelKeys(filter.modes, up, 5, 7), Charsets.ISO_8859_1)
        filter.filter("\u001b[?1049h".toByteArray()); assertTrue("1049" in filter.modes); assertEquals("\u001b[A", wheel(true))
        filter.filter("\u001b[?1h".toByteArray()); assertEquals("\u001bOB", wheel(false))
        filter.filter("\u001b[?1000h".toByteArray()); assertEquals("\u001b[M`%'", wheel(true)); filter.filter("\u001b[?1002;1006h".toByteArray()); assertEquals("\u001b[<65;5;7M", wheel(false))
        filter.filter("\u001b[?1049;1000;1002;1006l".toByteArray()); assertEquals(setOf("1"), filter.modes.toSet())
    }
    private fun filtered(text: String) = String(OutputFilter().filter(text.toByteArray()))

    @Test fun `ordinary text and colours pass`() {
        for (text in listOf("héllo\r\n", "\u001b[1;34mblue\u001b[0m", "\u001b[?1049h", "\u001b(B", "\u001b]8;;https://a.b\u001b\\x"))
            assertEquals(text, filtered(text))
    }
    @Test fun `sequences that reach outside the text are dropped`() {
        for (bad in listOf("\u001b[21t", "\u001b]52;c;?\u0007", "\u001b]4;1;red\u0007", "\u001bPq~\u001b\\", "\u001b_Ga=T\u001b\\", "\u001b[?3h", "\u001b[1*y", "\u001b]0;title\u0007"))
            assertEquals(bad, "ab", filtered("a${bad}b"))
    }
    @Test fun `a sequence cut in two still passes whole`() {
        val filter = OutputFilter()
        assertEquals("", String(filter.filter("\u001b[1".toByteArray()))); assertEquals("\u001b[1mx", String(filter.filter("mx".toByteArray())))
    }
    @Test fun `pastes`() {
        assertEquals(1, linesIn("ls")); assertEquals(2, linesIn("ls\r\n")); assertEquals(3, linesIn("a\nb\nc"))
        assertEquals("a [201~b\n", safePaste("a\u001b[201~b\r\n"))
    }
    @Test fun `only web links open`() {
        assertEquals("https://example.com/a", webAddress("https://example.com/a"))
        for (bad in listOf("intent://x#Intent;end", "file:///etc/passwd", "tel:1", "https://", "https://a b", "javascript:1")) assertNull(bad, webAddress(bad))
    }
    @Test fun `plain output drops codes and finished progress`() =
        assertEquals("100%\ndone", plainOutput("\u001b[32m10%\r50%\r100%\r\n\u001b[0mdone\u0007\n"))
    @Test fun `the folder is split from the output`() {
        val script = CommandScript("cd /tmp", null, Platform.LINUX)
        val mark = Regex("folder-[0-9a-f-]+:").find(String(script.script.input!!))!!.value
        assertEquals("hi\n" to "/tmp", script.read("hi\n$mark/tmp\n")); assertEquals("cut" to null, script.read("cut"))
    }
}
