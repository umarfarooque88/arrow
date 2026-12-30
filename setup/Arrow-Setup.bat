<# :
@echo off
rem Double-click this file. Windows runs these lines, and they start the PowerShell script below.
setlocal
title Arrow setup
set "ARROW_SETUP=%~f0"
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -ExecutionPolicy Bypass -Command "& ([ScriptBlock]::Create([IO.File]::ReadAllText($env:ARROW_SETUP)))" %*
exit /b %errorlevel%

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
    $arguments = "-Screen $Screen"
    if ($User) { $arguments += " -User '$($User -replace "'", "''")'" }
    if ($Undo) { $arguments += ' -Undo' }
    if ($Yes) { $arguments += ' -Yes' }
    Write-Host 'Windows now asks whether this file may make changes. Choose Yes. Setup goes on in a new window.'
    try { Start-Process $env:ARROW_SETUP -Verb RunAs -ArgumentList $arguments -ErrorAction Stop; exit 0 } catch {
        Write-Host 'Setup needs that Yes, so nothing was changed. To try again, open this file once more.'
        if (-not $Yes) { Read-Host 'Press Enter to close this window' | Out-Null }
        exit 1
    }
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

# Keeps asking until Tailscale is there, so nobody has to start again after installing it or signing in.
function Wait-TailscaleAddress {
    while ($true) {
        try { return Get-TailscaleAddress } catch {
            if ($Yes) { throw }
            Write-Host "$_" -ForegroundColor Yellow
            Read-Host 'Press Enter when that is done' | Out-Null
        }
    }
}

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
        throw 'This computer needs Tailscale first. Install it from https://tailscale.com/download and sign in.'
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
        throw "Tailscale isn't connected. Open it and sign in."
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

# Small copies of the app's fonts, Manrope and IBM Plex Mono (SIL Open Font License). They are only used in this window.
$WindowFonts = @(
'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AAAAAAAAAAAAFAAAAAAAAAAA/2AAAP/Y/9j/2AAA/4j/xAAA//b/7AAAAAAAAAAAAAD/sAAAAAAAAAAA/9gAAAAAAAAAAAAAAAD/2AAA/8QAAAAAAAAAFAAA/2AAAAAAAAAAAAAAAAAAAAAAAAD/sAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/sAAAAAAAAAAA/9gAAAAAAAAAAP/EAAAAAAAA/5wAAP/Y/8QAAAAA/9gAAAAAAAAAAAAA/4gAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/5wAAAAAAAAAAAAA/9gAAP/EAAAAAP/YAAAASQAAAAD/2AAA/4gAAP+w/5wAAAAA/4j/dAAAAAAAAAAAAAD/2AAAAAAAAP/OAAAAAP/YAAD/2AAAAAAAAAAAAAAAAAAA/zgAAP/Y/9gASQAA/4gAAAAAAAAAAAAAAAAAAAAAAAD/iAAA/9j/xAAAAAD/iP/EAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/2AAAAAAAAAAAAAD/iAAAAAD/xAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/8sAAAAAAAAAAAAAAAAAAAAA/84AAAAAAAAAAAAAAAAAAAAAAAD/xP/LAAAAAAAAAAAAAAAAAAAAAAAA/+wAAAAA/4gAAP/Y/+wAAAAA/4j/xP/iAAD/2AAAAAAAAAAA/+X/sAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/2AAAAAAAAAAAAAAAAAAA/4gAAAAAAAAAAP/EAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/EAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAD/xP/EAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/EAAAAAAAAAAAAAAAAAAD/YP+w/7D/dP/f/2AAAAAAAD7/YP+6/7r/2AAAADwAAP+c/2D/xP9g/7D/xAAAAAAAAAAAAAAAAAAA/7r/sP+6AAD/sP+w/2D+6AAAAAD/YP+w/8T/dP9gAD4AAP/YAAAAAP/lAAD/xAAAAAD/ugAAAAD/9gAAAAD/iAAAAAD/2AAA/9gAAAAAAAD/sP/YAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP9gAAAAAAAAAAAAAP/l/9j/ugAA/9gAAAAA/+wAAP/YAAAAAP+6AAAAAAAAAAAAAP+wAAAAAAAAAAD/5QAAAAAAAAAAAAAAUAAAAAAAUAAAAAAAAAAAAAAAAAAA/2AAAAAAAAAAAAAA/+wAAP+6AAAAAAAAAAAAAAAAAAAAAAAA/8QAAAAAAAD/xAAA/9j/xAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/xAAAAAAAAAAAAAAAAAAA/8QAAP9gAAD/nP/YAAD/dAAAAAAAPP90/4j/dAAAAAAAeAAA/5z/iP90/2D/nAAAAAAAAAAAAAAAAAAAAAD/iAAA/zj/dP/E/5z/YP84AAAAAP90AAAAAP/Y/2AAPAAA/+IAAAAAAAAAAP/5AAD/4v+IAAAAAP/YAAAAAP+I/8QAAAAAAAAAAAAAAAAAAAAA/7AAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/9gAAP/YAAAAAAAAAAAAAP+IAAD/+QAAAAAAAAAAAAAAAAAA/3QAAAAA/9gAAAAA/4gAAAAAAAAAAAAAAAAAAAAAAAD/2AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/7AAAAAAAAAAAAAA/3QAAAAAAAAAAP/Y/+IAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAAAAAAA/9gAAAAAAAAAAP/EAAAAAAAA/8QAAAAA/9gAAAAAAAAAAAAAADwAAAAA/4gAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/5wAAAAAAAAAAAA8/9gAAP/EAAD/2AAAAAAAAAAA/9gAAAAA/8T/2P/sAAAAAAAA/5wAAAAAAAAAAP/YAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/9gAAAAAAAAAAAAAAAD/2AAAAAAAAP/Y/8QAAP+w/73/ugAAAAAAAAAAAAAAAP/EAAD/pgAAAAAAAAAAAAD/2AAA/8QAAP/EAAAAAAAAAAAAAAAA/8IAAP/sAAD/uv/YAAAAAAAAAAAAAP+6/73/xAAA/7oAAAAA/+wAAAAAAAAAAP/YAAAAAP/YAAAAAP/zAAAAAAAAAAAAAP/YAAD/2AAAAAAAAAAA/9gAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/2AAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAAAAAAAAAAAAAAA/4gAAP/Y/9gAAAAA/5z/xAAAAAD/2AAAAAAAAAAAAAD/ywAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/9gAAAAAAAAAAAAA/4gAAP+I/9j/xP90AAD/pgAA/9gAAP+m/8QAAAAAAAAAAAAA/8T/xP/E/6YAAP/YAAAAAAAAAAAAAAAAAAD/2P/Y/5wAAAAA/8T/xP+IAAAAAP+m/9j/2P90/6YAAAAAAAAAAAAAAAAAAAAAAAAAAP+cAAAAAAAAAAAAAP+cAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP+cAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/4gAAAAAAAAAAAAAAAAAAAAAAAD/2AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/9gAAAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAD/xAAAAAAAAP/EAAD/2P/EAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP+cAAAAAAAAAAAAAP/YAAD/xAAAAAAAAAAAAAAAAAAAAAAAAP/EAAAAAP/s/8QAAAAA/9gAAAAAAAAAAAAAAB4AAAAA/4gAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/84AAAAAAAAAAAAeAAAAAP/EAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP+IAAAAAAAAAFAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP+w/48AAAAAAAD/2AAAAAAAAAAAAAD/7AAAAAAAAAAAAAD/sAAAAAAAAP+wAAAAAAAAAAAAAAAAAAAAAP+wAAAAAAAAAAAAAAAAADwAAAAAAAAAAAAA/7AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/ywAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/7AAAAAAAAAAAAAAAAAAAAAD/2AAAAAAAAAAAAAAAAAAA/+wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/2AAAAAAAAP/EAAAAAP/YAAAAAAAAAAAAAAAAAAD/2AAAAAD/4gAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/2AAA/9j/xAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABQAAAAAAAAAAAAAAAA/9gAAAAAAAAAAAAAAAAAAAAA/8QAAAAAAAAAAAAAAAAAAAAAAAD/xP/YAAAAAAAAAAAAAAAAAAD/2AAAAAAAAAAA/8QAAAAAAAD/xAAA/9j/xAAAAAAAAAAAAAAAAP/vAAD/iAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/nAAAAAAAAAAAAAD/2AAA/8QAAAAA/9gAAAAAAAAAAAAAAAD/OAAA/7r/nAAAAAD/OP9gAAAAAAAAAAAAAAAAAAAAAP/E/9gAAAAA/84AAAAAAAAAAP+cAAAAAAAAAAD/EAAA/9gAAAAAAAD/OAAA/7AAAAAAAAAAAP/EAAAAAP+6/8QAAP/fAAAAAP+cAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/EAAAAAAAAAAAAAAAA/8QAAAAAAAD/xP+6AAAAAAAAAAAAAAAAAAAAAAAA/+kAAAAAAAAAAAA8AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/7AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/+kAAAAAAAAAAP/YAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAA/9gAAAAAAAAAPv/iAAAAHgAAAAAAAAAAAAAAAAB4AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA+AD4AAAAAAAAAAAAAAAAAAAAA/5wAAAA8AAAAAAAAAAAAAAAAAAAAAAAAAAD/2AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/nAAAAAAAAAAAAAD/2AAAAAAAAP90AAAAAP8QAAD/xAAAADwAAAAAAAAAAAAAAAAAAAAAAAD/YAAA/8QAAP/YAAAAAAAAAAAAAAAAAAAAAAAAAAD/xAAAAAAAAAAAAAAAAAAAAAAAAAAA/8QAAAAAAAAAAAAAAAAAAAAAAAAAAP+IAAAAAP/YAAAAAP+IAAAAAAAA/9gAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP+IAAD/4gAAAAAAAAAA//kAAP/i/4gAAAAA/9gAAAAA/4j/xAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAD/xAAAAAAAAP+cAAD/2P/EAAAAAP/YAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/EAAAAAP/s/8QAAAAA/9gAAAAAAAAAAAAAAB4AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAFAAAAAAAAAAA/2AAAP/Y/9j/2AAA/4j/xAAA//b/7AAAAAAAAAAAAAAAAAAAAAAAAAAA/9gAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/sAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/sAAA/2D/sP+w/3T/3/9gAAAAAAA+/2D/uv+6/9gAAAA8AAD/nP9g/8T/YP+w/8QAAAAAAAAAAAAAAAAAAP+6/7AAAAAAAAD/sP9gAAAAAAAAAAAAAAAAAAD/YAAAAAIADQABABIAAAAUABQAEgAWABYAEwAbAB0AFAAhACcAFwApAFIAHgBUAFcASABZAHIATAB9AH0AZgCYAJ0AZwClAKUAbQCoAKoAbgCsAKwAcQABAAEArAADAAMAAwADAAMAAwADAAUADAARABEAIQAhAAUABQAFAAUABQAAABkAAAABAAAAAAAAAAAAJwATACIAAAAAAAAAAgACAAIAAgACAAIAAgAAACUAAgAkABoADQAHAAcABwAHAAcAFgAWACAACQAJABsABAAEAAQABAAEAAQABAAGAAAADgAOAAEAEAAGAAYABgAGAAYAJgAXABgACAAIAAgACAAIAAAAHgAIAA8ADwAAAAAAAAAAAAAAAAAAAAAAAAApAC4AFAAVABAAHwABAAEAAQABAAEACgAKABIACwALAAsAIwAAAAAAAAAAAAAAAAAAAAAAAAAAAC0AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABwAHQAcAB0AHAAdAAAAAAAAAAAAAAAAAAAAKAAAAAAAKgArACwAAAAvAAEAAQCsAAQABAAEAAQABAAEAAQABAAAAB8AAgAAAAAAAAAAAAAAAAAAAAAAAgAAAAUAAAAAAAAAAAAkAAAAAAAAAAAADgACAAIAAgACAAIAAgACAAAAAAACAAAAFgAPAAcABwAHAAcABwAQABAADQAJAAkAFwAGAAYABgAGAAYABgAGAAYABQABAAEAAQAhAAEACgAKAAoACgAaABQAGwAIAAgACAAIAAgAJgAcAAgAEQARAAUAAQABAAEAAQABAAEAAQARACMALAAVABIAAAAdAAMAAwADAAMAAwALAAsAEwAMAAwADAAeAAAAAAAAAAAAAAAAAAAAAAAAAAAAKwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACUAJQAgACAAAAAAAAAAAAAAAAAAAAAAAAAAGAAZABgAGQAYABkAAAAAAAAAAAAAAAAAAAAnACIAIgAoACkAKgAAAC0AAgAIAAIACgEAAAEAMAAEAAAAEwBaAGQAagBwAHoAgACKAKQAsgCyALgAvgDEAMQAxADKANgA5gDsAAEAEwB6AHsAfAB9AH4AfwCAAIIAiwCMAI0AlgCYAJoAnACeAKQAqACsAAIAi/+wAIz/sAABAH3/2AABAH0AAAACAIL/7ACk/8QAAQB7/8cAAgB6/+IAgv/sAAYAegAAAH3/sACAADUAi/97AIz/ewCe/+UAAwCA/+UAi//YAIz/2AABAHr/EAABAJb/YAABAJb+6AABAIAANQADAHz/sAB9ABsArP9gAAMAi/5cAIz+XACo/8QAAQCk/9gAAgCO/2AAnv84AAIAqgAEAAAAwADoAAcACwAAAAAAAAAAAAAAAAAA/4//sAAAAAAAAAAAAAAAAAAAABT/xAAA/9j/EAAAAAD/sAAAAAD/2P/YAAAAAAAAAAD/iAAA/4gAAAAA/5wAAAAAAAAAAP/Y/8QAAP+IAAAAAP/OAAAAAAAAAB4AAP/EAAD/sAAAAAD/2P/EAAAAAAAAABT/YAAAAAD/uv+w/ugAAP9g/7D/xP90AD4AAQAJAH0AmACaAJwApQCoAKkAqgCsAAIABgB9AH0ABQClAKUAAQCoAKgAAgCpAKkAAwCqAKoABACsAKwABgACAAwAfQB9AAkAiwCMAAQAjQCOAAIAmQCZAAEAmwCbAAEAnQCdAAEApQClAAUApgCnAAMAqACoAAYAqQCpAAcAqgCqAAgArACsAAoAAAABAAAACgAsAC4AA0RGTFQAFGN5cmwAHmxhdG4AHgAEAAAAAP//AAAAAAAAAAAAAA==',
'AAEAAAANAIAAAwBQR1BPU0pGUQsAAFBYAAAahkdTVUIjfiSMAABq4AAAADBPUy8ybqhuVgAAAVgAAABgY21hcCZ0JDkAAATYAAABtmdhc3AAAAAQAABQUAAAAAhnbHlmvyF6WQAACCQAAEX8aGVhZChXG7cAAADcAAAANmhoZWEOggzpAAABFAAAACRobXR4eCtRHwAAAbgAAAMgbG9jYT4DLUMAAAaQAAABkm1heHAA3QCTAAABOAAAACBuYW1lKm1F5QAATiAAAAIOcG9zdP+fADIAAFAwAAAAIAABAAAABIFI+6eGul8PPPUAAwfQAAAAANu2poQAAAAA51qpI/68/gIHbwf7AAAABgACAAAAAAAAAAEAAAhU/agAAAft/rz+vAdvB9AAAAAAAAAAAAAAAAAAAADIAAEAAADIAFkADQA4AAQAAQAAAAAAAAAAAAAAAAADAAEABAS4AZAABQAABRQEsAAAAJYFFASwAAACvAAyAogAAAAAAAAAAAAAAAAAAAADAAAAAAAAAAAAAAAAU0hNSQDAACAA/whU/agAAAhUAlgAAAABAAAAAAQ4BaAAAAAgAAQFyADIBSUAKAUlACgFJQAoBSUAKAUlACgFJQAoBSUAKAdHACgE4gCMBbUAPAW1ADwFZQCMBWMAFASIAIwEiACMBIgAjASIAIwEiACMBAkAjAWmADwFiwCMAhEAoAIRAKACEf+pAhH/2wIRACUD0QAABOsAjAQbAKAGpQCMBYUAjAWFAIwFyQA8BckAPAXJADwFyQA8BckAPAXJADwFyQA8BOYAjATVAIwFyQA8BRUAjAUHAEkEtwAUBZQAjAWUAIwFlACMBZQAjAWUAIwE6QAKB4UAGwT+ABQEogAABKIAAAUOAGQEcwBQBHMAUARzAFAEcwBQBHMAUARzAFAEcwBQB1QAUATAAIsEcQBQBHEAUATBAFAEnwBQBKkAUASpAFAEqQBQBKkAUASpAFAC5QA8BMAAUATOAIsCEQCgAhEAoAIR/7cCEf/bAhEAJQIn/+wEGACLAhEAoAbkAIsEzgCLBM4AiwTDAFAEwwBQBMMAUATDAFAEwwBQBMMAMATDAFAEwACLBMAAiwTBAFADBQCMBDAAUATdAIsDTQAUBM4AeATOAHgEzgB4BM4AeATOAHgENAAoBi0AKARCABQESQAbBEkAGwRJABsEKQAoAnwAUAK6AFAEiACMBKkAUAIR/9sE4QCLBQQAjANMAHgElgBkBHgAUAS1AGQEjwBkBNsAjAQWAFAEswB4BNsAcQKhAHgDMABkAx8AUANAAGQB5v68B7cAeAftAHgH5wBQAj0AsAJFAHgCkADcApUA3AKxAPACsQDwBD8AZAQ/AGQB+wB4A48APAc/AHgDQwB4A0MAeAN4ARUDeABTA24BGANuAFMDRAEYA0QAjANIAHgDSAB4BhgAeAUoAAAEcwCgBHMAfwN0AHgB6QB4AZAAAAGQAAAEcQBQBSkAPATOAEkEdgBJBKIAAAR7AHgD6QB4BDgAeAXcAPAE6wF0BOsBGASwAHgFdADVBLAAeAVJANME4QCLBwkAeAcdAKAFLQBkBWEAcQQwAF8GtQA8BQoAjAOEADwCOQC0AjkAtAQ7APAEFQFMBBUBlgRqANUD6wDwAzAA8AAAAAIAAAADAAAAFAADAAEAAAAUAAQBogAAAAoACAACAAIALwA5AH4A////AAAAIAAwADoAoP//AAAASQAAAAAAAQAKAAAAJgCuAAAApgCPAKQAlQCqALgAugClAJgAmQCUAK0AjACeAIsAlgCNAI4AsgCwALEAkQC5AAEACQAKAAwADgATABQAFQAWABsAHAAdAB4AHwAhACgAKgArACwALQAuADMANAA1ADYAOACcAJcAnQC2AKEAwwA5AEEAQgBEAEYASwBMAE0ATgBTAFQAVQBWAFcAWQBgAGIAYwBkAGYAZwBsAG0AbgBvAHIAmgDAAJsAtACnAJAAqACrAKkArADBALwAwgC9AHMAogC1AJ8AvgDGAL8AswCEAIUAxAC3ALsAkwDHAIMAdACjAIkAiACKAJIABQACAAMABwAEAAYACAALABIADwAQABEAGgAXABgAGQANACAAJQAiACMAJwAkAK4AJgAyAC8AMAAxADcAKQBlAD0AOgA7AD8APAA+AEAAQwBKAEcASABJAFIATwBQAFEARQBYAF0AWgBbAF8AXACvAF4AawBoAGkAagBwAGEAcQAAAAAAWgB2AJsAxgDwARUBWQGXAcIB/gIxAoICuAL2Aw0DLQNTA1sDfAORA9ED6AP0BAkEIwQ8BFEEeASTBKIEvgTUBQwFRAWEBcoGDgZPBpwGqAbhBxwHXgedB+4IAAgoCFcIjAjACPAJBQkmCUcJXwl/CZUJ6QpFCqYLBgtjC90MUgzSDRANQQ2QDc0OFA5LDokOzQ7VDxQPNw+ND7sPzg/jD/0QBRAaEDYQURBdEJ8QzREcEUsRghG/EfoSMhJ2EsYTBRNLE4kTrRPvFDkUXxSOFMUVARU8FXMViBWmFcUV3xYBFicWPRaJFq8W1BcXFzAXWReRF6MX1RgOGCoYZxiwGMIZERlaGWwZnRnTGe4Z/BoMGhwaLBo3Gk4aWxpnGnkaixrYGyUbPBtaG5cbpRu1G9scARw4HG4cgBySHJ8cpxy0HL0c4B0BHQ0dGh0aHRodUR2mHfgeJh5MHmUehx6gHrQeyB7dHvsfJR81H0ofUh+4IC4grCDUIUsh0SIlIlciYyJ3IokimCKmIs0i2iL+AAAADQDIAAAFAAWgAAMABwALAA8AEwAXABsAHwAjACcAKwAvADMAAHM1IRUlNSEVJTUhFSU1IRUlNSEVJTUhFSU1IRUlNSEVJTUhFSU1IRUlNSEVJTUhFSU1IRXIBDj7yAQ4+8gEOPvIBDj7yAQ4+8gEOPvIBDj7yAQ4+8gEOPvIBDj7yAQ4+8gEOPvIBDhycpBQUHRKSnJGRnRCQnQ8PHI4OHYwMHIsLHIqKnYkJHIgIHQaGgAAAgAoAAAE/QWgAAcACwAAcwEhASMBMwETNSEVKAHUAS0B1Nn+UTb+VhoC8AWg+mAFIvreAUXExAADACgAAAT9B54AAwALAA8AAEEjEzMBASEBIwEzARM1IRUC+aSPpPygAdQBLQHU2f5RNv5WGgLwBkABXvhiBaD6YAUi+t4BRcTEAAMAKAAABP0HbAAGAA4AEgAAQQEzASMnBwEBIQEjATMBEzUhFQE0AQO0AQLIlJX+LAHUAS0B1Nn+UTb+VhoC8AZAASz+1LGx+cAFoPpgBSL63gFFxMQABAAoAAAE/QcdAAMABwAPABMAAEE1MxUhNTMVAQEhASMBMwETNSEVAvnI/aXI/foB1AEtAdTZ/lE2/lYaAvAGVcjIyMj5qwWg+mAFIvreAUXExAAAAwAoAAAE/QeeAAMACwAPAABBAzMTASMBMwEjASETITUhAiuOpI4CLtn+VTf+UdkB1AEt4f0QAvAGQAFe/qL5wAUi+t4FoPulxAAEACgAAAT9B/sADwAbACMAJwAAQSImJjU0NjYzMhYWFRQGBicyNjU0JiMiBhUUFgEBIQEjATMBEzUhFQKTQ29CQm9DRG9CQm9ELz8/Ly1BQf3CAdQBLQHU2f5RNv5WGgLwBhFCcENEbkNDbkRDcEKHQS0uQEAuLUH5aAWg+mAFIvreAUXExAAAAwAoAAAE/QeVABcAHwAjAABBIi4CIyIGFyMmNjMyHgIzMjYnMxYGAQEhASMBMwETNSEVAzQuVE5FHSIXDIgaU2suVU5FHSEZDYgbVPyIAdQBLQHU2f5RNv5WGgLwBnYoMyhBK2+ZKDMoPy5tnPmKBaD6YAUi+t4BRcTEAAMAKAAABuMFoAAGAAoAFgAAcwEhFSE3ARM1IRUDESEVIREhFSERIRUoAdQBmf6zY/5WGgLOngOY/ToCTv2yAsYFoMVH+t4BRcTE/rsFoMX+bMX+Q8UAAwCMAAAEpwWgABEAHAAmAABzESEyFhYVFAYHJxYWFRQGBiMlITI2NjU0JiYjITUhMjY2NTQmIyGMAjaJul51YwKKlGXBif5oAXhHcUE5a0j+ewFfOl03cF7+oQWgcLFid6ofMSLFg3+8acc2ZUZBaT3FL1k/VGwAAQA8/+IFZQW+AB0AAEUiJAI1NBIkMzIEFwcmJiMiBgYVBhYWMzI2NxcGBALl2P7QoaEBMNj5AUdA1CrXq5nMZwFnzZmr1yrUQP65Hr0BUt/fAVK9/NU5l6yK+KWl+IqtljnV/AAAAgA8/h4FZQW+ABQAMgAAQSImJzcWMzI2NTQmJzc3BxYWFRQGAyIkAjU0EiQzMgQXByYmIyIGBhUGFhYzMjY3FwYEAtEnQh0wKhohJE80SIUrOEF5Ptj+0KGhATDY+QFHQNQq16uZzGcBZ82Zq9cq1ED+uf4eFA+ADicXKSUQzAJ8G1pBWnMBxL0BUt/fAVK9/NU5l6yK+KWl+IqtljnV/AAAAgCMAAAFCAWgABAAIQAAcxEhMhYXFhYSFRQCBgcGBiMnMzI2Nz4CNTQmJicmJiMjjAHDFG0yqed2duepMm0U7e0iXiRuiUBCiWwkXyHtBaACBxXI/s23uP7NxxUHAscEBhWV2nt/2ZMUBwMAAwAUAAAFBgWgAAMAFAAlAABTNSEVAREhMhYXFhYSFRQCBgcGBiMnMzI2Nz4CNTQmJicmJiMjFAKU/eIBwxRtMqnndnbnqTJtFO3tIl4kbolAQolsJF8h7QJ9qKj9gwWgAgcVyP7Nt7j+zccVBwLHBAYVldp7f9mTFAcDAAEAjAAABCQFoAALAABzESEVIREhFSERIRWMA5j9OQJP/bECxwWgxf5sxf5DxQACAIwAAAQkB54AAwAPAABBIxMzAREhFSERIRUhESEVAsSkj6T9OQOY/TkCT/2xAscGQAFe+GIFoMX+bMX+Q8UAAgCMAAAEJAdsAAYAEgAAUwEzASMnBwERIRUhESEVIREhFe8BArQBA8iVlP7VA5j9OQJP/bECxwZAASz+1LGx+cAFoMX+bMX+Q8UA//8AjAAABCQHHQQGAHUAAAACAIwAAAQkB54AAwAPAABBAzMTAREhFSERIRUhESEVAh6PpI/9ygOY/TkCT/2xAscGQAFe/qL5wAWgxf5sxf5DxQABAIwAAAPhBaAACQAAcxEhFSERIRUhEYwDVf18Agz99AWg0f5q0v2ZAAABADz/4gVqBb0AJQAARSImJgI1NBIkMzIEFwcmJicmBgYHBhYWFxY2NjchNSEWFhUUAgQC2ZH0tGSqAS7F/gEvN9QsxJSZy2YBAWbNmXuxaA/+6AH2AgKa/toeZcIBFrHpAU+17NAmgZoBAYr5paX3igECX7iGqBI7CMj+xrMAAAEAjAAABP8FoAALAABzETMRIREzESMRIRGM0QLQ0tL9MAWg/ZMCbfpgAm79kgABAKAAAAFxBaAAAwAAcxEzEaDRBaD6YAACAKAAAAHtB54AAwAHAABBIxMzAREzEQFepI+k/rPRBkABXvhiBaD6YAAC/6kAAAJjB2wABgAKAABDATMBIycHExEzEVcBA7QBA8iVlS/RBkABLP7UsbH5wAWg+mAAA//bAAACNgcdAAMABwALAABBNTMVITUzFQMRMxEBbsj9pcgD0QZVyMjIyPmrBaD6YAACACUAAAFxB54AAwAHAABTAzMTAxEzEbOOpI630QZAAV7+ovnABaD6YAABAAD/4wMwBaAAFgAARSImJzcWFjMyNjc2NjURMxEUBgYHBgYBnp7XKc8Oc0cvZhkRBtQBExs5uh2ojjFDXzA2JF0+A9P8LUBkWC9jXAABAIwAAATrBaAACgAAcxEzEQEhAQEhARGM0QJbAQT9gwKs/vT9fgWg/WACoP1B/R8CsP1QAAABAKAAAAP9BaAABQAAcxEzESEVoNECjAWg+yXFAAABAIwAAAYZBaAADAAAcxEzAQEzESMRASMBEYy9AgoCB7/G/i9f/i4FoPvFBDv6YQPZ/CYD2vwmAAEAjAAABPkFoAAJAABzETMBETMRIwERjNQCxdTU/TsFoPvSBC76YAQv+9EAAgCMAAAE+QdjABcAIQAAQSIuAiMiBhcjJjYzMh4CMzI2JzMWBgERMwERMxEjAREDey1VTkQeIhYMiBtUay5UTkUdIRkNiBtU/KXUAsXU1P07BkQoMyhBK2+ZKDMoPy5tnPm8BaD70gQu+mAEL/vRAAIAPP/iBY0FvgAPAB8AAEUiJAI1NBIkMzIEEhUUAgQnFjY2NTQmJicmBgYHBhYWAuXY/tChoQEw2NcBMaCg/s/XmctmZsuZmctmAQFmzR69AVLf3wFSvb3+rt/f/q69xwKL+aWl94oBAor6paX3igADADz/4gWNB54AAwATACMAAEEjEzMDIiQCNTQSJDMyBBIVFAIEJxY2NjU0JiYnJgYGBwYWFgNDpI+k7dj+0KGhATDY1wExoKD+z9eZy2Zmy5mZy2YBAWbNBkABXvhEvQFS398BUr29/q7f3/6uvccCi/mlpfeKAQKK+qWl94oAAAMAPP/iBY0HbAAGABYAJgAAQQEzASMnBxMiJAI1NBIkMzIEEhUUAgQnFjY2NTQmJicmBgYHBhYWAYUBA7QBA8iVlZjY/tChoQEw2NcBMaCg/s/XmctmZsuZmctmAQFmzQZAASz+1LGx+aK9AVLf3wFSvb3+rt/f/q69xwKL+aWl94oBAor6paX3igAABAA8/+IFjQcdAAMABwAXACcAAEE1MxUhNTMVEyIkAjU0EiQzMgQSFRQCBCcWNjY1NCYmJyYGBgcGFhYDSsj9pchm2P7QoaEBMNjXATGgoP7P15nLZmbLmZnLZgEBZs0GVcjIyMj5jb0BUt/fAVK9vf6u39/+rr3HAov5paX3igECivqlpfeKAAMAPP/iBY0HngADABMAIwAAQQMzEwMiJAI1NBIkMzIEEhUUAgQnFjY2NTQmJicmBgYHBhYWAoOPpI9C2P7QoaEBMNjXATGgoP7P15nLZmbLmZnLZgEBZs0GQAFe/qL5or0BUt/fAVK9vf6u39/+rr3HAov5paX3igECivqlpfeKAAADADz/4gWgBb4ACwAbACsAAFcnNzcBNzcXBwcBBwUiJAI1NBIkMzIEEhUUAgQnFjY2NTQmJicmBgYHBhYW15WsHgM2D7qVyxf8yRIBcNj+0KGhATDY1wExoKD+z9eZy2Zmy5mZy2YBAWbNGoW/HAONFs+F4hL8cBm0vQFS398BUr29/q7f3/6uvccCi/mlpfeKAQKK+qWl94r//wA8/+IFjQdjBCYAIQAAAAcAxQC9AAAAAgCMAAAEqgWgABIAIwAAcxEhMhYXHgIVFAYGBwYGIyERESEyNjc+AjU0JiYnJiYjIYwCRhU+HHihUFCheBw/FP6LAW0UMRZATiIiTkAWMRT+kwWgAwUTfsB0dcB+EwQE/fsCywQFD1FqNTVpUQ8GBAAAAgCMAAAEmgWgABQAIwAAcxEzESEyFxYWFxYWFxYGBwYGIyERESEyNjc2NicmJicmJiMhjNQBZ0xJPWwmNDkBATgvPsFt/pkBZjRrJRsgAgEjIiJjMv6aBaD+/RgUSjM8mU9NlDxQX/78Ack1LyNULDJdIyUwAAMAPP/iBY0FvgADABMAIwAARQE3AQUiJAI1NBIkMzIEEhUUAgQnFjY2NTQmJicmBgYHBhYWBPX+boYBkP1s2P7QoaEBMNjXATGgoP7P15nLZmbLmZnLZgEBZs0dAZCG/nCHvQFS398BUr29/q7f3/6uvccCi/mlpfeKAQKK+qWl94oAAAMAjAAABMUFoAAPABMAJAAAcxEhMhYXHgIVFAYHByERIQE3AQEhMjY3PgI1NCYmJyYmIyGMAkYVPhx4oVCwsFX+aAJ5/uTTATj8mAFtFDEWQE4iIk5AFjEU/pMFoAMFE37AdKz5Hwr9+wJKNv2AAssEBQ9RajU1aVEPBgQAAAEASf/iBL4FvQA2AABFIiYmJzcWFjMyNjY1NC4CJyUuAzU0NjYzHgIXBy4CJyYGBhUUFhYXBR4DFRQOAgKWm/mhGNoh0oxXklkbL0Mo/o82cF06ieqRkueZHeAPYo5TUIVPRmczAQoyf3dOWJnIHmvHiSGEkzdnSCc8LSEMbRAzU3tYhblfAmS7hSZRdT8BAjRePTxKKw5LDi9Ui2ltpW84AAEAFAAABKMFoAAHAABhESE1IRUhEQHz/iEEj/4hBNvFxfslAAEAjP/iBQgFoAAXAABFIiQmNRE3ERQeAjMyPgI1ETMRFAYEAsqp/v2S1D5ogUNEgWg91JL+/R6L+6oDjQH8fVyMXjAxXoxbA4P8cqn8iwAAAgCM/+IFCAeeAAMAGwAAQSMTMwMiJCY1ETcRFB4CMzI+AjURMxEUBgQDE6SPpNip/v2S1D5ogUNEgWg91JL+/QZAAV74RIv7qgONAfx9XIxeMDFejFsDg/xyqfyLAAIAjP/iBQgHbAAGAB4AAEEBMwEjJwcTIiQmNRE3ERQeAjMyPgI1ETMRFAYEAWsBArQBA8iVlJep/v2S1D5ogUNEgWg91JL+/QZAASz+1LGx+aKL+6oDjQH8fVyMXjAxXoxbA4P8cqn8iwADAIz/4gUIBx0AAwAHAB8AAEE1MxUhNTMVEyIkJjURNxEUHgIzMj4CNREzERQGBAMvyP2myGWp/v2S1D5ogUNEgWg91JL+/QZVyMjIyPmNi/uqA40B/H1cjF4wMV6MWwOD/HKp/IsAAAIAjP/iBQgHngADABsAAEEDMxMDIiQmNRE3ERQeAjMyPgI1ETMRFAYEAouPpI9lqf79ktQ+aIFDRIFoPdSS/v0GQAFe/qL5oov7qgONAfx9XIxeMDFejFsDg/xyqfyLAAEACgAABN8FoAAGAABhATMBATMBAd7+LNkBjwGU2f4sBaD7MwTN+mAAAAEAGwAAB2oFoAAMAABhATMBATcBATMBIwEBAb3+XtsBLwEv3AEvAS/c/l3Q/sv+ywWg+78EQAH7vwRB+mAENfvLAAEAFAAABOoFoAALAABzAQEhAQEhAQEhAQEUAev+IgEAAV8BXQEB/iIB6v8A/pb+lQLZAsf96gIW/Tn9JwIn/dkAAAEAAAAABKIFoAAIAABhEQEzAQEzAREB5/4Z9AFdAV30/hkCUwNN/aMCXfyz/a0AAAIAAAAABKIHngADAAwAAEEjEzMBEQEzAQEzARECmaSPpP6//hn0AV0BXfT+GQZAAV74YgJTA039owJd/LP9rQABAGQAAASqBaAACQAAczUBITUhFQEhFWQC3/1JBB79JQLOIQS6xSL7SMYAAAIAUP/iA/sEVgAjADcAAEUiJiY1NDY2Nz4CNwc2JiMiBgcnNjYzMhYXFhYVESM1FwYGJzI2Njc2NjUXDgIHDgIVFBYWAb14olM6clNItsljTAJvh1WOHMMo4buR1zIaDLkkQ89yWYBODBEFRGOigzMrQycqVh5Zk1hSfFcbFSAcDip/e09bPIukY2s1dkT9Z/cgfHmrP2I1MHgkGQ8YFxAPKjwrKkcqAAMAUP/iA/sGNgADACcAOwAAQSMTMwEiJiY1NDY2Nz4CNwc2JiMiBgcnNjYzMhYXFhYVESM1FwYGJzI2Njc2NjUXDgIHDgIVFBYWApykjqT+k3iiUzpyU0i2yWNMAm+HVY4cwyjhu5HXMhoMuSRDz3JZgE4MEQVEY6KDMytDJypWBNgBXvmsWZNYUnxXGxUgHA4qf3tPWzyLpGNrNXZE/Wf3IHx5qz9iNTB4JBkPGBcQDyo8KypHKgADAFD/4gP7BgQABgAqAD4AAFMBMwEjJwcTIiYmNTQ2Njc+AjcHNiYjIgYHJzY2MzIWFxYWFREjNRcGBicyNjY3NjY1Fw4CBw4CFRQWFusBArQBA8iVlAp4olM6clNItsljTAJvh1WOHMMo4buR1zIaDLkkQ89yWYBODBEFRGOigzMrQycqVgTYASz+1LGx+wpZk1hSfFcbFSAcDip/e09bPIukY2s1dkT9Z/cgfHmrP2I1MHgkGQ8YFxAPKjwrKkcqAAQAUP/iA/sFtQADAAcAKwA/AABBNTMVITUzFQMiJiY1NDY2Nz4CNwc2JiMiBgcnNjYzMhYXFhYVESM1FwYGJzI2Njc2NjUXDgIHDgIVFBYWArPI/aXIK3iiUzpyU0i2yWNMAm+HVY4cwyjhu5HXMhoMuSRDz3JZgE4MEQVEY6KDMytDJypWBO3IyMjI+vVZk1hSfFcbFSAcDip/e09bPIukY2s1dkT9Z/cgfHmrP2I1MHgkGQ8YFxAPKjwrKkcqAAMAUP/iA/sGNgADACcAOwAAQQMzEwMiJiY1NDY2Nz4CNwc2JiMiBgcnNjYzMhYXFhYVESM1FwYGJzI2Njc2NjUXDgIHDgIVFBYWAfWOpI7ceKJTOnJTSLbJY0wCb4dVjhzDKOG7kdcyGgy5JEPPclmATgwRBURjooMzK0MnKlYE2AFe/qL7ClmTWFJ8VxsVIBwOKn97T1s8i6RjazV2RP1n9yB8eas/YjUweCQZDxgXEA8qPCsqRyoAAAQAUP/iA/sGkwAPABsAPwBTAABBIiYmNTQ2NjMyFhYVFAYGJzI2NTQmIyIGFRQWAyImJjU0NjY3PgI3BzYmIyIGByc2NjMyFhcWFhURIzUXBgYnMjY2NzY2NRcOAgcOAhUUFhYCR0NvQ0NvQ0RvQkJvRC5AQC4tQUFdeKJTOnJTSLbJY0wCb4dVjhzDKOG7kdcyGgy5JEPPclmATgwRBURjooMzK0MnKlYEqUJwQ0RuQ0NuRENwQodBLS5AQC4tQfqyWZNYUnxXGxUgHA4qf3tPWzyLpGNrNXZE/Wf3IHx5qz9iNTB4JBkPGBcQDyo8KypHKgADAFD/4gP7BfsAFwA7AE8AAEEiLgIjIgYXIyY2MzIeAjMyNiczFgYBIiYmNTQ2Njc+AjcHNiYjIgYHJzY2MzIWFxYWFREjNRcGBicyNjY3NjY1Fw4CBw4CFRQWFgL5LlRORR0jFgyIG1RrLlVORB4gGg6IHFT+WHiiUzpyU0i2yWNMAm+HVY4cwyjhu5HXMhoMuSRDz3JZgE4MEQVEY6KDMytDJypWBNwoMyhBK2+ZKDMoPy5tnPsGWZNYUnxXGxUgHA4qf3tPWzyLpGNrNXZE/Wf3IHx5qz9iNTB4JBkPGBcQDyo8KypHKgAEAFD/4gcLBFYAHwAwAFIAVgAARSImJjU0EjYzMhYSByM1JiYjIgYGFRQWMzI2NxcOAiUyNjc+AicXBQ4DFRQWFyImNTQ+AzclBzYmJiMiBgcnPgIzMhYXFhYVAw4CATUhFQUyneV8euGao9lmCsYCd5pogDuTkFiKJ8Emiq/8T2OcIhMTBAFD/vMqbmdEaEK0xUVwhIEzARgsCjZyUFePHsAfgLhyrNMmDwdlMI6uAZsC2B6R/aOtAQWRoP7kuUysxGOucKrLVlZBYYhHqV5AJlhVISQSAw8nSTxJVamyj1h3SSgSBBYnaoQ/Tlg7WIdNkIA0YiH+YmR3NAH/qKgAAwCL/+IEcAWgAA8AFQAlAABFIiYCNTQSNjMyFhIVFAIGJREzESMRJTI2NjU0JiYjIgYGFRQWFgKHm9Jsa9GZmN14d9v9bdIYASVkg0FBhmhifz08gh6XAQKiogEClZX+/6Oi/v2WHgWg/Wn8959mrWtqrGZgrHBwrGIAAAEAUP/iBDEEVgAcAABFIiYCJzYSNjMyFhcHJiYjIgYGBxYWMzI2NxcGBgJapuh7AQF+6qSx+yjQH41bZ4RAAQGXlGV9IdQ19B6UAQKkpwEBkrCZPFtlYahsp85dVzKeqQAAAgBQ/h4EMQRWABQAMQAAQSImJzcWMzI2NTQmJzc3BxYWFRQGAyImAic2EjYzMhYXByYmIyIGBgcWFjMyNjcXBgYCMydDHTArGiEjTzRIhSs4QXgrpuh7AQF+6qSx+yjQH41bZ4RAAQGXlGV9IdQ19P4eFA+ADicXKSUQzAJ8G1pBWnMBxJQBAqSnAQGSsJk8W2VhqGynzl1XMp6pAAADAFD/4gQ1BaAADwAfACUAAEUiJgI1NBI2MzIWEhUUAgYnMjY2NTQmJiMiBgYVFBYWBREjETMRAjmX23d43ZiZ0Wts0n5ngjw9f2JohkFBgwGJGNIelgEDoqMBAZWV/v6iov7+l71irHBwrGBmrGprrWafAwkCl/pgAAMAUP/hBE8GHQAaACYAKgAARQYmJic+AjMyFhcuAic3FhYXFhYSFRQGBicyNjU0JgcmBhUUFhMnARcCUZvmfwEBgOaaU5dKD4bPfCCg9089SB985pyQm56NkpydtXkBOXgeAYbxn6DxhTQ6brNwCaUGgHVUy/7yuaXzhL25oqG4AQG3o6S2A6VqAXBpAAACAFD/4gRhBFYAHQAhAABFIiYmNTQSNjMyFhIHIzUmJiMiBhUUFjMyNjcXBgQBNSEVAmuh84eF7p6l6HMM0QKLjp2enpVijyjNP/8A/eIDAx6N/aexAQSOmf7mwky8tMa7ssNZU0GRnwH/o6MAAAMAUP/iBGEGNgADACEAJQAAQSMTMwMiJiY1NBI2MzIWEgcjNSYmIyIGFRQWMzI2NxcGBAE1IRUCyKSPpOyh84eF7p6l6HMM0QKLjp2enpVijyjNP/8A/eIDAwTYAV75rI39p7EBBI6Z/ubCTLy0xruyw1lTQZGfAf+jowADAFD/4gRhBgQABgAkACgAAEEBMwEjJwcTIiYmNTQSNjMyFhIHIzUmJiMiBhUUFjMyNjcXBgQBNSEVAQEBA7QBA8iVlaKh84eF7p6l6HMM0QKLjp2enpVijyjNP/8A/eIDAwTYASz+1LGx+wqN/aexAQSOmf7mwky8tMa7ssNZU0GRnwH/o6P//wBQ/+IEYQW1BAYAdgAAAAMAUP/iBGEGNgADACEAJQAAQQMzEwMiJiY1NBI2MzIWEgcjNSYmIyIGFRQWMzI2NxcGBAE1IRUCFY+kj06h84eF7p6l6HMM0QKLjp2enpVijyjNP/8A/eIDAwTYAV7+ovsKjf2nsQEEjpn+5sJMvLTGu7LDWVNBkZ8B/6OjAAIAPAAAAtEFvgAQABQAAHMRNDY2Nz4CMzMVIyIGFREBNSEV7wYdIiliYSmIfkpJ/nwClQReKV1bJi0mBqxJQ/t6A5CoqAADAFD+AgQ0BFYAFwAnADcAAEEiJiYnNxYWMzI2NicRMxEzERQGBw4CAyImAjU0EjYzMhYSFRQCBicyNjY1NCYmIyIGBhUUFhYCSVejhizBI4JIWX5BARm5BggXgceOl9t3eN2YmdFrbNJ+Z4I8PX9iaIZBQYP+AjZpTWJFQD9+XQEuAyX7qytOJ22ORgHglgEDoqMBAZWV/v6iov7+l71irHBwrGBmrGprrWYAAgCLAAAEVgWgABcAHQAAYRE0LgIjIg4CFSc0NjYzMh4DFREhETMRMxEDghU7a1Y4ZEsrgm7OknCYXzIS/DW7GQITP4VyRiVShmAxk+F+SHWKhDL9qAWg/Pf9aQACAKAAAAFxBbQAAwAHAABTNTMVAxEzEaDR0dEE6cvL+xcEOPvIAAIAoAAAAe0GNgADAAcAAEEjEzMBETMRAV6kj6T+s9EE2AFe+coEOPvIAAL/twAAAnAGBAAGAAoAAEMBMwEjJwcTETMRSQECtAEDyJWUIdEE2AEs/tSxsfsoBDj7yP///9sAAAI2BbUEBgB3AAAAAgAlAAABcQY2AAMABwAAUwMzEwMRMxGzjqSOt9EE2AFe/qL7KAQ4+8gAAv/s/iABlQW0AAsADwAAQzUzMjY1ETMRFAYjEzUzFRQ3U03SkYdG0v4gxlBTBK/6/ISQBsnLywABAIsAAARABaAACgAAcxMzEQEhAQEhARGLAdQBqAEK/kAB7v7k/jwFoPyQAgj95P3kAgj9+AABAKAAAAFxBb4AAwAAcxEzEaDRBb76QgADAIsAAAZsBFMAEQAXACkAAGETNCYjIgYGFScmNjYzMhYVAyERMxEzESETNCYjIgYVJzQ2NjMyFhYVAwWaAXhiPGM9ZQJlrmyvwAH6ILoYAbYBd2RjeWRmrm5zolUBAqF1gzdtUjNyrF/Srv0tBDj+yP0AAp12hohuQGqmYGGuc/0vAAACAIsAAARWBFUAFwAdAABhETQuAiMiDgIVJzQ2NjMyHgMVESERMxEzEQOCFTtrVjhkSyuCbs6ScJhfMhL8NbsZAhM/hXJGJVKGYDGT4X5IdYqEMv2oBDj+yP0AAAMAiwAABFYF+wAXAC8ANQAAQSIuAiMiBhcjJjYzMh4CMzI2JzMWBhMRNC4CIyIOAhUnNDY2MzIeAxURIREzETMRAwktVU5EHiIWDIgbVGsuVE5FHSEZDYgbVA0VO2tWOGRLK4JuzpJwmF8yEvw1uxkE3CgzKEErb5koMyg/Lm2c+yQCEz+FckYlUoZgMZPhfkh1ioQy/agEOP7I/QAAAgBQ/+IEcwRWAA8AHAAARSImAjU0EjYzMhYSFRQCBicyNjU0JiMiBgYVFBYCYaLugYTun6LugoPuoZuZm5lpiEKcHpIBAaipAQGPkv8Ap6n+/5HF0aWpy1+nbqrMAAMAUP/iBHMGNgADABMAIAAAQSMTMwMiJgI1NBI2MzIWEhUUAgYnMjY1NCYjIgYGFRQWArSkj6Tiou6BhO6fou6Cg+6hm5mbmWmIQpwE2AFe+aySAQGoqQEBj5L/AKep/v+RxdGlqctfp26qzAAAAwBQ/+IEcwYEAAYAFgAjAABBATMBIycHEyImAjU0EjYzMhYSFRQCBicyNjU0JiMiBgYVFBYBAwECtAEDyJWUlqLugYTun6LugoPuoZuZm5lpiEKcBNgBLP7UsbH7CpIBAaipAQGPkv8Ap6n+/5HF0aWpy1+nbqrMAAAEAFD/4gRzBbUAAwAHABcAJAAAQTUzFSE1MxUTIiYCNTQSNjMyFhIVFAIGJzI2NTQmIyIGBhUUFgLHyP2myGSi7oGE7p+i7oKD7qGbmZuZaYhCnATtyMjIyPr1kgEBqKkBAY+S/wCnqf7/kcXRparKX6duqswAAwBQ/+IEcwY2AAMAEwAgAABBAzMTAyImAjU0EjYzMhYSFRQCBicyNjU0JiMiBgYVFBYCBI6kjkei7oGE7p+i7oKD7qGbmZuZaYhCnATYAV7+ovsKkgEBqKkBAY+S/wCnqf7/kcXRpanLX6duqswAAAMAMP/iBJMEVgALABsAKAAAVyc3NwE3NxcHBwEHFyImAjU0EjYzMhYSFRQCBicyNjU0JiMiBgYVFBa8jLA+AjcWnIyqM/3VKf+i7oGE7p+i7oKD7qGbmZuZaYhCnBSMsCICNTKbjacZ/dVCsJIBAaipAQGPkv8Ap6n+/5HF0aWpy1+nbqrMAAADAFD/4gRzBfsAFwAnADQAAEEiLgIjIgYXIyY2MzIeAjMyNiczFgYBIiYCNTQSNjMyFhIVFAIGJzI2NTQmIyIGBhUUFgMDLVVORB4iFgyIG1RrLlRORR0hGQ2IG1T+8qLugYTun6LugoPuoZuZm5lpiEKcBNwoMyhBK2+ZKDMoPy5tnPsGkgEBqKkBAY+S/wCnqf7/kcXRpanLX6duqswAAwCL/iAEcARWAA8AFQAlAABFIiYCNTQSNjMyFhIVFAIGAREzETMRATI2NjU0JiYjIgYGFRQWFgKHm9Jsa9GZmN14d9v9bboYAQ1kg0FBhmhifz08gh6XAQKiogEClZX+/6Oi/v2W/j4GGPz3/PECf2ata2qsZmCscHCsYgAABACL/iAEcAWgAAMAEwAZACkAAFMRMxEBIiYCNTQSNjMyFhIVFAIGAREzETMRATI2NjU0JiYjIgYGFRQWFozTASib0mxr0ZmY3Xh32/1tuhgBDWSDQUGGaGJ/PTyCA0UCW/2l/J2XAQKiogEClZX+/6Oi/v2W/j4GGPz3/PECf2ata2qsZmCscHCsYgADAFD+IAQ1BFYADwAfACUAAEUiJgI1NBI2MzIWEhUUAgYnMjY2NTQmJiMiBgYVFBYWAREzETMRAjmX23d43ZiZ0Wts0n5ngjw9f2JohkFBgwFxGLoelgEDoqMBAZWV/v6iov7+l71irHBwrGBmrGprrWb9gQMPAwn56AAAAQCMAAAC0wRBABQAAHMRMxEnNjY3PgIXFSYGBw4CFRGMuhoUQCopZWoxNYE2MzsaBDj++iI0VxweIQcJxA4MIyFec0D93wAAAQBQ/+MD3wRWACsAAEUiJic3FhYzMjY1NCYmJy4CNTQ2NjMyFhYXByYmJyYGFRQWFhceAhUUBgIpxfgc1hSRbGJvJ3x/i6NFaL1/fMJ4DNYLfGNfdi2Cf4igRekdrp4hVGFQRikzLiIkU29PYpJQTo9gJ05aBARHPiQyLiAjVXVToLYAAQCL/+MEZQW+ADMAAEUiJic1FhYzMjY1NCYnNT4CNTQmIyIGBwYGFREjETQ2Nz4CMzIWFhUUBgceAxUUBgKbO1cmIU0we5W9mEFjOIBdP2kbDQvVCQseeqVfe8VyRUYyXUkr6x0NEM0MEHx5fXwBuQYyWkFhbDU9HVEs/BMEJSxJIVpzNmS0d1mSKw9BYHxKz/EAAAIAFP/sAvYFZAAQABQAAGEGJiYnJiY1ETMRFBYXFhY3ATUhFQL2ZsSaJyMF0gMTJJ1q/R4C4hQGRktDi1gDu/xPQWAhPhEPAt+oqAACAHj/4wRCBDgAFwAdAABFIi4DNREzERQeAjMyPgI1FxQGBjcRIxEzEQIjcJhfMhLUFTtrVjhkSyuCbs7TGdMdSHWKhDICWP3tP4VyRiVShmAxk+F+HQE4AwD7yAAAAwB4/+MEQgY2AAMAGwAhAABBIxMzASIuAzURMxEUHgIzMj4CNRcUBgY3ESMRMxECpqSPpP7ucJhfMhLUFTtrVjhkSyuCbs7TGdME2AFe+a1IdYqEMgJY/e0/hXJGJVKGYDGT4X4dATgDAPvIAAADAHj/4wRCBgQABgAeACQAAFMBMwEjJwcTIi4DNREzERQeAjMyPgI1FxQGBjcRIxEzEf0BA7QBA8iVlV5wmF8yEtQVO2tWOGRLK4JuztMZ0wTYASz+1LGx+wtIdYqEMgJY/e0/hXJGJVKGYDGT4X4dATgDAPvIAAAEAHj/4wRCBbUAAwAHAB8AJQAAQTUzFSE1MxUTIi4DNREzERQeAjMyPgI1FxQGBjcRIxEzEQLCyP2lyCxwmF8yEtQVO2tWOGRLK4JuztMZ0wTtyMjIyPr2SHWKhDICWP3tP4VyRiVShmAxk+F+HQE4AwD7yAAAAwB4/+MEQgY2AAMAGwAhAABBAzMTAyIuAzURMxEUHgIzMj4CNRcUBgY3ESMRMxECEo6kjpNwmF8yEtQVO2tWOGRLK4JuztMZ0wTYAV7+ovsLSHWKhDICWP3tP4VyRiVShmAxk+F+HQE4AwD7yAABACgAAAQMBDgABgAAYQEzAQEzAQGw/njTAR8BH9P+eAQ4/M4DMvvIAAABACgAAAYFBDkADAAAYQEXExMzExMzASMDAwFy/rbP4uS05OLO/rao/P0EOQH9GwLl/RsC5fvIAw788gABABQAAAQuBDgACwAAcwEBMwEBMwEBIwEBFAGU/nX4AQ0BCvj+dQGV+f7t/usCIgIW/o0Bc/3q/d4Bf/6BAAEAG/4gBDkEOAAJAABBExcBMwEjATMBAR7RA/4p2gFgQAFQ1P2s/iACOagEh/yBA3/56AACABv+IAQ5BjYAAwANAABBIxMzARMXATMBIwEzAQJ/pI+k/hDRA/4p2gFgQAFQ1P2sBNgBXvfqAjmoBIf8gQN/+egAAAMAG/4gBDkFtQADAAcAEQAAQTUzFSE1MxUDExcBMwEjATMBApbI/aXIrdED/inaAWBAAVDU/awE7cjIyMj5MwI5qASH/IEDf/noAAABACgAAAPZBDgACQAAczUBITUhFQEhFSgCZf3TA3n9nAJGIQNcuyL8pbsAAAIAUAIcAiwEVgAgADAAAEEiJjU0Njc2NjcHNiYjIgYHJzY2MzIWFxYWFREjNRcGBicyNjc2NjUXBgYHBgYVFBYBBVhdO0AxkVQrAjI/JEQNbxRyX0htGw4GaRAlYDE9RggKAyZTYCAgIiwCHGFCO1EWEBUNIT05IiojRFMvNR07JP61dRU6NWA+HBc9EQsODwsMIRoeJwAAAgBQAhwCagRWAAsAFwAAQSImNTQ2MzIWFRQGJzI2NTQmIyIGFRQWAV16k5V4epOUekhHR0hIREYCHKB+fp6gfH+fcWBNTl1fTU9dAAMAjAAABCQHHQADAAcAEwAAQTUzFSE1MxUBESEVIREhFSERIRUCssj9pcj+pQOY/TkCT/2xAscGVcjIyMj5qwWgxf5sxf5DxQAABABQ/+IEYQW1AAMABwAlACkAAEE1MxUhNTMVEyImJjU0EjYzMhYSByM1JiYjIgYVFBYzMjY3FwYEATUhFQLGyP2lyHCh84eF7p6l6HMM0QKLjp2enpVijyjNP/8A/eIDAwTtyMjIyPr1jf2nsQEEjpn+5sJMvLTGu7LDWVNBkZ8B/6OjAAAD/9sAAAI2BbUAAwAHAAsAAEE1MxUhNTMVAxEzEQFuyP2lyAPRBO3IyMjI+xMEOPvIAAEAi/4gBFUEOAAZAABTETMRFB4CMzI+AjURMxEjNQYGIyImJxGL1BU6a1Y5Y0wr07o7tnRMeSz+IAYY/e0/hXJGJVKGYAIy+8iFT1MsKf3oAAACAIz/4gR4Bb4AEQAjAABFIiYmNRE0NjYzMhYWFREUBgYnMjY2NRE0JiYjIgYGFREUFhYCgpPigYHik5PigYHik1CDTk6DUFCDTk6DHoHikwHwk+KBgeKT/hCT4oHITYNRAgxQg01Ng1D99FGDTQAAAQB4AAACXAWgAAYAAGERBTUlMxEBh/7xAQ/VBLql6aL6YAAAAQBkAAEEMgW+AB4AAHc3ATY2NTQmJiMiBgYXIzQ2NjMyFhYVFAYGBwEnIRVkAQJzTDdEeE5QfUYB1n/ej4jYfTRoTv4cFwLlAboCMkN6PU17SEt8SIzTd3vWiWOKdkX+UDzHAAEAUP/lBAAFoAAiAABFIiYmJzcWFjc+AjU0JiMiBgcnARchNSEVAScyFhYVFAYGAh9rvIkfyh2QWE94RJV4IkcfYgH8Fv1EA2L+WgKIyG2B2RtRlmY4XWMBAUh7UHicFBClAcE8x8f+akR5z4CK1noAAAEAZAAABFEFoAAOAABhNSE1ATMBIREzETMVIxUC7v12AdTv/iwBm9SPj/vGA9/8IQGG/nrG+wAAAQBk/+IEKwWgACYAAEUiJiYnNx4CMzI2NjU0JiYjIgYHJxMhFSE3Ayc2NjMyFhYVFAYGAjdvv4gdyRFTcDxPgUtNgU1YeiK2LAMJ/WJVIyk5nk6G03qK5B5boWk2QF4zTIBNT4BLRi5AAvXFT/3JNTk8fNWHhtuCAAACAIz/4gRpBb0AIAAwAABFIiYmNRE0NjYzMhYXByYmIyIGBhURJzY2MzIWFhUUBgYnMjY2NTQmJiMiBgYVFBYWAnuM4IOD6ZhyyEmZKXtGWohNKT64aYbTeYfhhk6ATEuATk6BTEyAHoXolAHLne6EVlWPNT9Vik/++C5RXn3WhofbgclMgE5OgExMgE5NgE0AAAEAUAAAA7IFoAAGAABzASE1IRUB1wH6/X8DYv4HBNnHx/snAAMAeP/iBDsFvgAdACkANQAARSImJjU0NjcHJiY1NDY2MzIWFhUUBgcnFhYVFAYGJzI2NTQmIyIGFRQWEzI2NTQmIyIGFRQWAlmN2Xt0cwRcY3LJgoLIcl5hA3J2fNqMdJCPdXWPkHRje3tjY3x8HnHKhXzOO0g5q2p7tGJitHtqqjpGOM98hcpxx396eoGBenp/ArxjZWVlZWVlYwAAAgBx/+IETwW9ACAAMAAAQTIWFhURFAYGIyImJzcWFjMyNjY1ERcGBiMiJiY1NDY2FyIGBhUUFhYzMjY2NTQmJgJgi+CEg+mYcshKmil8RVmJTCo+uGmH0nqI4IdOgUxMgE5OgExLgAW9heiV/jae7YRWVY81QFaKTwEILlFefNaHh9qCykuATk6BTEyBTk2ATAABAHgCHAGxBaAABgAAQREHNTczEQEhqamQAhwC6mecZfx8AAABAGQCHALMBbQAHQAAUzcBNjY1NCYjIgYGFyM0NjYzMhYWFRQGBgcBJyEVZAEBhC4kWUYwTCoBkVCNXFaITyJEMv7YEQHRAhx8AV0pSSNHXi1LK1mFSk2HVz9XSiz+9y2FAAEAUAIHAqcFoAAgAABBIiYnNxYWMzY2NTQmIyIGBycBFyE1IRUFJzIWFhUUBgYBdWWjHYkRVzRHW1pIFSsSQgFAEf5CAiX++QNXfURSiwIHc2IlOTsBXUZIXgwKbwEYLoaH/DJNgVBWh00AAAEAZAIcAtwFoAAOAABBNSE1ATMBMzUzFTMVIxUB9/5tASOh/t3yjldXAhyZhQJm/Zrv74WZAAH+vAAAAyoFqQADAABjJwEXxX8D739gBUlgAP//AHgAAAdTBakEJgCDAAAAJwCHAqEAAAAHAIQEh/3k//8AeAAABv0FqQQmAIMAAAAnAIcCoQAAAAcAhgQh/eT//wBQAAAHbwWpBCYAhQAAACcAhwMfAAAABwCGBJP95AABALAAAAGNAN0AAwAAczUzFbDd3d0AAQB4/v4BVQDxAAsAAFc3FjY2JyM1MxEUBngNKzAQBXPdce9dAyZEK/H++3Z4//8A3ACMAboDrAQnAIsALACMAAcAiwAtAs///wDc/v4BuQQ4BCYAjGQAAAcAiwAsA1sAAgDwAAABwQWgAAMABwAAczUzFQMRMxHw0dHRy8sBaAQ4+8gAAgDw/pgBwQQ4AAMABwAAUzMVIxUzESPw0dHR0QQ4y537yAAAAgBkAAAD2wW9AC0AMQAAQTQ2Nz4CNzY2NTQmJyYmIyIGBwYGFyM2Njc2NjMyFhcWFhUUBgcOAgcGBhUDNTMVAZgXIBtJVzAoGxIVIGI1MFcdHx0B3AhQRDqUSmq9Py4vUT8hRDoTGwjd3QGHSH45NkNBMyxaNCZCGCghGhsaTS1epDMuLUJKNIVHX6JDIzk2IC5JPf558vIAAAIAZP57A9sEOAAtADEAAEEUBgcOAgcGBhUUFhcWFjMyNjc2NiczBgYHBgYjIiYnJiY1NDY3PgI3NjY1ExUjNQKnFyAbSlYwJxwSFSBiNTFWHCAdAdwIUEQ6lEpqvT8tMFE/IUM7EhwI3NwCsUh+OTZDQTMsWTUmQRkoIRobGk0tXaUzLS5CSjSGRmCiQiM5NiAvSTwBh/LyAAABAHgB8QGDAvsACwAAQSImNTQ2MzIWFRQGAQE6T086NE5OAfFMOTpLSzo5TAAAAQA8AukDFwWgAA4AAEEnNyc3FyczBzcXBxcHJwElmJjpOuEMvAziOuqYmIQC6W66QbNY8/NYs0G6bsgAAgB4AAEGxwWgABsAHwAAZRMhNyETITchEzMDIRMzAyEHIQMhByEDIxMhAxMhEyEBhWz+hzUBekX+hzYBeGXNZQETZc1lAXk0/oZHAXk0/oZszGv+7WyiARJH/u0BAZXHAQfFAXf+iQF3/onF/vnH/msBlf5rAlwBBwABAHgAAALLBaAAAwAAQTMBIwH40/6A0wWg+mAAAQB4AAACywWgAAMAAEEBIwEBSwGA0/6ABaD6YAWgAAABARX+iwMlBp0AEQAAQSYCAjcmEhI3FwYCAhUUEhIXAol0qFgDA1iodJx4kkREk3f+i4cBUwF1uroBdQFTh3SO/tX+x6Oi/sb+1I0AAQBT/osCYwadABEAAFMnNhISNTQCAic3FhISBxYCAu+cd5NERJJ4nHSoWAMDWKj+i3SNASwBOqKjATkBK450h/6t/ou6uv6L/q0AAAEBGP5UAxsG/AAkAABBIiY1ETQnJyY0Nzc2NRE0NjMzFSMiBhURFAcHFxYVERQWMzMVAph5kQ5XERFXDpF5g3UiLzMvLzMvInX+VJF4AmoZFXsaPRl7FxcCaXiSxy8h/aRYSEFBSFj9pCIwxQAAAQBT/lQCVwb8ACQAAFMjNTMyNjURNDc3JyY1ETQmIyM1MzIWFREUFxcWFAcHBhURFAbWg3YhLzQuLjQvIXaDeZEOVxISVw6R/lTFMCICXFhIQUFIWAJcIS/Hknj9lxcXexk9GnsVGf2WeJEAAQEY/lQCuAb8AAcAAEERIRUjETMVARgBoOTk/lQIqLz40LwAAQCM/lQCLAb8AAcAAEEhNTMRIzUhAiz+YOTkAaD+VLwHMLwAAQB4AiMC0ALLAAMAAFM1IRV4AlgCI6ioAP//AHgCIwLQAssEBgCeAAAAAQB4AiMFoALLAAMAAFM1IRV4BSgCI6ioAP//AAD/FwUo/78EBwCg/4j89AACAKAAZAP0A9UABQALAABlAQEXAQEFAQEXAQEDgf6iAV5z/ukBF/4K/qIBXnP+6gEWZAG5Abhb/qP+olsBuQG4W/6j/qIAAgB/AGQD0wPVAAUACwAAdycBATcBEycBATcB8nMBFv7qcwFeJXQBF/7pdAFeZFsBXgFdW/5I/kdbAV4BXVv+SAD//wB4BDgCrAWgBCYApQAAAAcApQFjAAAAAQB4BDgBSQWgAAMAAFMRMxF40QQ4AWj+mAABAFD/xQQxBaAAIgAARTUuAic+Ajc1MxUWFhcHJiYjIgYGBxYWMzI2NxcGBgcVAg+OyGgBAWvHjKiPyCPQH41bZ4RAAQGXlGV9IdQvwYo7uBGZ85iZ85cRursWqIQ8W2VhqGynzl1XMoijFboAAAYAPAB4BO0FKAATABcAGwAfAC8AMwAAZSIuAjU0PgIzMh4CFRQOAgUnNxcDJzcXASc3FyUyNjY1NCYmIyIGBhUUFhYBJzcXApVsvpBSUpC+bG2+kVJSkb79xozpjo3qjOkCsOmM6f2oX51cXp1dYJxcXJwB0I3pjMRSkb5tbL6QUlKQvmxtvpFSTIzpjAJQ6o3p/DnpjOl0X5xdX51dXZ1fXZ1eAjuM6Y0AAwBJ/zkEhQZnAAMABwA0AABFNTMVAzUzFQMiJiYnNxYWMzI2NTQmJyUkETQ2NjMeAhcHLgInJgYGFRQWFwUWFhUUBgYCBtHR0V6W7JcXzx7EiYirV2L+rv7UedyTjduRHNUOWYdUT31JZm4BCbaig+zH6uoGQ+vr+mZsx4ghgJeCZUhaH2hdAQt+umYCZLyEJk12QgECNV88QlwhTTa2l4TFbwACAEkAAAQtBb4AGAAcAABzNTMyNjURNDY2MzIWFhcHJiYjIgYVAyEVATUhFUk0PVVqtW9lmG0mviFjTlNlAgH5/G0C3sVZOwLnbq1jWqNsPmx0a1X8jsUCcsfHAAMAAAAABKIFoAADAAcAEAAAUzUhFQE1IRUFEQEzAQEzARHBAyD84AMg/gb+GfQBXQFd9P4ZAgmoqP7GqKjPAlMDTf2jAl38s/2tAAABAHgBCwQDBJUACwAAQREhNSERMxEhFSERAer+jgFyqAFx/o8BCwFyqAFw/pCo/o4AAAEAeAFUA3EETAALAABBAQEnAQE3AQEXAQEC+v76/vp2AQX+/HcBBAEFd/77AQYBVAEG/vp3AQYBBXb+/AEEdv77/voAAwB4AT4DwARkAAMABwALAABTNSEVATUzFQM1MxV4A0j99s3NzQJ9qKgBGs3N/afNzQACAPABxQTsA9sAAwAHAABTNSEVATUhFfAD/PwEA/wDM6io/pKoqAAAAQF0AJkD0wRTAAUAAGUnAQE3AQH3gwFj/p2DAdyZggFbAVuC/iMAAAEBGACZA3cEUwAFAABlAQEXAQEC9f4jAd2C/p4BYpkB3QHdgv6l/qUAAAIAeACLBDgEOAALAA8AAEE1ITUhNTMVIRUhFQE1IRUCBf5zAY2oAYv+df3LA8ABuO2o6+uo7f7TqKgAAAEA1QGsBJ4DQAAZAABBIi4CIyIGFyMmNjYzMh4CMzI2JzMWBgYDnUF3bWEqMCETwBold2VAeG5gKy0kE8AZI3gBrDhIOFs8Z6hkOEk4WkBnqWUAAAEAeAF6BDgDEQAFAABBNSE1IREDkPzoA8ABeu+o/mkAAQDTA18EjAXAAAUAAFMBAQcBAdMB3AHdgv6l/qYD4gHe/iODAWP+nAD//wCL/iAEVQQ4BAYAeAAAAAUAeP/iBpEFvgADABMAIwAzAEMAAGEnARcBIiYmNTQ2NjMyFhYVFAYGJzI2NjU0JiYjIgYGFRQWFgEiJiY1NDY2MzIWFhUUBgYnMjY2NTQmJiMiBgYVFBYWAUCMBRWM/tRjpGFkpGBjo2Jio2MxUTExUTEwUTExUfznY6NiZKRgY6NiYqNjMFIxMVIwMFEyMlCMBRSN+s9ho2RipGJho2Rko2G1MlAxMFIxMVIwMFEyAldho2RipGJho2Rko2G1MVIwMFIxMVIwMFIxAAIAoP8uBoAFCgBEAFAAAEUiJCYCNTQSNiQzMgQWEgcGBiMiJicXBgYjIiYmNTQ2NjMyFhcHNTMDFBYzMjY2NzYuAiMiDgIXHgMzMjY3FwYGAzI2NTQmIyIGFRQWA42j/u7KbnPNAQ+bvgEevlwEBZigVY8bOimOSmWaWFycYkGNJymGAzw7NDkXAgNip8hjjNqVSwIEVprSfUaLOjlNqV9HYFVNW1pd0mzFAQqcugEgxWZ2yv79jcLPTkwDTT5XnmhrnVY2MTR//plNTjtmQpvUgztZoduDgtCUTh8cnCQjAjFSYllbYFRWXgAAAgBk/+IFFwW7AD4AUQAARSImJyYmJzQ2NzY2NyYmNTQ2NzY2MzIWFxYWFwcmJyYmIyIHBgYVFBYXFhYXATY2NSczFRQGBxcHJwYGBwYGJzI2NzY2NwEGBgcGBhcUFhcWFgJledJHNzUDLzMXOBxAQoBvM2oyWqg8JjUOzhEnIVcrRzk0NCYgEzUcAYgCAgG7Bwm0h5EucjoxXyooRB8qNRL+Zh81ExcXAR8ZKI8eR0w9k1NRmTwcKRBGf1d6wysVDzQ7I1guMDAhHRUbGVc9NkIkFTAa/pMWMhe79z9lIKeRii4/Dw8KyAkNESQRAXgLIxcdTSwwTx8wKwAAAgBx/uYE7wWgABIAFgAAQREjIiYnLgI1NDY2NzY2MyERMxEzEQKmXQs+JXehUlGgeSU+CwEup9H+5gMfAwUSfsF1c8F/EgYC+UYGuvlGAAACAF/+3wPmBSsAKABSAABBIiYmJzceAjMyNjY1NCYmJy4CNTQ2NhcXBgYVFBYWFx4CFRQGBgMnPgI1NCYmJy4CNTQ2NjMyFhYXBy4CIyIGBhUUFhYXHgIVFAYGAiptvIEV1g5NZjUxVjY6gGh2pld0slwQWWhLiFt0o1ZuvD4EKlI0O4Bnd6ZXdrRgZ7R5DdYLPVgzMFAwTYlYc6NXYa/+30WTdCE+UCcgQzMwOCkbH0ttUWN8OAVRGk88MjgmGCBKdGBwmU8CJVEHLUozMTcpGx9KclpvkEVKjmUnPkwkHjkoMzglGB9Kcl1khjgAAwA8/58GeQXdABMARABYAABFIiQmAjU0EjYkMzIEFhIVFAIGBAMiJicmJjU2Njc2NjMyFhcWFhcHJiYnJiYjIgYHBgYVFBYXFhYzMjc2NjcXBgYHBgYHMj4CNTQuAiMiDgIVFB4CA1ql/t7bfHzbASKlpwEh23x82/7fmWGQODQrAS0xN5RmOF4xNU0QowokGxg9ITNTHh4WGRscVDZKLhgeDKYTQystalZ82aVdXaXZfH3apV1dpdphfNwBIqWmASHcfH3b/t+mpf7e230BdkBEQpVPU5Q9Q0IWHx9kQi0dNBUVEikmJmYzNmQnJigkFC4dJjpdICAir12l2n182aVdXaXZfH3apV0AAAQAjAIrBH4GHQATACMAMQA6AABBIi4CNTQ+AjMyHgIVFA4CJzI2NjU0JiYjIgYGFRQWFicRMzIWFxQGBxcjJyMVNTMyNjU0JiMjAoVpt4pPT4q3aWi3i09Pi7dnYqRiYqRiZKRhYaRCyUdXAispWGBOa3ceKiggdwIrT4u3aWi3i05Oi7doabeLT5JipGJko2Fho2RipGJ+AddXRClLFrKjo/IrHyQnAAIAPALuAwwFvgAPAB8AAEEiJiY1NDY2MzIWFhUUBgYnMjY2NTQmJiMiBgYVFBYWAaRjpGFkpGBjo2Jio2MwUjExUjAwUTIyUALuYaNkYqRiYaNkZKNhtTFSMDBSMTFSMDBSMQABALQAAAGFBaAAAwAAcxEzEbTRBaD6YAACALT+iAGFBaAAAwAHAABTETMRAxEzEbTR0dECiwMV/Ov7/QMV/OsAAgDwBlUDSwcdAAMABwAAQTUzFSE1MxUCg8j9pcgGVcjIyMgAAQFMBkACfgeeAAMAAEEDMxMB2o6kjgZAAV7+ogAAAQGWBkACyQeeAAMAAEEjEzMCOqSPpAZAAV4AAAEA1QZEA5YHYwAXAABBIi4CIyIGFyMmNjMyHgIzMjYnMxYGAtYuVE5FHSIXDIgaU2suVU5FHSEZDYgbVAZEKDMoQStvmSgzKD8ubZwAAAEA8AaQAvsHNwADAABTNSEV8AILBpCnpwAAAQDw/h4CQQAdABQAAEEiJic3FjMyNjU0Jic3NwcWFhUUBgF3J0MdMCsaISNPNEiFKzhBeP4eFA+ADicXKSUQzAJ8G1pBWnMAAAAHAFoAAwABBAkAAQAWAAAAAwABBAkAAgAOABYAAwABBAkAAwAkACQAAwABBAkABAAWAAAAAwABBAkABgAUAEgAAwABBAkADQEiAFwAAwABBAkADgA2AX4AQQByAHIAbwB3ACAAVABpAHQAbABlAFIAZQBnAHUAbABhAHIAQQByAHIAbwB3ACAAVABpAHQAbABlACAAcwB1AGIAcwBlAHQAQQByAHIAbwB3AFQAaQB0AGwAZQBUAGgAaQBzACAARgBvAG4AdAAgAFMAbwBmAHQAdwBhAHIAZQAgAGkAcwAgAGwAaQBjAGUAbgBzAGUAZAAgAHUAbgBkAGUAcgAgAHQAaABlACAAUwBJAEwAIABPAHAAZQBuACAARgBvAG4AdAAgAEwAaQBjAGUAbgBzAGUALAAgAFYAZQByAHMAaQBvAG4AIAAxAC4AMQAuACAAVABoAGkAcwAgAGwAaQBjAGUAbgBzAGUAIABpAHMAIABhAHYAYQBpAGwAYQBiAGwAZQAgAHcAaQB0AGgAIABhACAARgBBAFEAIABhAHQAOgAgAGgAdAB0AHAAcwA6AC8ALwBvAHAAZQBuAGYAbwBuAHQAbABpAGMAZQBuAHMAZQAuAG8AcgBnAGgAdAB0AHAAcwA6AC8ALwBvAHAAZQBuAGYAbwBuAHQAbABpAGMAZQBuAHMAZQAuAG8AcgBnAAAAAwAAAAAAAP+cADIAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAH//wAPAAEAAAAKADAAQAAEREZMVAAaY3lybAAaZ3JlawAabGF0bgAaAAQAAAAA//8AAQAAAAFrZXJuAAgAAAACAAEAAAACAAYYEgACAAgAAgAKA64AAQBoAAQAAAAvAMoAygDKAMoAygDKAMoA1AFqAXQBfgIQAh4CKAIoAi4Y+Bj4GPIY8hjyGPIY8hjyGPICOBjyGPIY8gJWGPIY8hh8GHwYfBh8GHwYfBh8GHwY8gJcAn4CoALCAyQDZgABAC8AAQACAAMABAAFAAYABwATABwAHQAoACoALQAzADQANQA2ADcAOQA6ADsAPAA9AD4APwBBAEIAQwBNAFQAVgBXAFkAWgBbAFwAXQBeAF8AYABkAHsAfACAAJYAngCkAAIAnv+wAKT/OAAlAAH/7AAC/+wAA//sAAT/7AAF/+wABv/sAAf/7AAI/+wAG/+9ADn/2AA6/9gAO//YADz/2AA9/9gAPv/YAD//2ABA/9gAQv/iAEP/4gBE/+IARv/iAEf/2ABI/9gASf/YAEr/2ABZ/+IAWv/iAFv/4gBc/+IAXf/iAF7/4gBf/+IAYv/YAH3/7ACL/xoAjP8aAKj/2AACACr/xACe/5wAAgCe/2AApP8QACQAAf+cAAL/nAAD/5wABP+cAAX/nAAG/5wAB/+cAAj/nAAb/70ANf/EADn/3wA6/98AO//fADz/3wA9/98APv/fAD//3wBA/98AQv/zAEP/8wBE//MARv/zAEsAUABZ//MAWv/zAFv/8wBc//MAXf/zAF7/8wBf//MAff+cAIv+wACM/sAAmf+IAJv/iACd/4gAAwA1/8QAi//EAIz/xAACAI7/TACe/zgAAQCe/6YAAgCWAFAAnv/EAAcAbv/YAG//vQBw/70Acf+9AIL/2ACk/9gApf/YAAEAnv/EAAgAAf/YAAL/2AAD/9gABP/YAAX/2AAG/9gAB//YAAj/2AAIAAEAAAACAAAAAwAAAAQAAAAFAAAABgAAAAcAAAAIAAAACAAB/7AAAv+wAAP/sAAE/7AABf+wAAb/sAAH/7AACP+wABgAOf/EADr/xAA7/8QAPP/EAD3/xAA+/8QAP//EAED/xABC/5wAQ/+cAET/nABG/5wAVv/EAFf/xABZ/5wAWv+cAFv/nABc/5wAXf+cAF7/nABf/5wAYP/EAGT/xABu/9gAEAAB/9gAAv/YAAP/2AAE/9gABf/YAAb/2AAH/9gACP/YABv/xAAt/2AAM/+mADT/pgA1/5wANv9gADf/YABu/9gADwBC/8QAQ//EAET/xABF/8QARv/EAEz/xABZ/8QAWv/EAFv/xABc/8QAXf/EAF7/xABf/8QAYv/EAGT/xAACEVAABAAAEaITAAAwAC4AAAAAAAAAAP/2AAAAAAAAAAD/YAAA/9j/2P/YAAD/iP/EAAD/7P/iAAAAAAAAAAAAAP+wAAAAAAAAAAD/2AAAAAAAAAAAAAAAAP/YAAD/xAAAAAAAAP/2AAD/YAAAAAAAAAAAAAAAAAAAAAAAAP+wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP+wAAAAAAAAAAD/2AAAAAAAAAAA/8QAAAAAAAD/nAAA/9j/xAAAAAD/2AAAAAAAAAAAAAD/iAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/nAAAAAAAAAAAAAD/2AAA/8QAAAAA/9gAAABDAAAAAP/YAAD/iAAA/7D/nAAAAAD/iP90AAAAAAAAAAAAAP/YAAAAAAAA/84AAAAA/9gAAP/YAAAAAAAAAAAAAAAAAAD/OAAA/9j/2ABDAAD/iAAAAAAAAAAAAAAAAAAAAAAAAP+IAAD/2P/EAAAAAP+I/8QAAAAAAAAAAAAAAAAAAAAA/9gAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAAAAP+IAAAAAP/EAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/5QAAAAAAAAAAAAAAAAAAAAD/zgAAAAAAAAAAAAAAAAAAAAAAAP/E/+UAAAAAAAAAAAAAAAAAAAAAAAD/7AAAAAD/iAAA/9j/7AAAAAD/iP/E/+IAAP/YAAAAAAAAAAD/y/+wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAAAAAAAAAD/iAAAAAAAAAAA/8QAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/8QAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/9gAAAAAAAAAAP/E/8QAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/6YAAAAAAAAAAAAAAAAAAP9g/7D/sP90/73/YAAAAAAAPv9g/7r/uv/YAAAAPAAA/5z/YP/E/2D/sP/EAAAAAAAAAAAAAAAAAAD/uv+w/7oAAP+w/7D/YP7oAAAAAP9g/7D/xP90/2AAPgAA/9gAAAAA/8sAAP/EAAAAAP+6AAAAAP/2AAAAAP+IAAAAAP/YAAD/2AAAAAAAAP+w/9gAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/2AAAAAAAAAAAAAA/8v/2P+6AAD/2AAAAAD/2AAA/9gAAAAA/7oAAAAAAAAAAAAA/7AAAAAAAAAAAP/fAAAAAAAAAAAAAABQAAAAAABQAAAAAAAAAAAAAAAAAAD/YAAAAAAAAAAAAAD/2AAA/7oAAAAAAAAAAAAAAAAAAAAAAAD/xAAAAAAAAP/EAAD/2P/EAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/EAAAAAAAAAAAAAAAAAAD/xAAA/2AAAP+c/9gAAP90AAAAAAA8/3T/iP90AAAAAAB4AAD/nP+I/3T/YP+cAAAAAAAAAAAAAAAAAAAAAP+IAAD/OP90/8T/nP9g/zgAAAAA/3QAAAAA/9j/YAA8AAD/4gAAAAAAAAAA//MAAP/i/4gAAAAA/9gAAAAA/4j/xAAAAAAAAAAAAAAAAAAAAAD/sAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/2AAA/9gAAAAAAAAAAAAA/4gAAP/zAAAAAAAAAAAAAAAAAAD/dAAAAAD/2AAAAAD/iAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/sAAAAAAAAAAAAAD/dAAAAAAAAAAA/9j/4gAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/9gAAAAAAAAAAAAAAAD/2AAAAAAAAAAA/8QAAAAAAAD/xAAAAAD/2AAAAAAAAAAAAAAAPAAAAAD/iAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/nAAAAAAAAAAAADz/2AAA/8QAAP/YAAAAAAAAAAD/2AAAAAD/xP/Y/+wAAAAAAAD/nAAAAAAAAAAA/9gAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/2AAAAAAAAAAAAAAAAP/YAAAAAAAA/9j/xAAA/7D/t/+6AAAAAAAAAAAAAAAA/8QAAP+mAAAAAAAAAAAAAP/YAAD/xAAA/8QAAAAAAAAAAAAAAAD/wgAA/9gAAP+6/9gAAAAAAAAAAAAA/7r/t//EAAD/ugAAAAD/7AAAAAAAAAAA/+IAAAAA/9gAAAAA/+UAAAAAAAAAAAAA/9gAAP/YAAAAAAAAAAD/2AAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/YAAAAAAAAAAAAAAAAAAA/9gAAAAAAAAAAAAAAAAAAAAAAAD/iAAA/9j/2AAAAAD/nP/EAAAAAP/YAAAAAAAAAAAAAP/lAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/2AAAAAAAAAAAAAD/iAAA/4j/2P/E/3QAAP+mAAD/2AAA/6b/xAAAAAAAAAAAAAD/xP/E/8T/pgAA/9gAAAAAAAAAAAAAAAAAAP/Y/9j/nAAAAAD/xP/E/4gAAAAA/6b/2P/Y/3T/pgAAAAAAAAAAAAAAAAAAAAAAAAAA/5wAAAAAAAAAAAAA/5wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/5wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/iAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/2AAAAAAAAAAAAAAAAAAAAAAAAAAA/9gAAAAAAAAAAP/EAAAAAAAA/8QAAP/Y/8QAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/5wAAAAAAAAAAAAA/9gAAP/EAAAAAAAAAAAAAAAAAAAAAAAA/8QAAAAA/+z/xAAAAAD/2AAAAAAAAAAAAAAAHgAAAAD/iAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/zgAAAAAAAAAAAB4AAAAA/8QAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/4gAAAAAAAAAUAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/7D/lQAAAAAAAP/YAAAAAAAAAAAAAP/YAAAAAAAAAAAAAP+wAAAAAAAA/9gAAAAAAAAAAAAAAAAAAAAA/9gAAAAAAAAAAAAAAAAAPAAAAAAAAAAAAAD/sAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/lAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/sAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAAAAAAAAAD/7AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAA/8QAAAAA/84AAAAAAAAAAAAAAAAAAP/YAAAAAP/iAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/YAAD/2P/EAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAFAAAAAAAAAAAAAAAAD/2AAAAAAAAAAAAAAAAAAAAAD/xAAAAAAAAAAAAAAAAAAAAAAAAP/E/9gAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAD/xAAAAAAAAP/EAAD/2P/EAAAAAAAAAAAAAAAA/98AAP+IAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP+cAAAAAAAAAAAAAP/YAAD/xAAAAAD/2AAAAAAAAAAAAAAAAP84AAD/uv+cAAAAAP84/2AAAAAAAAAAAAAAAAAAAAAA/8T/2AAAAAD/zgAAAAAAAAAA/5wAAAAAAAAAAP8QAAD/2AAAAAAAAP84AAD/sAAAAAAAAAAA/8QAAAAA/7r/xAAA/+UAAAAA/5wAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/8QAAAAAAAAAAAAAAAD/xAAAAAAAAP/E/7oAAAAAAAAAAAAAAAAAAAAAAAD/5QAAAAAAAAAAADwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD/5QAAAAAAAAAA/7AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/7AAAAAAAAD/2AAAAAAAAAA+/+IAAAAeAAAAAAAAAAAAAAAAAHgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD4APgAAAAAAAAAAAAAAAAAAAAD/nAAAADwAAAAAAAAAAAAAAAAAAAAAAAAAAP/YAAAAAAAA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'
)

# Looks like a page of the app: its colours, fonts, 8 pixel corners, thin lines and wide key.
function Show-QrWindow([string]$Text, [string]$Address, [string]$Account, [string[]]$Fingerprints) {
    if ($env:SSH_CONNECTION -or -not [Environment]::UserInteractive) { throw 'There is no desktop here.' }
    Add-Type -AssemblyName System.Windows.Forms, System.Drawing
    Add-Type -Namespace Arrow -Name Native -MemberDefinition @"
[DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
[DllImport("dwmapi.dll")] public static extern int DwmSetWindowAttribute(System.IntPtr window, int attribute, ref int value, int size);
"@
    # Without this, Windows enlarges a finished picture of the window, and it looks blurred.
    [Arrow.Native]::SetProcessDPIAware() | Out-Null

    $ground = [Drawing.Color]::FromArgb(0x0A, 0x0A, 0x0B)
    $line = [Drawing.Color]::FromArgb(0x1F, 0x20, 0x23)
    $soft = [Drawing.Color]::FromArgb(0xA3, 0xA6, 0xAE)
    $ink = [Drawing.Color]::FromArgb(0xEC, 0xED, 0xF0)

    $collection = New-Object Drawing.Text.PrivateFontCollection
    foreach ($font in $WindowFonts) {
        $bytes = [Convert]::FromBase64String($font)
        $memory = [Runtime.InteropServices.Marshal]::AllocCoTaskMem($bytes.Length)
        [Runtime.InteropServices.Marshal]::Copy($bytes, 0, $memory, $bytes.Length)
        $collection.AddMemoryFont($memory, $bytes.Length)
    }
    $family = @{}
    foreach ($one in $collection.Families) { $family[$one.Name] = $one }

    $dark = Get-QrMatrix $Text
    $size = $dark.GetLength(0)
    $window = New-Object Windows.Forms.Form
    $screen = $window.CreateGraphics()
    # A small display gets a smaller window rather than one that doesn't fit.
    $scale = [Math]::Min($screen.DpiX / 96, [Windows.Forms.Screen]::PrimaryScreen.WorkingArea.Height / 940)
    $screen.Dispose()
    function Get-Size([double]$Value) { [int][Math]::Round($Value * $scale) }
    $edge = Get-Size 28
    $square = [int][Math]::Max(2, [Math]::Round((Get-Size 400) / ($size + 8)))
    # The code sets the width, so everything lines up with it.
    $wide = $tile = $square * ($size + 8)

    $window.Text = 'Arrow setup'
    $window.BackColor = $ground
    $window.ForeColor = $ink
    $window.FormBorderStyle = 'FixedSingle'
    $window.MaximizeBox = $false
    $window.ShowIcon = $false
    $window.StartPosition = 'CenterScreen'
    $window.TopMost = $true
    $place = @{ Top = $edge }

    # Returns how tall the words became.
    function Add-Words([string]$Words, [string]$Font, [double]$Points, $Color, [int]$Left, [int]$Width) {
        $label = New-Object Windows.Forms.Label
        $label.UseCompatibleTextRendering = $true
        $label.UseMnemonic = $false
        $label.Font = New-Object Drawing.Font $family[$Font], ([single]($Points * $scale)), ([Drawing.FontStyle]::Regular), ([Drawing.GraphicsUnit]::Pixel)
        $label.ForeColor = $Color
        $label.Text = $Words
        $label.MaximumSize = New-Object Drawing.Size $Width, 0
        $label.AutoSize = $true
        $label.Location = New-Object Drawing.Point $Left, $place.Top
        $window.Controls.Add($label)
        $label.PreferredHeight
    }
    $all = $wide + (Get-Size 6)
    $place.Top += (Add-Words "$env:COMPUTERNAME is ready" 'Arrow Title' 24 $ink ($edge - (Get-Size 3)) $all) + (Get-Size 6)
    $place.Top += (Add-Words 'Scan this code with Arrow on your phone.' 'Arrow Text' 16 $soft ($edge - (Get-Size 2)) $all) + (Get-Size 18)

    $code = New-Object Drawing.Rectangle $edge, $place.Top, $tile, $tile
    $place.Top += $tile + (Get-Size 20)
    $lines = @()
    $rows = @(, @('Address', $Address)) + @(, @('Account', $Account)) + @(, @('Fingerprint', ($Fingerprints -join "`n")))
    $names = Get-Size 104
    foreach ($row in $rows) {
        $lines += $place.Top
        $place.Top += Get-Size 11
        $first = Add-Words $row[0] 'Arrow Text' 13 $soft ($edge - (Get-Size 2)) $names
        # Long values break where they must, since they have no spaces.
        $second = Add-Words (($row[1] -split "`n" | ForEach-Object { $_ -replace '(.{36})(?=.)', "`$1`n" }) -join "`n") 'Arrow Data' 13 $ink ($edge + $names) ($wide - $names + (Get-Size 6))
        $place.Top += [Math]::Max($first, $second) + (Get-Size 11)
    }
    $lines += $place.Top
    $place.Top += Get-Size 20

    function New-Curve([Drawing.Rectangle]$Area) {
        $turn = 2 * (Get-Size 8)
        $path = New-Object Drawing.Drawing2D.GraphicsPath
        $path.AddArc($Area.Left, $Area.Top, $turn, $turn, 180, 90)
        $path.AddArc($Area.Right - $turn, $Area.Top, $turn, $turn, 270, 90)
        $path.AddArc($Area.Right - $turn, $Area.Bottom - $turn, $turn, $turn, 0, 90)
        $path.AddArc($Area.Left, $Area.Bottom - $turn, $turn, $turn, 90, 90)
        $path.CloseFigure()
        $path
    }
    $window.Add_Paint({
        $pen = $_.Graphics
        $pen.SmoothingMode = 'AntiAlias'
        $pen.FillPath([Drawing.Brushes]::White, (New-Curve $code))
        # Sharp squares, or a camera has a harder time.
        $pen.SmoothingMode = 'None'
        for ($y = 0; $y -lt $size; $y++) {
            for ($x = 0; $x -lt $size; $x++) {
                if ($dark[$y, $x]) { $pen.FillRectangle([Drawing.Brushes]::Black, $code.Left + ($x + 4) * $square, $code.Top + ($y + 4) * $square, $square, $square) }
            }
        }
        $brush = New-Object Drawing.SolidBrush $line
        foreach ($top in $lines) { $pen.FillRectangle($brush, $edge, $top, $wide, [Math]::Max(1, (Get-Size 1))) }
    })

    $done = New-Object Windows.Forms.Button
    $done.Text = 'Done'
    $done.FlatStyle = 'Flat'
    $done.FlatAppearance.BorderSize = 0
    $done.Font = New-Object Drawing.Font $family['Arrow Title'], ([single](15 * $scale)), ([Drawing.FontStyle]::Regular), ([Drawing.GraphicsUnit]::Pixel)
    $done.Bounds = New-Object Drawing.Rectangle $edge, $place.Top, $wide, (Get-Size 52)
    $done.DialogResult = 'OK'
    $done.Add_Paint({
        $pen = $_.Graphics
        $pen.Clear($ground)
        $pen.SmoothingMode = 'AntiAlias'
        $area = New-Object Drawing.Rectangle 0, 0, ($done.Width - 1), ($done.Height - 1)
        $pen.FillPath((New-Object Drawing.SolidBrush $ink), (New-Curve $area))
        $middle = New-Object Drawing.StringFormat
        $middle.Alignment = 'Center'
        $middle.LineAlignment = 'Center'
        $pen.TextRenderingHint = 'AntiAlias'
        $pen.DrawString($done.Text, $done.Font, (New-Object Drawing.SolidBrush $ground), (New-Object Drawing.RectangleF 0, 0, $done.Width, $done.Height), $middle)
    })
    $window.Controls.Add($done)
    $window.ClientSize = New-Object Drawing.Size ($wide + 2 * $edge), ($place.Top + $done.Height + $edge)
    $window.AcceptButton = $done
    $window.CancelButton = $done

    $window.Add_Shown({
        # The title bar is drawn by Windows, which has a dark one since Windows 10 20H1.
        $on = 1
        try { [Arrow.Native]::DwmSetWindowAttribute($window.Handle, 20, [ref]$on, 4) | Out-Null } catch { }
        $window.Activate()
    })
    $window.ShowDialog() | Out-Null
    $window.Dispose()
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
    $address = Wait-TailscaleAddress
    $account = Get-AccountName

    $method = $Screen
    if ($method -eq 'Auto') { $method = if (Test-WindowsHome) { 'Vnc' } else { 'Rdp' } }

    Show-PlannedChange $method $account
    if (-not $Yes) { Read-Host 'Press Enter to start, or close this window to stop' | Out-Null }

    Enable-Ssh
    Add-PhoneKey $account
    $screenMethod = switch ($method) {
        'Rdp' { Enable-RemoteDesktop }
        'Vnc' { Enable-TightVnc }
    }
    if (-not $screenMethod) { Write-Warning 'Screen sharing is off. Everything else in the app still works.' }

    $fingerprints = @(Get-HostFingerprint)
    $code = Get-PairingCode $address $account $screenMethod $fingerprints
    Write-Host ''
    Write-Host 'This computer is ready. Scan its code with the Arrow app.' -ForegroundColor Green
    Write-Host "Address:          $address"
    Write-Host "Account:          $account"
    foreach ($fingerprint in $fingerprints) { Write-Host "Fingerprint:      $fingerprint" }
    if ($method -eq 'Vnc' -and (Get-Change TightVnc)) { Write-Host "Screen password:  $(Get-VncPassword)" }
    # Over SSH, or without anyone at the computer, there is no desktop to open a window on.
    try { Show-QrWindow $code $address $account $fingerprints } catch {
        Show-QrCode $code
        Write-Host "If you can't see all of the code, make this window taller."
    }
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

$failed = 0
try { if ($Undo) { Invoke-Undo } else { Invoke-Setup } } catch {
    $failed = 1
    Write-Host ''
    Write-Host "$_" -ForegroundColor Red
}
if (-not $Yes) { Read-Host 'Press Enter to close this window' | Out-Null }
exit $failed
