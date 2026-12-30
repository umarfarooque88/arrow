package app.arrow

import java.util.Base64

/** A script for the computer's own shell. [input] goes to its standard input. */
class Script(val platform: Platform, val text: String, val input: ByteArray? = null, val seconds: Int = 30) {
    // Without "InputFormat None" PowerShell reads the input too, and takes parts of it away from the script.
    /** What SSH sends. Every login shell passes these through unchanged. */
    val line: String get() = when (platform) {
        Platform.WINDOWS -> "powershell.exe -NoProfile -NonInteractive -InputFormat None -EncodedCommand " + Base64.getEncoder().encodeToString(
            ("\$ProgressPreference='SilentlyContinue';[Console]::OutputEncoding=New-Object Text.UTF8Encoding \$false\n" + text)
                .toByteArray(Charsets.UTF_16LE))
        else -> "/bin/sh -c " + shQuote(UNIX_PRELUDE + text)
    }
}

class Output(val text: String, val error: String, val status: Int?) {
    val lines get() = text.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
}

/** English output with fixed formats, and the folders system tools live in. */
private const val UNIX_PRELUDE = "PATH=/usr/bin:/bin:/usr/sbin:/sbin:/run/wrappers/bin:/run/current-system/sw/bin:\$PATH\n" +
    "LC_ALL=C TZ=UTC0\nexport PATH LC_ALL TZ\n"

fun shQuote(text: String) = "'" + text.replace("'", "'\\''") + "'"
/** PowerShell also treats the curly single quotes as quotes. */
fun psQuote(text: String) = "'" + text.replace(Regex("['\u2018\u2019\u201A\u201B]")) { it.value + it.value } + "'"

/** The label the setup scripts' undo looks for. Don't change it here alone. */
const val KEY_LABEL = "arrow-phone"

/** Compiles Arrow's sound program in the computer's memory. Its text comes as the first line, because Windows allows only short commands. */
val WINDOWS_SOUND = Script(Platform.WINDOWS, "Add-Type -TypeDefinition ([Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::In.ReadLine())))\n[ArrowSound]::Run()")

/**
 * What a Linux computer plays, as 48 kHz stereo samples. Its own sound tools can record that, so Arrow brings nothing.
 * The first works with PulseAudio and PipeWire, the second where only PipeWire's tools are there.
 */
val LINUX_SOUND = Script(Platform.LINUX, """export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/run/user/${'$'}(id -u)}"
command -v parec >/dev/null && exec parec -d @DEFAULT_MONITOR@ --raw --format=s16le --rate=48000 --channels=2 --latency-msec=20
exec pw-record -P '{ stream.capture.sink = true }' --raw --format s16 --rate 48000 --channels 2 --latency 20ms -""")

fun withPhoneKey(setup: String, line: String) = setup.replaceFirst("\$PhoneKey = ''", "\$PhoneKey = '$line'")

/** Adds this phone's public key to the ones the account accepts. Running it again changes nothing. */
fun installKeyScript(platform: Platform, keyLine: String): Script {
    val key = keyLine.split(' ').take(2).joinToString(" ")
    return Script(platform, if (platform == Platform.WINDOWS) """
${'$'}ErrorActionPreference='Stop'
${'$'}line=${psQuote(keyLine)}
${'$'}key=${psQuote(key)}
${'$'}ssh="${'$'}env:ProgramData\ssh"
${'$'}shared=[bool]((whoami.exe /groups) -match 'S-1-5-32-544\b')
if(${'$'}shared -and (Test-Path "${'$'}ssh\sshd_config")){
${'$'}shared=[bool](Select-String "${'$'}ssh\sshd_config" -Pattern '^\s*AuthorizedKeysFile\s.*administrators_authorized_keys')
}
if(${'$'}shared){
${'$'}file="${'$'}ssh\administrators_authorized_keys"
if(-not (Test-Path ${'$'}file)){
[IO.File]::Open(${'$'}file,'CreateNew').Close()
icacls.exe ${'$'}file /inheritance:r /grant '*S-1-5-32-544:F' '*S-1-5-18:F' | Out-Null
if(${'$'}LASTEXITCODE){Remove-Item ${'$'}file;exit 1}
}
}else{
${'$'}folder="${'$'}env:USERPROFILE\.ssh"
[void][IO.Directory]::CreateDirectory(${'$'}folder)
${'$'}file="${'$'}folder\authorized_keys"
}
${'$'}old=[byte[]]@()
if([IO.File]::Exists(${'$'}file)){${'$'}old=[IO.File]::ReadAllBytes(${'$'}file)}
${'$'}text=[Text.Encoding]::ASCII.GetString(${'$'}old)
if(-not [regex]::IsMatch(${'$'}text,'(?m)^'+[regex]::Escape(${'$'}key)+'(\s|${'$'})')){
${'$'}new="${'$'}line`n"
if(${'$'}old.Length -and ${'$'}old[-1] -ne 10){${'$'}new="`n${'$'}new"}
${'$'}bytes=[Text.Encoding]::ASCII.GetBytes(${'$'}new)
${'$'}stream=[IO.File]::Open(${'$'}file,'Append')
${'$'}stream.Write(${'$'}bytes,0,${'$'}bytes.Length)
${'$'}stream.Close()
}
'arrow:done'
""" else """
set -eu
umask 077
line=${shQuote(keyLine)}
key=${shQuote(key)}
folder="${'$'}HOME/.ssh"
file="${'$'}folder/authorized_keys"
[ -d "${'$'}folder" ] || mkdir "${'$'}folder"
[ -e "${'$'}file" ] || : >> "${'$'}file"
chmod u+rwx,go-w "${'$'}folder"
chmod u+rw,go-w "${'$'}file"
if ! grep -q -e "^${'$'}key " -e "^${'$'}key\${'$'}" "${'$'}file"; then
    if [ -s "${'$'}file" ] && [ -n "${'$'}(tail -c 1 "${'$'}file")" ]; then echo >> "${'$'}file"; fi
    printf '%s\n' "${'$'}line" >> "${'$'}file"
fi
if command -v restorecon >/dev/null 2>&1; then restorecon -F "${'$'}folder" "${'$'}file" >/dev/null 2>&1 || :; fi
echo arrow:done
""")
}

/** Prints "macos", "linux" or "windows" in whatever shell answers. Used only after typing an address by hand. */
const val DETECT = "uname -s || ver"
fun parsePlatform(text: String) = when {
    "Darwin" in text -> Platform.MAC
    "Linux" in text -> Platform.LINUX
    else -> Platform.WINDOWS
}
