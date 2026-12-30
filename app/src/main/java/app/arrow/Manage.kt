package app.arrow

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

/** A command the owner keeps. [computer] is `null` when it shows on every computer. */
@Serializable data class SavedCommand(val id: String = UUID.randomUUID().toString(), val name: String, val command: String, val folder: String? = null, val ask: Boolean = false, val computer: String? = null)

/** [start] tells this process apart from a later one that got the same number. [cpu] is in percent of one core. */
data class Process(val id: Int, val name: String, val cpu: Double?, val memory: Long?, val start: String)
enum class SortBy(val label: String) { CPU("Processor"), MEMORY("Memory"), NAME("Name") }
fun sorted(list: List<Process>, by: SortBy, search: String) = list.filter { it.name.contains(search.trim(), true) }.sortedWith(when (by) {
    SortBy.CPU -> compareByDescending<Process> { it.cpu ?: -1.0 }.thenByDescending { it.memory }
    SortBy.MEMORY -> compareByDescending { it.memory ?: -1 }
    SortBy.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
})

enum class PowerAction(val title: String, val note: String, val act: String, val keep: String) {
    LOCK("Lock", "Locks the screen. Apps keep running.", "Lock", "Not now"),
    SLEEP("Sleep", "Puts it to sleep.", "Sleep", "Not now"),
    RESTART("Restart", "Closes every app, then starts again.", "Restart", "Keep it on"),
    SHUT_DOWN("Shut down", "Closes every app and turns it off.", "Shut down", "Keep it on"),
}

/** What a script prints about how it went. */
private fun Output.says(what: String) = lines.any { it == "arrow:$what" }

/** `null` means it worked. */
class Reply(val problem: String?, val needsPassword: Boolean = false)
fun readReply(out: Output, name: String): Reply = when {
    out.says("done") -> Reply(null)
    out.says("gone") -> Reply("It had already stopped.")
    out.says("changed") -> Reply("Another program has that number now, so nothing was stopped.")
    out.says("denied") -> Reply("Your account isn’t allowed to do that on $name.")
    out.says("no-session") -> Reply("Nobody is logged in at the screen of $name.")
    out.says("no-password") -> Reply("$name doesn’t ask for a password after sleep, so locking it wouldn’t protect it.")
    out.says("requested") -> Reply("Arrow asked $name to lock, but it didn’t confirm it.")
    out.says("unsupported") -> Reply("$name can’t do that this way.")
    out.says("no-admin-tool") -> Reply("$name has no sudo, which this needs.")
    out.says("sudo") && !out.says("started") -> Reply(null, needsPassword = true)
    else -> Reply("$name couldn’t do that.")
}

/** Runs [body] as administrator. The password goes through standard input, where other accounts can't see it. */
private fun asAdministrator(platform: Platform, body: String, password: CharArray?): Script {
    val inner = shQuote("echo arrow:started\nexec </dev/null\n$body"); val options = if (password == null) "-n" else "-k -S -p ''"
    return Script(platform, "if [ \"\$(id -u)\" = 0 ]; then /bin/sh -c $inner\nelif command -v sudo >/dev/null 2>&1; then echo arrow:sudo; sudo $options -- /bin/sh -c $inner\nelse echo arrow:no-admin-tool\nfi\n",
        password?.let { String(it).toByteArray() + '\n'.code.toByte() })
}

fun powerScript(platform: Platform, action: PowerAction, password: CharArray? = null): Script = when (platform) {
    Platform.WINDOWS -> Script(platform, when (action) {
        PowerAction.LOCK -> WINDOWS_LOCK
        PowerAction.SLEEP -> "Add-Type -AssemblyName System.Windows.Forms\nif([Windows.Forms.Application]::SetSuspendState('Suspend',\$false,\$false)){'arrow:done'}else{'arrow:unsupported'}"
        PowerAction.RESTART -> "shutdown.exe /r /t 5;if(\$LASTEXITCODE -eq 0){'arrow:done'}else{exit 1}"
        PowerAction.SHUT_DOWN -> "shutdown.exe /s /t 5;if(\$LASTEXITCODE -eq 0){'arrow:done'}else{exit 1}"
    })
    Platform.MAC -> when (action) {
        PowerAction.LOCK -> Script(platform, "case \"\$(sysadminctl -screenLock status 2>&1)\" in\n*'delay is immediate'*) pmset displaysleepnow && echo arrow:done ;;\n*screenLock*) echo arrow:no-password ;;\n*) echo arrow:unsupported ;;\nesac\n")
        PowerAction.SLEEP -> Script(platform, "pmset sleepnow >/dev/null && echo arrow:done\n")
        PowerAction.RESTART -> asAdministrator(platform, "shutdown -r now >/dev/null && echo arrow:done\n", password)
        PowerAction.SHUT_DOWN -> asAdministrator(platform, "shutdown -h now >/dev/null && echo arrow:done\n", password)
    }
    Platform.LINUX -> {
        fun systemd(verb: String, otherwise: String) = "if [ -d /run/systemd/system ]; then systemctl --no-ask-password $verb && echo arrow:done\nelse $otherwise\nfi\n"
        when (action) {
            PowerAction.LOCK -> Script(platform, LINUX_LOCK)
            PowerAction.SLEEP -> asAdministrator(platform, systemd("suspend", "echo arrow:unsupported"), password)
            PowerAction.RESTART -> asAdministrator(platform, systemd("reboot", "shutdown -r now && echo arrow:done"), password)
            PowerAction.SHUT_DOWN -> asAdministrator(platform, systemd("poweroff", "shutdown -h now && echo arrow:done"), password)
        }
    }
}
private const val LINUX_LOCK = """
command -v loginctl >/dev/null 2>&1 || { echo arrow:unsupported; exit 0; }
found=
for session in ${'$'}(loginctl --no-legend list-sessions | awk '{print ${'$'}1}'); do
    details=${'$'}(loginctl show-session "${'$'}session" -p User -p Type)
    case "${'$'}details" in *"User=${'$'}(id -u)"*) ;; *) continue ;; esac
    case "${'$'}details" in *Type=x11*|*Type=wayland*) ;; *) continue ;; esac
    loginctl --no-ask-password lock-session "${'$'}session" || exit 1
    found="${'$'}found ${'$'}session"
done
[ -n "${'$'}found" ] || { echo arrow:no-session; exit 0; }
sleep 1
for session in ${'$'}found; do
    case "${'$'}(loginctl show-session "${'$'}session" -p LockedHint)" in LockedHint=yes) ;; *) echo arrow:requested; exit 0 ;; esac
done
echo arrow:done
"""
// An SSH login can't lock another session, but it can disconnect it, which leaves Windows at its lock screen.
private const val WINDOWS_LOCK = """
${'$'}ErrorActionPreference='Stop'
${'$'}t=Add-Type -Name W -Namespace A -PassThru -MemberDefinition '
[DllImport("wtsapi32.dll")]public static extern bool WTSDisconnectSession(IntPtr h,int s,bool w);
[DllImport("wtsapi32.dll")]static extern bool WTSQuerySessionInformationW(IntPtr h,int s,int c,out IntPtr b,out int n);
[DllImport("wtsapi32.dll")]static extern void WTSFreeMemory(IntPtr b);
public static int State(int s){IntPtr b;int n;if(!WTSQuerySessionInformationW(IntPtr.Zero,s,8,out b,out n))return -1;
int v=System.Runtime.InteropServices.Marshal.ReadInt32(b);WTSFreeMemory(b);return v;}'
${'$'}a=@(Get-Process explorer -ErrorAction SilentlyContinue|Select-Object -ExpandProperty SessionId -Unique|Where-Object{${'$'}t::State(${'$'}_) -eq 0})
if(!${'$'}a){'arrow:no-session';exit}
${'$'}a|ForEach-Object{${'$'}null=${'$'}t::WTSDisconnectSession([IntPtr]::Zero,${'$'}_,${'$'}true)}
Start-Sleep 1
if(@(${'$'}a|Where-Object{${'$'}t::State(${'$'}_) -in 0,-1}).Count){'arrow:denied'}else{'arrow:done'}
"""

// Processes

fun processScript(platform: Platform) = when (platform) { Platform.MAC -> MAC_LIST; Platform.LINUX -> LINUX_LIST; Platform.WINDOWS -> WINDOWS_LIST }
private val MAC_LIST = Script(Platform.MAC, "ps -axo pid=,lstart=,pcpu=,rss=,comm=\n")
private val LINUX_LIST = Script(Platform.LINUX, """
sample() {
    read -r cpu </proc/stat; echo "sample ${'$'}cpu"
    for folder in /proc/[0-9]*; do { read -r line <"${'$'}folder/stat"; } 2>/dev/null && printf '%s\n' "${'$'}line"; done
}
[ -r /proc/stat ] || exit 1
echo "page ${'$'}(getconf PAGESIZE 2>/dev/null || echo 4096)"
echo "processors ${'$'}(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 1)"
sample; sleep 1; sample
exit 0
""")
private val WINDOWS_LIST = Script(Platform.WINDOWS, """
${'$'}ErrorActionPreference='Stop'
${'$'}u=@{}
try{Get-CimInstance Win32_PerfFormattedData_PerfProc_Process|ForEach-Object{${'$'}u[[int]${'$'}_.IDProcess]=[double]${'$'}_.PercentProcessorTime}}catch{}
${'$'}l=@(Get-CimInstance Win32_Process|Where-Object{${'$'}_.CreationDate -and ${'$'}_.ProcessId -gt 4}|ForEach-Object{
@{id=[int]${'$'}_.ProcessId;name=[string]${'$'}_.Name;start=[string]${'$'}_.CreationDate.ToFileTimeUtc();memory=[long]${'$'}_.WorkingSetSize;cpu=${'$'}u[[int]${'$'}_.ProcessId]}})
@{processes=${'$'}l}|ConvertTo-Json -Compress -Depth 3
""", seconds = 45)

private val json = Json { ignoreUnknownKeys = true }
@Serializable private class WindowsList(val processes: List<WindowsProcess>)
@Serializable private class WindowsProcess(val id: Int, val name: String, val start: String, val memory: Long? = null, val cpu: Double? = null)

fun parseProcesses(platform: Platform, out: Output): List<Process> = when (platform) {
    Platform.MAC -> out.lines.mapNotNull { line ->
        val w = line.trim().split(Regex(" +"), 9); val id = w[0].toIntOrNull()
        if (w.size < 9 || id == null || id <= 1) null else Process(id, w[8].trim().trimEnd('/').substringAfterLast('/'), w[6].toDoubleOrNull() ?: return@mapNotNull null, w[7].toLongOrNull()?.times(1024), w.subList(1, 6).joinToString(" "))
    }.toList()
    Platform.LINUX -> linux(out)
    Platform.WINDOWS -> try { out.lines.lastOrNull { it.startsWith("{") }?.let { json.decodeFromString<WindowsList>(it).processes.map { p -> Process(p.id, p.name, p.cpu, p.memory, p.start) } }.orEmpty() } catch (_: IllegalArgumentException) { emptyList() }
}.ifEmpty { throw UnexpectedOutput() }

private fun linux(out: Output): List<Process> {
    class Stat(val id: Int, val name: String, val kernel: Boolean, val ticks: Double, val start: String, val pages: Long)
    var page = 4096L; var processors = 1.0; val totals = mutableListOf<Double>(); val samples = mutableListOf<MutableList<Stat>>()
    for (line in out.lines) when {
        line.startsWith("page ") -> page = line.drop(5).toLongOrNull() ?: page
        line.startsWith("processors ") -> processors = maxOf(1.0, line.drop(11).toDoubleOrNull() ?: 1.0)
        line.startsWith("sample ") -> { totals.add(line.split(Regex(" +")).drop(2).take(8).sumOf { it.toDoubleOrNull() ?: 0.0 }); samples.add(mutableListOf()) }
        else -> { // The name may hold spaces and brackets, so split at the last one.
            val open = line.indexOf('('); val close = line.lastIndexOf(')'); val id = line.take(maxOf(0, open)).trim().toIntOrNull(); val f = line.drop(close + 1).trim().split(Regex(" +"))
            if (id != null && open < close && f.size >= 22) samples.lastOrNull()?.add(Stat(id, line.substring(open + 1, close), id == 2 || f[1] == "2", (f[11].toDoubleOrNull() ?: 0.0) + (f[12].toDoubleOrNull() ?: 0.0), f[19], f[21].toLongOrNull() ?: 0))
        }
    }
    if (samples.size != 2) return emptyList()
    val before = samples[0].associate { (it.id to it.start) to it.ticks }; val elapsed = (totals[1] - totals[0]) / processors
    return samples[1].filter { !it.kernel && it.id > 1 }.map { s -> Process(s.id, s.name, before[s.id to s.start]?.takeIf { elapsed > 0 }?.let { maxOf(0.0, (s.ticks - it) / elapsed * 100) }, s.pages * page, s.start) }
}

/** Checks that it is still the same process before stopping it. */
fun endScript(platform: Platform, p: Process, force: Boolean): Script {
    val end = "elif kill -${if (force) "KILL" else "TERM"} ${p.id} 2>/dev/null; then echo arrow:done"
    return Script(platform, when (platform) {
        Platform.MAC -> "set -- \$(ps -o lstart= -p ${p.id})\nif [ -z \"\$*\" ]; then echo arrow:gone\nelif [ \"\$*\" != ${shQuote(p.start)} ]; then echo arrow:changed\n$end\nelif ps -p ${p.id} >/dev/null; then echo arrow:denied\nelse echo arrow:gone\nfi\n"
        Platform.LINUX -> "set -f\nstat=; { read -r stat </proc/${p.id}/stat; } 2>/dev/null\nset -- \${stat##*) }\nif [ \$# -lt 20 ]; then echo arrow:gone; exit 0; fi\nshift 19\nif [ \"\$1\" != ${shQuote(p.start)} ]; then echo arrow:changed\n$end\nelif [ -d /proc/${p.id} ]; then echo arrow:denied\nelse echo arrow:gone\nfi\n"
        Platform.WINDOWS -> "\$ErrorActionPreference='Stop'\ntry{\$p=Get-Process -Id ${p.id}}catch{'arrow:gone';exit}\ntry{\$null=\$p.Handle}catch{'arrow:denied';exit}\n\$c=Get-CimInstance Win32_Process -Filter 'ProcessId=${p.id}'\nif(!\$c){'arrow:gone';exit}\n" +
            "if([string]\$c.CreationDate.ToFileTimeUtc() -ne ${psQuote(p.start)}){'arrow:changed';exit}\ntry{\$p.Kill();'arrow:done'}catch{'arrow:denied'}\n"
    })
}

// Wake

/** Sends the magic packet from another computer on the same network. */
fun wakeScript(platform: Platform, mac: String): Script {
    val hex = mac.replace(":", ""); check(Regex("[0-9a-f]{12}").matches(hex))
    if (platform == Platform.WINDOWS) return Script(platform, """
[byte[]]${'$'}p=(,255*6)+(@(${hex.chunked(2).joinToString(",") { it.toInt(16).toString() }})*16)
${'$'}n=0
[Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()|Where-Object{${'$'}_.OperationalStatus -eq 'Up' -and ${'$'}_.NetworkInterfaceType -ne 'Loopback'}|ForEach-Object{${'$'}_.GetIPProperties().UnicastAddresses}|Where-Object{${'$'}_.Address.AddressFamily -eq 'InterNetwork'}|ForEach-Object{
try{${'$'}c=New-Object Net.Sockets.UdpClient (New-Object Net.IPEndPoint ${'$'}_.Address,0)
${'$'}c.EnableBroadcast=${'$'}true
if(${'$'}c.Send(${'$'}p,${'$'}p.Length,'255.255.255.255',9) -eq ${'$'}p.Length){${'$'}n++}
${'$'}c.Close()}catch{}}
if(${'$'}n){'arrow:done'}else{exit 1}
""")
    val addresses = if (platform == Platform.MAC) "ifconfig | sed -n 's/.*broadcast \\([0-9.]*\\).*/\\1/p'" else "ip -o -4 addr show up 2>/dev/null | sed -n 's/.* brd \\([0-9.]*\\).*/\\1/p'"
    val perl = "use IO::Socket::INET; my \$mac = pack(\"H12\", shift); my \$sent = 0; for my \$a (@ARGV) { my \$s = IO::Socket::INET->new(Proto => \"udp\", PeerAddr => \$a, PeerPort => 9, Broadcast => 1) or next; \$sent++ if \$s->send((chr(255) x 6) . (\$mac x 16)); } print \"arrow:done\\n\" if \$sent;"
    val python = "import socket, sys\npacket = b\"\\xff\" * 6 + bytes.fromhex(sys.argv[1]) * 16\nsent = 0\nfor a in sys.argv[2:]:\n    try:\n        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:\n            s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)\n            s.sendto(packet, (a, 9))\n            sent += 1\n    except OSError:\n        pass\nif sent:\n    print(\"arrow:done\")\n"
    return Script(platform, "set -- $hex 255.255.255.255 \$($addresses)\nif command -v perl >/dev/null 2>&1; then perl -e ${shQuote(perl)} \"\$@\"\nelif command -v python3 >/dev/null 2>&1; then python3 -c ${shQuote(python)} \"\$@\"\nelse echo arrow:unsupported\nfi\n")
}
/** The address of the network card this computer reaches the internet with. */
fun cardScript(platform: Platform) = Script(platform, when (platform) {
    Platform.MAC -> "ifconfig \"\$(route -n get default | awk '/interface:/{print \$2}')\" | awk '/ether/{print \"card \" \$2; exit}'\n"
    Platform.LINUX -> "echo \"card \$(cat \"/sys/class/net/\$(ip -o route show default | awk '{for(i=1;i<NF;i++) if(\$i==\"dev\"){print \$(i+1); exit}}')/address\")\"\n"
    Platform.WINDOWS -> "\$r=Get-NetRoute -DestinationPrefix 0.0.0.0/0|Sort-Object RouteMetric|Select-Object -First 1\n'card '+(Get-NetAdapter -InterfaceIndex \$r.ifIndex).MacAddress\n"
})
fun parseCard(out: Output) = out.lines.firstOrNull { it.startsWith("card ") }?.drop(5)?.trim()?.let(::parseMac)
