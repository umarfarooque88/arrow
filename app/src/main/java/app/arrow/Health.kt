package app.arrow

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

data class Usage(val used: Long, val total: Long) { val fraction get() = used.toDouble() / total }
data class Battery(val percent: Int, val charging: Boolean)
data class Health(
    val cpu: Double? = null, val memory: Usage? = null, val disk: Usage? = null,
    val battery: Battery? = null, val uptime: Long? = null,
) {
    val isEmpty get() = this == Health()
}

class UnexpectedOutput : Exception("The computer answered in a way Arrow doesn’t understand.")

fun healthScript(platform: Platform) = when (platform) { Platform.MAC -> MAC; Platform.LINUX -> LINUX; Platform.WINDOWS -> WINDOWS }

/** Shows whatever could be read. Fails only when nothing could. */
fun parseHealth(platform: Platform, out: Output): Health = when (platform) {
    Platform.MAC -> mac(out); Platform.LINUX -> linux(out); Platform.WINDOWS -> windows(out)
}.also { if (it.isEmpty) throw UnexpectedOutput() }

private fun usage(total: Long?, free: Long?, unit: Long): Usage? {
    if (total == null || free == null || total <= 0 || free !in 0..total || total > Long.MAX_VALUE / unit) return null
    return Usage((total - free) * unit, total * unit)
}
private fun fraction(value: Double?) = value?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)
private fun battery(percent: Double?, charging: Boolean) = percent?.takeIf { it in 0.0..100.0 }?.let { Battery(it.toInt(), charging) }
private fun uptime(seconds: Double?) = seconds?.takeIf { it >= 0 && it < 1e10 }?.toLong()

/** `df -kP`, whose device and folder names may contain spaces. */
private fun disk(line: String): Usage? {
    val words = line.trim().split(Regex(" +"))
    val percent = words.indexOfLast { it.endsWith("%") }
    return if (percent < 3) null else usage(words[percent - 3].toLongOrNull(), words[percent - 1].toLongOrNull(), 1024)
}

// `top` takes two samples because its first one covers the time since the Mac started.
private val MAC = Script(Platform.MAC, """
top -l 2 -n 0 -s 1 | grep '^CPU usage' | tail -n 1
echo "memory ${'$'}(sysctl -n hw.memsize)"
vm_stat
echo "disk ${'$'}( { df -kP /System/Volumes/Data 2>/dev/null || df -kP /; } | tail -n 1)"
echo "boot ${'$'}(sysctl -n kern.boottime)"
echo "now ${'$'}(date +%s)"
pmset -g batt | grep InternalBattery
exit 0
""")

private fun mac(out: Output): Health {
    var cpu: Double? = null; var disk: Usage? = null; var battery: Battery? = null
    var pageSize: Long? = null; var total: Long? = null; var boot: Double? = null; var now: Double? = null
    val pages = HashMap<String, Long>()
    for (line in out.lines) {
        Regex("^CPU usage: .* ([0-9.]+)% idle").find(line)?.let { cpu = it.groupValues[1].toDoubleOrNull()?.let { idle -> 1 - idle / 100 } }
        Regex("page size of ([0-9]+) bytes").find(line)?.let { pageSize = it.groupValues[1].toLongOrNull() }
        Regex("^\"?([A-Z][^:\"]+)\"?: +([0-9]+)\\.$").find(line)?.let { m -> m.groupValues[2].toLongOrNull()?.let { pages[m.groupValues[1]] = it } }
        if (line.startsWith("memory ")) total = line.drop(7).toLongOrNull()
        if (line.startsWith("disk ")) disk = disk(line.drop(5))
        Regex("^boot \\{ sec = ([0-9]+),").find(line)?.let { boot = it.groupValues[1].toDoubleOrNull() }
        if (line.startsWith("now ")) now = line.drop(4).toDoubleOrNull()
        if ("InternalBattery" in line) battery = Regex("([0-9]{1,3})%; ([^;]+)").find(line)?.let {
            battery(it.groupValues[1].toDouble(), it.groupValues[2] != "discharging")
        }
    }
    // What Activity Monitor calls used: app memory, wired and compressed.
    val anonymous = pages["Anonymous pages"]; val wired = pages["Pages wired down"]; val packed = pages["Pages occupied by compressor"]
    val memory = if (anonymous != null && wired != null && packed != null && pageSize != null) {
        val used = (anonymous - (pages["Pages purgeable"] ?: 0) + wired + packed) * pageSize!!
        total?.takeIf { it > 0 && used >= 0 }?.let { Usage(minOf(used, it), it) }
    } else null
    return Health(fraction(cpu), memory, disk, battery, uptime(boot?.let { b -> now?.minus(b) }))
}

private val LINUX = Script(Platform.LINUX, """
read -r before </proc/stat; sleep 1; read -r after </proc/stat
echo "before ${'$'}before"; echo "after ${'$'}after"
grep -E '^(MemTotal|MemAvailable):' /proc/meminfo
read -r uptime rest </proc/uptime; echo "uptime ${'$'}uptime"
echo "disk ${'$'}(df -kP / | tail -n 1)"
for supply in /sys/class/power_supply/*; do
    { read -r type <"${'$'}supply/type"; } 2>/dev/null || continue
    [ "${'$'}type" = Battery ] || continue
    scope=; { read -r scope <"${'$'}supply/scope"; } 2>/dev/null
    [ "${'$'}scope" = Device ] && continue
    level=; { read -r level <"${'$'}supply/capacity"; } 2>/dev/null
    state=; { read -r state <"${'$'}supply/status"; } 2>/dev/null
    echo "battery ${'$'}level ${'$'}state"
    break
done
exit 0
""")

private fun linux(out: Output): Health {
    // Idle and total time. The guest columns after the eighth are already part of the first two.
    fun ticks(words: List<String>): Pair<Double, Double>? {
        val t = words.drop(1).take(8).mapNotNull { it.toDoubleOrNull() }
        return if (words.firstOrNull() != "cpu" || t.size < 5) null else (t[3] + t[4]) to t.sum()
    }
    var before: Pair<Double, Double>? = null; var after: Pair<Double, Double>? = null
    var total: Long? = null; var free: Long? = null; var health = Health()
    for (line in out.lines) {
        val words = line.trim().split(Regex(" +"))
        when (words[0]) {
            "before" -> before = ticks(words.drop(1))
            "after" -> after = ticks(words.drop(1))
            "MemTotal:" -> total = words.getOrNull(1)?.toLongOrNull()
            "MemAvailable:" -> free = words.getOrNull(1)?.toLongOrNull()
            "uptime" -> health = health.copy(uptime = uptime(words.getOrNull(1)?.toDoubleOrNull()))
            "disk" -> health = health.copy(disk = disk(line.drop(5)))
            "battery" -> health = health.copy(battery = battery(words.getOrNull(1)?.toDoubleOrNull(), words.last() != "Discharging"))
        }
    }
    val (b, a) = before to after
    val cpu = if (b != null && a != null && a.second > b.second) 1 - (a.first - b.first) / (a.second - b.second) else null
    return health.copy(cpu = fraction(cpu), memory = usage(total, free, 1024))
}

// CIM classes have the same names in every language, unlike performance counters. Each value is read on its own,
// because an account without administrator rights may not see all of them.
private val WINDOWS = Script(Platform.WINDOWS, """
${'$'}ErrorActionPreference='Stop'
${'$'}r=@{}
try{${'$'}o=Get-CimInstance Win32_OperatingSystem
${'$'}r.memoryTotal=[long]${'$'}o.TotalVisibleMemorySize
${'$'}r.memoryFree=[long]${'$'}o.FreePhysicalMemory
${'$'}r.uptime=[long](${'$'}o.LocalDateTime-${'$'}o.LastBootUpTime).TotalSeconds}catch{}
try{${'$'}r.cpu=[double](Get-CimInstance Win32_PerfFormattedData_PerfOS_Processor -Filter "Name='_Total'").PercentProcessorTime
}catch{try{${'$'}r.cpu=[double](Get-CimInstance Win32_Processor|Measure-Object LoadPercentage -Average).Average}catch{}}
try{${'$'}d=Get-CimInstance Win32_LogicalDisk -Filter "DeviceID='${'$'}env:SystemDrive'"
${'$'}r.diskTotal=[long]${'$'}d.Size
${'$'}r.diskFree=[long]${'$'}d.FreeSpace}catch{}
try{${'$'}b=Get-CimInstance Win32_Battery|Select-Object -First 1
if(${'$'}b){${'$'}r.battery=[int]${'$'}b.EstimatedChargeRemaining
${'$'}r.batteryStatus=[int]${'$'}b.BatteryStatus}}catch{}
${'$'}r|ConvertTo-Json -Compress
""", seconds = 45)

@Serializable private class WindowsHealth(
    val cpu: Double? = null, val memoryTotal: Long? = null, val memoryFree: Long? = null, val uptime: Double? = null,
    val diskTotal: Long? = null, val diskFree: Long? = null, val battery: Double? = null, val batteryStatus: Int? = null,
)
private val lenient = Json { ignoreUnknownKeys = true }

private fun windows(out: Output): Health {
    val v = try { lenient.decodeFromString<WindowsHealth>(out.lines.last { it.startsWith("{") }) } catch (_: Exception) { throw UnexpectedOutput() }
    return Health(
        fraction(v.cpu?.div(100)), usage(v.memoryTotal, v.memoryFree, 1024), usage(v.diskTotal, v.diskFree, 1),
        // 1 is discharging, 4 and 5 are low and critical while discharging.
        battery(v.battery, v.batteryStatus !in listOf(1, 4, 5)), uptime(v.uptime),
    )
}
