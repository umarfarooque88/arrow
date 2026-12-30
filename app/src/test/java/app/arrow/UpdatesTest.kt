package app.arrow

import org.junit.Assert.*
import org.junit.Test

class UpdatesTest {
    private fun answer(url: String, size: Long = 5) = """{"tag_name":"v0.3.0","body":" New things ","draft":false,"assets":[{"name":"notes.txt","size":1,"browser_download_url":"x"},{"name":"arrow.apk","size":$size,"browser_download_url":"$url"}]}"""

    @Test fun onlyHigherNumbersAreNewer() {
        for ((theirs, mine) in listOf("v0.2.0" to "0.1", "0.10.0" to "0.9.9", "1.0" to "0.99.99", "0.2.1" to "0.2")) assertTrue("$theirs $mine", Updates.isNewer(theirs, mine))
        for ((theirs, mine) in listOf("0.2.0" to "0.2.0", "0.2" to "0.2.0", "0.1.9" to "0.2.0", "v0.3-beta" to "0.2.0", "" to "0.2.0", "latest" to "0.2.0")) assertFalse("$theirs $mine", Updates.isNewer(theirs, mine))
    }
    @Test fun readsTheAppAndItsNotes() {
        val r = Updates.read(answer("https://github.com/umarfarooque88/arrow/releases/download/v0.3.0/arrow.apk"))!!
        assertEquals("0.3.0", r.version); assertEquals("New things", r.notes); assertEquals(5L, r.size)
    }
    @Test fun refusesFilesFromElsewhereAndHugeOnes() {
        for (url in listOf("https://example.com/arrow.apk", "http://github.com/umarfarooque88/arrow/releases/download/v0.3.0/arrow.apk", "https://github.com/someone/arrow/releases/download/v0.3.0/arrow.apk")) assertNull(url, Updates.read(answer(url)))
        assertNull(Updates.read(answer("https://github.com/umarfarooque88/arrow/releases/download/v0.3.0/arrow.apk", 1L shl 40)))
    }
    @Test fun tellsOnlyWhatChanged() {
        assertEquals(mapOf("a" to false, "b" to true), turned(mapOf("a" to true, "b" to false, "c" to true), mapOf("a" to false, "b" to true, "c" to true, "new" to true)))
    }
}
