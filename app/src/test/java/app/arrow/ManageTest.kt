package app.arrow

import org.junit.Assert.*
import org.junit.Test

class ManageTest {
    private fun out(text: String) = Output(text, "", 0)
    @Test fun `mac processes`() {
        val list = parseProcesses(Platform.MAC, out("    1 Mon Dec  1 08:00:00 2026     0.0  1000 /sbin/launchd\n  611 Mon Dec  1 08:01:02 2026    14.0 2048 /Applications/My App.app/Contents/MacOS/My App\n"))
        assertEquals(listOf(Process(611, "My App", 14.0, 2097152, "Mon Dec 1 08:01:02 2026")), list)
    }
    @Test fun `linux processes`() {
        fun stat(id: Int, name: String, parent: Int, ticks: Int) = "$id ($name) S $parent 1 1 0 -1 0 0 0 0 0 $ticks 0 0 0 20 0 1 0 555 1000 10 0"
        val text = "page 4096\nprocessors 2\nsample cpu 100 0 0 100 0 0 0 0\n${stat(2, "kthreadd", 0, 0)}\n${stat(40, "a) (b", 1, 10)}\nsample cpu 200 0 0 200 0 0 0 0\n${stat(2, "kthreadd", 0, 0)}\n${stat(3, "worker", 2, 5)}\n${stat(40, "a) (b", 1, 60)}\n"
        assertEquals(listOf(Process(40, "a) (b", 50.0, 40960, "555")), parseProcesses(Platform.LINUX, out(text)))
    }
    @Test fun `windows processes`() = assertEquals(listOf(Process(7, "x.exe", null, 5, "99")), parseProcesses(Platform.WINDOWS, out("""{"processes":[{"id":7,"name":"x.exe","start":"99","memory":5,"cpu":null}]}""")))
    @Test fun `nonsense is refused`() { for (p in Platform.entries) assertThrows(UnexpectedOutput::class.java) { parseProcesses(p, out("hello\n{broken")) } }
    @Test fun replies() {
        assertNull(readReply(out("arrow:sudo\narrow:started\narrow:done\n"), "x").problem); assertTrue(readReply(out("arrow:sudo\n"), "x").needsPassword)
        assertFalse(readReply(out("arrow:sudo\narrow:started\n"), "x").needsPassword); assertNotNull(readReply(out(""), "x").problem)
    }
    @Test fun `the password never shows in the command`() {
        val script = powerScript(Platform.MAC, PowerAction.RESTART, "hunter2".toCharArray())
        assertFalse("hunter2" in script.line); assertEquals("hunter2\n", String(script.input!!))
    }
    @Test fun `card address`() { assertEquals("3c:07:54:1a:9e:20", parseCard(out("card 3C-07-54-1A-9E-20\r\n"))); assertNull(parseCard(out("card \n"))) }
    @Test fun `every wake script fits`() { for (p in Platform.entries) assertTrue(wakeScript(p, "3c:07:54:1a:9e:20").line.length < 8000); assertTrue(processScript(Platform.WINDOWS).line.length < 8000); assertTrue(powerScript(Platform.WINDOWS, PowerAction.LOCK).line.length < 8000) }
}
