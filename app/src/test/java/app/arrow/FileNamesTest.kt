package app.arrow

import org.junit.Assert.*
import org.junit.Test

class FileNamesTest {
    private val here = listOf("Notes.txt", "notes 2.txt", "archive", ".env")

    @Test fun `a free name is kept whatever the choice`() { for (c in Clash.entries) assertEquals("new.txt", uploadName("new.txt", here, Platform.MAC, c)) }
    @Test fun `keep both, replace, skip`() {
        assertEquals("Notes 3.txt", uploadName("Notes.txt", here, Platform.MAC, Clash.KEEP_BOTH))
        assertEquals("Notes.txt", uploadName("Notes.txt", here, Platform.MAC, Clash.REPLACE)); assertNull(uploadName("Notes.txt", here, Platform.MAC, Clash.SKIP))
    }
    @Test fun `capitals only matter on Linux`() {
        assertTrue(isTaken("NOTES.TXT", here, Platform.WINDOWS)); assertTrue(isTaken("NOTES.TXT", here, Platform.MAC)); assertFalse(isTaken("NOTES.TXT", here, Platform.LINUX))
        assertEquals("Notes 2.txt", uploadName("Notes.txt", here, Platform.LINUX, Clash.KEEP_BOTH))
    }
    @Test fun `names without an extension`() { assertEquals("archive 2", freeName("archive") { it in here }); assertEquals(".env 2", freeName(".env") { it in here }) }
    @Test fun `names from the computer can't leave the folder`() {
        for (bad in listOf("", ".", "..", "a/b", "/etc", "a\u0000b")) assertNull(bad, inside("/home", bad))
        assertEquals("/a", inside("/", "a")); assertEquals("/home/a", inside("/home", "a")); assertEquals("/", parentOf("/a"))
    }
    @Test fun `names on the phone are safe`() {
        assertFalse('/' in localName("../../x")); assertFalse(localName("..hidden").startsWith("."))
        assertEquals("photo_gpj.exe", localName("photo_\u202Egpj.exe")); assertEquals("Download", localName(" .. "))
        assertTrue(localName("é".repeat(300) + ".jpg").let { it.endsWith(".jpg") && it.toByteArray().size <= 200 })
    }
    @Test fun `typed names`() {
        assertNull(nameProblem("a:b", Platform.MAC)); assertNotNull(nameProblem("a:b", Platform.WINDOWS)); assertNotNull(nameProblem("a/b", Platform.LINUX)); assertNotNull(nameProblem("a.", Platform.WINDOWS)); assertNotNull(nameProblem("..", Platform.LINUX))
    }
    @Test fun `search results`() {
        val found = parseFound(Platform.WINDOWS, Output("dC:\\a b\r\nfC:\\a b\\c.txt\r\nnoise\r\n", "", 0))
        assertEquals(listOf("/C:/a b", "/C:/a b/c.txt"), found.map { it.path }); assertEquals(RemoteFile.Kind.FOLDER, found[0].kind)
    }
    @Test fun `tables with quotes`() = assertEquals(listOf(listOf("a", "b,\"c\""), listOf("1", "")), parseTable("a,\"b,\"\"c\"\"\"\r\n1,\n", ','))
}
