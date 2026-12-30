package app.arrow

import org.junit.Assert.*
import org.junit.Test

class HealthTest {
    private fun read(p: Platform, text: String) = parseHealth(p, Output(text.trimIndent(), "", 0))
    private fun fails(p: Platform, text: String) { assertThrows(UnexpectedOutput::class.java) { read(p, text) } }

    @Test fun mac() {
        val h = read(Platform.MAC, """
            CPU usage: 26.0% user, 24.30% sys, 49.70% idle 
            memory 25769803776
            Mach Virtual Memory Statistics: (page size of 16384 bytes)
            Pages wired down:                             340659.
            Pages purgeable:                               14460.
            "Translation faults":                    15692174645.
            Anonymous pages:                              574343.
            Pages stored in compressor:                   786927.
            Pages occupied by compressor:                 352467.
            disk /dev/disk3s5     971350180 762304272 165934216    83%    /System/Volumes/Data
            boot { sec = 1797023639, usec = 502380 } Fri Dec 11 22:13:59 2026
            now 1797027239
             -InternalBattery-0 (id=23003235)	64%; discharging; 5:25 remaining present: true
        """)
        assertEquals(0.503, h.cpu!!, 1e-4); assertEquals(Usage(1_253_009L * 16384, 25_769_803_776), h.memory)
        assertEquals(Usage((971_350_180L - 165_934_216) * 1024, 971_350_180L * 1024), h.disk)
        assertEquals(Battery(64, false), h.battery); assertEquals(3600L, h.uptime)
    }
    @Test fun macCharging() = assertTrue(read(Platform.MAC, " -InternalBattery-0 (id=1)\t80%; AC attached; not charging present: true").battery!!.charging)
    @Test fun macToleratesMissingParts() {
        val h = read(Platform.MAC, "memory 8\nboot \nnow x\nnow 5\ndisk a b c 9%\ndisk /dev/a 100 40 60 40% /")
        assertEquals(40L * 1024, h.disk!!.used); assertNull(h.memory); assertNull(h.uptime); assertNull(h.battery)
    }
    @Test fun linux() {
        val h = read(Platform.LINUX, """
            before cpu  100 0 50 1000 50 0 0 0 0 0
            after cpu  120 0 55 1160 65 0 0 0 0 0
            MemTotal:       16000000 kB
            MemAvailable:   12000000 kB
            uptime 3600.25
            disk /dev/mapper/my disk 1000 300 600 34% /
            battery 57 Discharging
        """)
        assertEquals(0.125, h.cpu!!, 1e-4); assertEquals(0.25, h.memory!!.fraction, 1e-9)
        assertEquals(Usage(400 * 1024, 1000 * 1024), h.disk); assertEquals(Battery(57, false), h.battery); assertEquals(3600L, h.uptime)
    }
    @Test fun linuxIgnoresNonsense() {
        val h = read(Platform.LINUX, "before cpu 9 9\nafter cpu 1 1 1 1 1\nMemTotal: 10 kB\nMemAvailable: 99 kB\nuptime 1e300\nbattery  Discharging\ndisk /dev/a 100 40 60 40% /")
        assertNull(h.cpu); assertNull(h.memory); assertNull(h.uptime); assertNull(h.battery)
    }
    @Test fun windows() {
        val h = read(Platform.WINDOWS, "{\"cpu\":23,\"memoryTotal\":16000000,\"memoryFree\":4000000,\"uptime\":95400,\"diskTotal\":1000,\"diskFree\":250,\"battery\":80,\"batteryStatus\":2}\r\n")
        assertEquals(0.23, h.cpu!!, 1e-9); assertEquals(0.75, h.memory!!.fraction, 1e-9); assertEquals(Usage(750, 1000), h.disk)
        assertEquals(Battery(80, true), h.battery); assertEquals(95400L, h.uptime)
        assertNull(read(Platform.WINDOWS, """{"diskTotal":1000,"diskFree":250,"cpu":null}""").cpu)
    }
    @Test fun rejectsOutputWithoutReadings() {
        fails(Platform.MAC, "zsh: command not found: top"); fails(Platform.LINUX, ""); fails(Platform.MAC, "disk /dev/a 9223372036854775807 0 9223372036854775807 0% /")
        listOf("", "{}", "Zugriff verweigert", """{"cpu":"viel"}""").forEach { fails(Platform.WINDOWS, it) }
    }
}
