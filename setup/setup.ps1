#Requires -Version 5.1

<#
.SYNOPSIS
Prepares a Windows computer for Arrow and shows its pairing code.

.DESCRIPTION
It lists every change before making it, and -Undo reverses them.

Adapted from Plugged In, Copyright (c) 2026 Tim Blazic, MIT License. See THIRD_PARTY.md.

.PARAMETER Screen
Auto uses Remote Desktop where Windows has it, and TightVNC on Windows Home.

.PARAMETER User
The account to connect to. By default, the one signed in at this computer.

.PARAMETER Undo
Reverses the changes this script made.

.PARAMETER Yes
Doesn't ask questions.
#>
[CmdletBinding()]
param(
    [ValidateSet('Auto', 'Rdp', 'Vnc', 'Off')]
    [string]$Screen = 'Auto',
    [string]$User,
    [switch]$Undo,
    [switch]$Yes
)

# Arrow writes the public key of the phone here when it sends this file, so pairing needs no password.
$PhoneKey = ''

# Changing Windows needs an administrator, so this asks for one and goes on in a new window.
$me = [Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()
if (-not $me.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    $arguments = "-NoProfile -NoExit -ExecutionPolicy Bypass -File `"$PSCommandPath`" -Screen $Screen"
    if ($User) { $arguments += " -User `"$User`"" }
    if ($Undo) { $arguments += ' -Undo' }
    if ($Yes) { $arguments += ' -Yes' }
    Write-Host 'Choose Yes in the window that asks. Setup goes on in a new window.'
    Start-Process "$PSHOME\powershell.exe" -Verb RunAs -ArgumentList $arguments
    exit
}

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

# Only administrators can change these parts of the paths, and this script runs what it finds there as one.
$env:PATH = [Environment]::GetEnvironmentVariable('Path', 'Machine')
$env:PSModulePath = "$PSHOME\Modules;" + [Environment]::GetEnvironmentVariable('PSModulePath', 'Machine')

$ChangesKey = 'HKLM:\SOFTWARE\ArrowSetup'
$SshFolder = Join-Path $env:ProgramData 'ssh'
$AdminKeys = Join-Path $SshFolder 'administrators_authorized_keys'
$SshCapability = 'OpenSSH.Server~~~~0.0.1.0'
$SshPackage = 'Microsoft.OpenSSH.Preview'
$DefaultSshRule = 'OpenSSH-Server-In-TCP'
$SshRule = 'Arrow-SSH-In'
$TailscaleRanges = '100.64.0.0/10', 'fd7a:115c:a1e0::/48'
$TerminalServer = 'HKLM:\SYSTEM\CurrentControlSet\Control\Terminal Server'
$RdpListener = "$TerminalServer\WinStations\RDP-Tcp"
$VncKey = 'HKLM:\SOFTWARE\TightVNC\Server'
$VncPackage = 'GlavSoft.TightVNC'

function Confirm-Step([string]$Question) {
    if (-not $Yes -and (Read-Host "$Question [y/N]") -notin 'y', 'yes') {
        throw 'Stopped. Nothing was changed.'
    }
}

function Get-RegistryValue([string]$Path, [string]$Name) {
    $item = Get-Item -LiteralPath $Path -ErrorAction SilentlyContinue
    if ($item) { $item.GetValue($Name) }
}

# Changes are written down before they are made, so an interrupted run can still be undone.
# The registry key is writable only by administrators, unlike a new folder in ProgramData.

function Save-Change([string]$Name, $PreviousValue = 1) {
    if (-not (Test-Path $ChangesKey)) { New-Item $ChangesKey -Force | Out-Null }
    if ($null -eq (Get-RegistryValue $ChangesKey $Name)) {
        Set-ItemProperty $ChangesKey $Name $PreviousValue
    }
}

function Get-Change([string]$Name) { Get-RegistryValue $ChangesKey $Name }

function Remove-Change([string]$Name) { Remove-ItemProperty $ChangesKey $Name }

function Test-Port([int]$Port) {
    $client = New-Object Net.Sockets.TcpClient
    try { $client.Connect('127.0.0.1', $Port); $true } catch { $false } finally { $client.Dispose() }
}

function Wait-Until([scriptblock]$Condition) {
    foreach ($attempt in 1..30) {
        if (& $Condition) { return $true }
        Start-Sleep -Seconds 1
    }
    $false
}

# Tailscale

function Get-TailscaleAddress {
    $cli = Get-Command tailscale -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty Source
    if (-not $cli) { $cli = Join-Path $env:ProgramFiles 'Tailscale\tailscale.exe' }
    if (-not (Test-Path $cli)) {
        throw 'Install Tailscale and sign in, then run this again: https://tailscale.com/download'
    }

    # Tailscale can take forever to answer when nobody is signed in, so this doesn't wait for long.
    $start = New-Object Diagnostics.ProcessStartInfo $cli, 'status --json --peers=false'
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $true
    $start.StandardOutputEncoding = [Text.Encoding]::UTF8
    $process = [Diagnostics.Process]::Start($start)
    $answer = $process.StandardOutput.ReadToEndAsync()
    if (-not $answer.Wait(10000)) { $process.Kill() }
    $status = if ($answer.IsCompleted -and $answer.Result) { $answer.Result | ConvertFrom-Json }
    if (-not $status -or $status.BackendState -ne 'Running') {
        throw "Tailscale isn't connected. Open it, sign in, then run this again."
    }
    if ($status.CurrentTailnet.MagicDNSEnabled -and $status.Self.DNSName) {
        $status.Self.DNSName.TrimEnd('.')
    } else {
        $status.Self.TailscaleIPs | Where-Object { $_ -notmatch ':' } | Select-Object -First 1
    }
}

# Accounts

# An administrator may approve this script for someone else, so the current account can be the wrong one.
function Get-AccountName {
    $account = $User
    if (-not $account) { $account = (Get-CimInstance Win32_ComputerSystem).UserName }
    if (-not $account) { $account = "$env:USERDOMAIN\$env:USERNAME" }
    $account -replace "^$([regex]::Escape($env:COMPUTERNAME))\\", ''
}

function Get-ProfileFolder([string]$Account) {
    $sid = (New-Object Security.Principal.NTAccount $Account).Translate([Security.Principal.SecurityIdentifier])
    Get-RegistryValue "HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\ProfileList\$sid" 'ProfileImagePath'
}

# SSH

function Enable-Ssh {
    $service = Get-Service sshd -ErrorAction SilentlyContinue
    if (-not $service) {
        Write-Host 'Installing OpenSSH Server from Windows Update. This can take a few minutes.'
        # Noted already, yet not there: Windows Update failed last time, so don't wait for it again.
        $failedBefore = Get-Change SshInstalled
        Save-Change SshInstalled
        if (-not $failedBefore) { try { Add-WindowsCapability -Online -Name $SshCapability | Out-Null } catch {
            Write-Warning "Windows Update couldn't install it: $($_.Exception.Message)"
        } }
        if (-not (Get-Service sshd -ErrorAction SilentlyContinue)) { Install-SshPackage }
        $service = Get-Service sshd
    }

    if ($service.Status -ne 'Running') {
        Write-Host 'Turning on SSH for devices in your Tailscale network'
        Save-Change SshStartType ([string]$service.StartType)
        Set-SshRule
        Disable-DefaultSshRule
        Set-Service sshd -StartupType Automatic
        Start-Service sshd
    } elseif (Get-Change SshStartType) {
        Set-SshRule
    } else {
        Write-Host 'SSH was already on, so who can reach it stays as it is.'
    }

    if ((Get-Change SshInstalled) -eq 'winget') { Set-SftpPath $true }

    # Windows ignores this file unless only Administrators and SYSTEM can change it.
    if (-not (Test-Path $AdminKeys)) {
        New-Item $AdminKeys -ItemType File | Out-Null
        icacls $AdminKeys /inheritance:r /grant '*S-1-5-32-544:F' '*S-1-5-18:F' | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Couldn't protect $AdminKeys." }
    }
}

# Microsoft publishes the same server as an ordinary installer, for when Windows' own update files are damaged.
function Install-SshPackage {
    $winget = Get-Winget
    if (-not $winget) { throw 'Installing SSH another way needs winget. Install "App Installer" from the Microsoft Store, then run this again.' }
    Write-Host "Installing Microsoft's OpenSSH package instead"
    Set-ItemProperty $ChangesKey SshInstalled 'winget'
    & $winget install --id $SshPackage --exact --source winget --disable-interactivity --accept-package-agreements `
        --accept-source-agreements --override '/quiet /norestart ADDLOCAL=Server' | Out-Host
    $failed = $LASTEXITCODE -ne 0
    # The package starts SSH for every network. Close that first; the rule for Tailscale comes after.
    Close-PackageSshRule
    if ($failed -or -not (Get-Service sshd -ErrorAction SilentlyContinue)) { throw "Couldn't install OpenSSH Server." }
    Stop-Service sshd
}

function Close-PackageSshRule {
    Get-NetFirewallApplicationFilter -ErrorAction SilentlyContinue | Where-Object { $_.Program -like '*\OpenSSH\sshd.exe' } |
        Get-NetFirewallRule | Where-Object { $_.Name -ne $SshRule } | Disable-NetFirewallRule
    Get-NetFirewallRule -DisplayName '*OpenSSH*Server*' -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -ne $SshRule } | Disable-NetFirewallRule
}

# The package lives in a folder with a space in its name and names its file service without a folder, so SSH can't find it.
function Set-SftpPath([bool]$Full) {
    $config = Join-Path $SshFolder 'sshd_config'
    if (-not (Test-Path $config)) { return }
    $short = 'sftp-server.exe'
    $long = '"' + ("$env:ProgramFiles/OpenSSH/sftp-server.exe" -replace '\\', '/') + '"'
    $from, $to = if ($Full) { $short, $long } else { $long, $short }
    $old = [IO.File]::ReadAllText($config)
    $new = $old -replace "(?m)^(\s*Subsystem\s+sftp\s+)$([regex]::Escape($from))[ \t]*(?=\r?$)", "`${1}$to"
    if ($new -ne $old) {
        [IO.File]::WriteAllText($config, $new)
        if (Get-Service sshd -ErrorAction SilentlyContinue) { Restart-Service sshd -Force }
    }
}

# Other networks use Tailscale's addresses too, so the rule also names its network adapter. Earlier versions of
# this script left that out, so a rule that exists gets it as well.
function Set-SshRule {
    $adapter = @{}
    if (Get-NetAdapter -Name Tailscale -ErrorAction SilentlyContinue) {
        $adapter.InterfaceAlias = 'Tailscale'
    } else {
        Write-Warning 'Found no Tailscale network adapter, so SSH accepts its addresses from any network.'
    }
    $rule = Get-NetFirewallRule -Name $SshRule -ErrorAction SilentlyContinue
    if (-not $rule) {
        New-NetFirewallRule -Name $SshRule -DisplayName 'Arrow: SSH from Tailscale' -Direction Inbound `
            -Protocol TCP -LocalPort (Get-SshPort) -RemoteAddress $TailscaleRanges -Action Allow @adapter |
            Out-Null
    } elseif ($adapter.Count) {
        $rule | Set-NetFirewallRule @adapter
    }
}

# The rule Windows adds for SSH lets in the local network too.
function Disable-DefaultSshRule {
    $rule = Get-NetFirewallRule -Name $DefaultSshRule -ErrorAction SilentlyContinue
    if ($rule -and $rule.Enabled -eq 'True') {
        Save-Change DefaultSshRule
        $rule | Disable-NetFirewallRule
    }
}

function Get-SshPort {
    $config = Join-Path $SshFolder 'sshd_config'
    $line = if (Test-Path $config) { Select-String $config -Pattern '^\s*Port\s+(\d+)' | Select-Object -First 1 }
    if ($line) { [int]$line.Matches[0].Groups[1].Value } else { 22 }
}

# The app supports Ed25519 and ECDSA host keys, not RSA.
function Get-HostFingerprint {
    $files = 'ed25519', 'ecdsa' | ForEach-Object { Join-Path $SshFolder "ssh_host_${_}_key.pub" }
    if (-not (Wait-Until { $files | Where-Object { Test-Path $_ } })) {
        throw 'SSH has no Ed25519 or ECDSA host key, which the app needs.'
    }
    $sha = [Security.Cryptography.SHA256]::Create()
    foreach ($file in $files | Where-Object { Test-Path $_ }) {
        $key = [Convert]::FromBase64String((Get-Content $file -TotalCount 1).Split(' ')[1])
        'SHA256:' + [Convert]::ToBase64String($sha.ComputeHash($key)).TrimEnd('=')
    }
}

function Test-AdministratorAccount([string]$Account) {
    $sid = (New-Object Security.Principal.NTAccount $Account).Translate([Security.Principal.SecurityIdentifier])
    if ($sid -eq [Security.Principal.WindowsIdentity]::GetCurrent().User) { return $true }
    @(Get-LocalGroupMember -SID 'S-1-5-32-544' -ErrorAction SilentlyContinue | Where-Object { $_.SID -eq $sid }).Count -gt 0
}

# Windows reads the keys of administrators from one shared file, and those of others from their own folder.
function Add-PhoneKey([string]$Account) {
    if ($PhoneKey -notmatch '^ecdsa-sha2-nistp256 [A-Za-z0-9+/=]{100,200} arrow-phone$') { return }
    $file = $AdminKeys
    if (-not (Test-AdministratorAccount $Account)) {
        $folder = Join-Path (Get-ProfileFolder $Account) '.ssh'
        New-Item $folder -ItemType Directory -Force | Out-Null
        $file = Join-Path $folder 'authorized_keys'
    }
    $lines = @(if (Test-Path $file) { Get-Content $file })
    if ($lines -contains $PhoneKey) { return }
    Write-Host 'Adding the key of your phone'
    [IO.File]::WriteAllLines($file, [string[]]($lines + $PhoneKey))
}

function Remove-PhoneKey {
    $files = @($AdminKeys)
    $userFolder = Get-ProfileFolder (Get-AccountName)
    if ($userFolder) { $files += Join-Path $userFolder '.ssh\authorized_keys' }

    foreach ($file in $files | Where-Object { Test-Path $_ }) {
        $lines = @(Get-Content $file)
        $kept = @($lines | Where-Object { $_ -notmatch '^ecdsa-sha2-nistp256 \S+ arrow-' })
        if ($kept.Count -lt $lines.Count) {
            Write-Host "Removing the keys of paired phones from $file"
            [IO.File]::WriteAllLines($file, [string[]]$kept)
        }
    }
}

# Screen sharing

function Test-WindowsHome {
    (Get-RegistryValue 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion' 'EditionID') -like 'Core*'
}

# Leaves Windows Firewall closed for Remote Desktop, because the app reaches it through SSH.
function Enable-RemoteDesktop {
    if ((Get-RegistryValue $TerminalServer 'fDenyTSConnections') -ne 0) {
        Write-Host 'Turning on Remote Desktop'
        Save-Change RdpNetworkLogin ([int](Get-RegistryValue $RdpListener 'UserAuthentication'))
        Save-Change RdpEnabled
        Set-ItemProperty $RdpListener UserAuthentication 1
        Set-ItemProperty $TerminalServer fDenyTSConnections 0
        Start-Service TermService
    }
    $port = Get-RegistryValue $RdpListener 'PortNumber'
    if (-not (Wait-Until { Test-Port $port })) {
        Write-Warning "Remote Desktop isn't answering on port $port. A policy may be blocking it."
    }
    "rdp:$port"
}

# The winget on the PATH is in a folder the user can change, so this finds the one Windows protects.
function Get-Winget {
    $package = Get-AppxPackage Microsoft.DesktopAppInstaller |
        Where-Object PackageFamilyName -EQ 'Microsoft.DesktopAppInstaller_8wekyb3d8bbwe' | Select-Object -First 1
    if ($package) {
        $file = Join-Path $package.InstallLocation 'winget.exe'
        if (Test-Path $file) { $file }
    }
}

function Enable-TightVnc {
    if (-not (Get-Service tvnserver -ErrorAction SilentlyContinue)) {
        $winget = Get-Winget
        if (-not $winget) {
            Write-Warning ('Screen sharing needs winget to install TightVNC. Install "App Installer" ' +
                'from the Microsoft Store, then run this again.')
            return
        }
        Write-Host 'Installing TightVNC'
        Save-Change TightVnc

        # Settings go in first, so the server never runs without a password or open to the network.
        New-Item $VncKey -Force | Out-Null
        Set-ItemProperty $VncKey AllowLoopback 1
        Set-ItemProperty $VncKey LoopbackOnly 1
        Set-ItemProperty $VncKey AcceptHttpConnections 0
        Set-ItemProperty $VncKey UseVncAuthentication 1
        Set-ItemProperty $VncKey Password (Protect-VncPassword (New-VncPassword))

        & $winget install --id $VncPackage --exact --source winget --disable-interactivity `
            --accept-package-agreements --accept-source-agreements `
            --override '/quiet /norestart ADDLOCAL=Server SERVER_REGISTER_AS_SERVICE=1 SERVER_ADD_FIREWALL_EXCEPTION=0' |
            Out-Host
        if ($LASTEXITCODE -ne 0) { throw "Couldn't install TightVNC." }
        if ((Get-RegistryValue $VncKey 'LoopbackOnly') -ne 1) {
            Stop-Service tvnserver
            throw 'TightVNC ignored its settings, so it was stopped. Run this again with -Undo.'
        }
    }

    $port = Get-RegistryValue $VncKey 'RfbPort'
    if (-not $port) { $port = 5900 }
    if (-not (Wait-Until { Test-Port $port })) {
        Write-Warning ("TightVNC isn't answering on port $port. In its settings, allow loopback connections.")
    }
    "vnc:$port"
}

function New-VncPassword {
    $alphabet = 'abcdefghjkmnpqrstuvwxyz23456789+'
    $bytes = New-Object byte[] 8
    $random = [Security.Cryptography.RandomNumberGenerator]::Create()
    $random.GetBytes($bytes)
    -join ($bytes | ForEach-Object { $alphabet[$_ -band 31] })
}

# TightVNC stores its password encrypted with a fixed, public key. This is its file format, not protection.
function New-VncCipher {
    $des = [Security.Cryptography.DES]::Create()
    $des.Mode = 'ECB'
    $des.Padding = 'None'
    $des.Key = [byte[]](0xE8, 0x4A, 0xD6, 0x60, 0xC4, 0x72, 0x1A, 0xE0)
    $des
}

function Protect-VncPassword([string]$Password) {
    $bytes = [Text.Encoding]::ASCII.GetBytes($Password.PadRight(8, [char]0))
    , (New-VncCipher).CreateEncryptor().TransformFinalBlock($bytes, 0, 8)
}

function Get-VncPassword {
    $bytes = (New-VncCipher).CreateDecryptor().TransformFinalBlock((Get-RegistryValue $VncKey 'Password'), 0, 8)
    [Text.Encoding]::ASCII.GetString($bytes).TrimEnd([char]0)
}

# Pairing code

# Returns the MAC address only when the network card is set to wake the computer.
function Get-WakeAddress {
    $route = Get-NetRoute -DestinationPrefix '0.0.0.0/0' -ErrorAction SilentlyContinue |
        Sort-Object { $_.RouteMetric + $_.InterfaceMetric } |
        Where-Object { Get-NetAdapter -Physical -InterfaceIndex $_.InterfaceIndex -ErrorAction SilentlyContinue } |
        Select-Object -First 1
    if (-not $route) { return }
    $adapter = Get-NetAdapter -InterfaceIndex $route.InterfaceIndex
    $power = $adapter | Get-NetAdapterPowerManagement -ErrorAction SilentlyContinue
    if ($power -and $power.WakeOnMagicPacket -eq 'Enabled') { $adapter.MacAddress }
}

# The format is described in docs/pairing-code.md.
function Get-PairingCode([string]$Address, [string]$Account, [string]$ScreenMethod, [string[]]$Fingerprints) {
    $fields = @(
        'v=1'
        'name=' + [Uri]::EscapeDataString($env:COMPUTERNAME)
        'addr=' + [Uri]::EscapeDataString($Address)
        'user=' + [Uri]::EscapeDataString($Account)
        'os=windows'
    )
    $port = Get-SshPort
    if ($port -ne 22) { $fields += "port=$port" }
    if ($ScreenMethod) { $fields += "screen=$ScreenMethod" }
    $wake = Get-WakeAddress
    if ($wake) { $fields += "mac=$wake" }
    $fields += $Fingerprints | ForEach-Object { 'fp=' + [Uri]::EscapeDataString($_) }
    'arrow://pair?' + ($fields -join '&')
}

# QR code (ISO/IEC 18004): byte mode, error correction level L, versions 1 to 20.
# Windows has no QR generator, and this code should not pass through a website.

function Get-QrErrorCorrection([byte[]]$Data, [int]$Length) {
    $exp = New-Object int[] 512
    $log = New-Object int[] 256
    $value = 1
    foreach ($i in 0..254) {
        $exp[$i] = $exp[$i + 255] = $value
        $log[$value] = $i
        $value = $value -shl 1
        if ($value -gt 255) { $value = $value -bxor 0x11D }
    }

    $generator = New-Object int[] $Length
    $generator[$Length - 1] = 1
    for ($root = 0; $root -lt $Length; $root++) {
        for ($i = 0; $i -lt $Length; $i++) {
            $product = if ($generator[$i]) { $exp[$log[$generator[$i]] + $root] } else { 0 }
            $next = if ($i + 1 -lt $Length) { $generator[$i + 1] } else { 0 }
            $generator[$i] = $product -bxor $next
        }
    }

    $remainder = New-Object int[] $Length
    foreach ($byte in $Data) {
        $factor = $byte -bxor $remainder[0]
        for ($i = 0; $i -lt $Length; $i++) {
            $product = if ($factor -and $generator[$i]) { $exp[$log[$factor] + $log[$generator[$i]]] } else { 0 }
            $next = if ($i + 1 -lt $Length) { $remainder[$i + 1] } else { 0 }
            $remainder[$i] = $product -bxor $next
        }
    }
    , [byte[]]$remainder
}

function Get-QrCodeword([byte[]]$Text) {
    $eccLengths = 7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28
    $blockCounts = 1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8

    foreach ($version in 1..20) {
        $modules = (16 * $version + 128) * $version + 64
        if ($version -ge 2) {
            $alignments = [Math]::Floor($version / 7) + 2
            $modules -= (25 * $alignments - 10) * $alignments - 55
            if ($version -ge 7) { $modules -= 36 }
        }
        $total = [int][Math]::Floor($modules / 8)
        $blocks = $blockCounts[$version - 1]
        $eccLength = $eccLengths[$version - 1]
        $capacity = $total - $blocks * $eccLength
        $lengthBits = if ($version -lt 10) { 8 } else { 16 }
        if (4 + $lengthBits + 8 * $Text.Count -le 8 * $capacity) { break }
        if ($version -eq 20) { throw 'The pairing code is too long.' }
    }

    $bits = '0100' + [Convert]::ToString($Text.Count, 2).PadLeft($lengthBits, '0') +
        -join ($Text | ForEach-Object { [Convert]::ToString($_, 2).PadLeft(8, '0') })
    $bits = $bits.PadRight([Math]::Min($bits.Length + 4, 8 * $capacity), '0')
    $bits = $bits.PadRight([int][Math]::Ceiling($bits.Length / 8) * 8, '0')
    $data = New-Object byte[] $capacity
    for ($i = 0; $i -lt $capacity; $i++) {
        $data[$i] = if (8 * $i -lt $bits.Length) {
            [Convert]::ToByte($bits.Substring(8 * $i, 8), 2)
        } elseif (($i - $bits.Length / 8) % 2) { 0x11 } else { 0xEC }
    }

    $shortLength = [int][Math]::Floor($capacity / $blocks)
    $shortBlocks = $blocks - $capacity % $blocks
    $dataBlocks = @()
    $eccBlocks = @()
    $start = 0
    for ($block = 0; $block -lt $blocks; $block++) {
        $length = $shortLength + [int]($block -ge $shortBlocks)
        $part = [byte[]]$data[$start..($start + $length - 1)]
        $dataBlocks += , $part
        $eccBlocks += , (Get-QrErrorCorrection $part $eccLength)
        $start += $length
    }

    $codewords = New-Object Collections.Generic.List[byte]
    for ($i = 0; $i -le $shortLength; $i++) {
        foreach ($part in $dataBlocks) { if ($i -lt $part.Count) { $codewords.Add($part[$i]) } }
    }
    for ($i = 0; $i -lt $eccLength; $i++) {
        foreach ($part in $eccBlocks) { $codewords.Add($part[$i]) }
    }
    [pscustomobject]@{ Version = $version; Codewords = $codewords }
}

# Returns rows of squares, true for dark.
function Get-QrMatrix([string]$Text) {
    $message = Get-QrCodeword ([Text.Encoding]::UTF8.GetBytes($Text))
    $version = $message.Version
    $size = 17 + 4 * $version
    $dark = New-Object 'bool[,]' $size, $size
    $reserved = New-Object 'bool[,]' $size, $size

    function Set-Square([int]$Row, [int]$Column, [bool]$IsDark) {
        $dark[$Row, $Column] = $IsDark
        $reserved[$Row, $Column] = $true
    }

    foreach ($i in 0..($size - 1)) {
        Set-Square 6 $i ($i % 2 -eq 0)
        Set-Square $i 6 ($i % 2 -eq 0)
    }

    foreach ($center in @(3, 3), @(3, ($size - 4)), @(($size - 4), 3)) {
        foreach ($y in -4..4) {
            foreach ($x in -4..4) {
                $row = $center[0] + $y
                $column = $center[1] + $x
                if ($row -lt 0 -or $column -lt 0 -or $row -ge $size -or $column -ge $size) { continue }
                $distance = [Math]::Max([Math]::Abs($x), [Math]::Abs($y))
                Set-Square $row $column ($distance -notin 2, 4)
            }
        }
    }

    if ($version -ge 2) {
        $count = [int][Math]::Floor($version / 7) + 2
        $step = [int][Math]::Floor(($version * 8 + $count * 3 + 5) / ($count * 4 - 4)) * 2
        $positions = @(6) + @(for ($i = $count - 2; $i -ge 0; $i--) { $size - 7 - $i * $step })
        $last = $positions[-1]
        foreach ($centerRow in $positions) {
            foreach ($centerColumn in $positions) {
                if ("$centerRow,$centerColumn" -in '6,6', "6,$last", "$last,6") { continue }
                foreach ($y in -2..2) {
                    foreach ($x in -2..2) {
                        $distance = [Math]::Max([Math]::Abs($x), [Math]::Abs($y))
                        Set-Square ($centerRow + $y) ($centerColumn + $x) ($distance -ne 1)
                    }
                }
            }
        }
    }

    if ($version -ge 7) {
        $remainder = $version
        foreach ($i in 1..12) { $remainder = ($remainder -shl 1) -bxor (($remainder -shr 11) * 0x1F25) }
        $bits = ($version -shl 12) -bor $remainder
        foreach ($i in 0..17) {
            $isDark = [bool](($bits -shr $i) -band 1)
            $near = [int][Math]::Floor($i / 3)
            $far = $size - 11 + $i % 3
            Set-Square $near $far $isDark
            Set-Square $far $near $isDark
        }
    }

    # Level L with mask 0. The standard picks the best looking of eight masks, but readers accept any.
    $format = 0x77C4
    foreach ($i in 0..14) {
        $isDark = [bool](($format -shr $i) -band 1)
        $row = if ($i -lt 6) { $i } elseif ($i -lt 8) { $i + 1 } else { $size - 15 + $i }
        $column = if ($i -lt 8) { $size - 1 - $i } elseif ($i -eq 8) { 7 } else { 14 - $i }
        Set-Square $row 8 $isDark
        Set-Square 8 $column $isDark
    }
    Set-Square ($size - 8) 8 $true

    $index = 0
    $upward = $true
    for ($right = $size - 1; $right -ge 1; $right -= 2) {
        if ($right -eq 6) { $right = 5 }
        for ($i = 0; $i -lt $size; $i++) {
            $row = if ($upward) { $size - 1 - $i } else { $i }
            foreach ($column in $right, ($right - 1)) {
                if ($reserved[$row, $column]) { continue }
                $bit = 0
                if ($index -lt 8 * $message.Codewords.Count) {
                    $bit = ($message.Codewords[$index -shr 3] -shr (7 - ($index -band 7))) -band 1
                }
                $dark[$row, $column] = [bool]$bit -xor (($row + $column) % 2 -eq 0)
                $index++
            }
        }
        $upward = -not $upward
    }
    , $dark
}

function Show-QrCode([string]$Text) {
    $dark = Get-QrMatrix $Text
    $size = $dark.GetLength(0)
    $margin = 2
    $blocks = ' ', [string][char]0x2580, [string][char]0x2584, [string][char]0x2588
    for ($row = -$margin; $row -lt $size + $margin; $row += 2) {
        $line = ''
        for ($column = -$margin; $column -lt $size + $margin; $column++) {
            $index = 0
            if ($column -ge 0 -and $column -lt $size) {
                if ($row -ge 0 -and $row -lt $size -and $dark[$row, $column]) { $index += 1 }
                if ($row + 1 -ge 0 -and $row + 1 -lt $size -and $dark[($row + 1), $column]) { $index += 2 }
            }
            $line += $blocks[$index]
        }
        Write-Host $line -ForegroundColor Black -BackgroundColor White
    }
}

# Commands

function Show-PlannedChange([string]$Method, [string]$Account) {
    Write-Host 'Arrow setup changes only what is missing:'
    $ssh = Get-Service sshd -ErrorAction SilentlyContinue
    if (-not $ssh) { Write-Host "  - Installs OpenSSH Server from Windows Update, or Microsoft's own package if that fails" }
    if ($ssh -and $ssh.Status -eq 'Running') {
        Write-Host '  - SSH is already on. Who can reach it stays as it is.'
    } else {
        Write-Host '  - Starts SSH, now and with Windows'
        Write-Host "  - Adds the firewall rule $SshRule, for SSH from Tailscale only, and turns off $DefaultSshRule"
    }
    if (-not (Test-Path $AdminKeys)) { Write-Host "  - Creates $AdminKeys" }
    if ($Method -eq 'Rdp' -and (Get-RegistryValue $TerminalServer 'fDenyTSConnections') -ne 0) {
        Write-Host '  - Turns on Remote Desktop, with network level authentication'
    }
    if ($Method -eq 'Vnc' -and -not (Get-Service tvnserver -ErrorAction SilentlyContinue)) {
        Write-Host '  - Installs TightVNC, reachable only from this computer itself, with a new password'
    }
    if ($PhoneKey) { Write-Host "  - Lets the phone that sent this file log in as $Account, with its own key" }
    Write-Host "  - Notes its changes in $ChangesKey, for -Undo"
    Write-Host 'It opens no firewall port for screen sharing.'
    if (-not $PhoneKey) { Write-Host "When you pair, the app adds the public key of the phone to the keys that $Account accepts." }
}

function Invoke-Setup {
    $address = Get-TailscaleAddress
    $account = Get-AccountName

    $method = $Screen
    if ($method -eq 'Auto') { $method = if (Test-WindowsHome) { 'Vnc' } else { 'Rdp' } }

    Show-PlannedChange $method $account
    Confirm-Step 'Continue?'

    Enable-Ssh
    Add-PhoneKey $account
    $screenMethod = switch ($method) {
        'Rdp' { Enable-RemoteDesktop }
        'Vnc' { Enable-TightVnc }
    }
    if (-not $screenMethod) { Write-Warning 'Screen sharing is off. Everything else in the app still works.' }

    $fingerprints = @(Get-HostFingerprint)
    Write-Host ''
    Show-QrCode (Get-PairingCode $address $account $screenMethod $fingerprints)
    Write-Host ''
    Write-Host "Scan this with the Arrow app. If you can't see all of it, make this window taller."
    Write-Host "Address:          $address"
    Write-Host "Account:          $account"
    foreach ($fingerprint in $fingerprints) { Write-Host "Fingerprint:      $fingerprint" }
    if ($method -eq 'Vnc' -and (Get-Change TightVnc)) { Write-Host "Screen password:  $(Get-VncPassword)" }
}

function Invoke-Undo {
    Confirm-Step 'Reverse the changes setup made and remove paired phones?'
    Remove-PhoneKey

    if (-not (Test-Path $ChangesKey)) {
        Write-Host 'Setup changed nothing else on this computer.'
        return
    }

    if (Get-Change TightVnc) {
        Write-Host 'Removing TightVNC'
        if (Get-Service tvnserver -ErrorAction SilentlyContinue) {
            $winget = Get-Winget
            if (-not $winget) { throw 'Removing TightVNC needs winget. Install "App Installer" from the Microsoft Store, then run this again.' }
            & $winget uninstall --id $VncPackage --exact --silent --disable-interactivity --accept-source-agreements |
                Out-Host
            if ($LASTEXITCODE -ne 0) { throw "Couldn't remove TightVNC." }
        }
        Remove-Item (Split-Path $VncKey) -Recurse -ErrorAction SilentlyContinue
        Remove-Change TightVnc
    }

    if (Get-Change RdpEnabled) {
        Write-Host 'Turning off Remote Desktop'
        Set-ItemProperty $TerminalServer fDenyTSConnections 1
        Set-ItemProperty $RdpListener UserAuthentication (Get-Change RdpNetworkLogin)
        Remove-Change RdpEnabled
        Remove-Change RdpNetworkLogin
    }

    $startType = Get-Change SshStartType
    if ($startType) {
        Write-Host 'Turning off SSH'
        Stop-Service sshd -Force
        Set-Service sshd -StartupType $startType
        Remove-NetFirewallRule -Name $SshRule -ErrorAction SilentlyContinue
        if (Get-Change DefaultSshRule) {
            Enable-NetFirewallRule -Name $DefaultSshRule -ErrorAction SilentlyContinue
            Remove-Change DefaultSshRule
        }
        Remove-Change SshStartType
    }
    if (Get-Change SshInstalled) {
        Write-Host 'Removing OpenSSH Server'
        if ((Get-Change SshInstalled) -eq 'winget') {
            $winget = Get-Winget
            if (-not $winget) { throw 'Removing OpenSSH needs winget. Install "App Installer" from the Microsoft Store, then run this again.' }
            & $winget uninstall --id $SshPackage --exact --silent --disable-interactivity --accept-source-agreements | Out-Host
            if ($LASTEXITCODE -ne 0) { throw "Couldn't remove OpenSSH Server." }
            Set-SftpPath $false
        } else {
            Remove-WindowsCapability -Online -Name $SshCapability | Out-Null
        }
        Remove-Change SshInstalled
    }

    Remove-Item $ChangesKey
    Write-Host 'Done.'
}

if ($Undo) { Invoke-Undo } else { Invoke-Setup }
