#!/bin/bash
#
# Prepares a Mac or a Linux computer for Arrow and shows its pairing code.
# It lists every change before making it, and --undo reverses them.
#
# Adapted from Plugged In, Copyright (c) 2026 Tim Blazic, MIT License. See THIRD_PARTY.md.

set -euo pipefail

# The system's own programs come first, because some of them run with sudo.
PATH="/usr/bin:/bin:/usr/sbin:/sbin:$PATH"
unset CDPATH

readonly RULES_FILE=/etc/ssh/sshd_config.d/10-arrow.conf
case "$(uname -s)" in
    Darwin)
        readonly SYSTEM=macos
        readonly CHANGES_DIR=/var/db/arrow-setup
        ;;
    Linux)
        readonly SYSTEM=linux
        readonly CHANGES_DIR=/var/lib/arrow-setup
        ;;
    *)
        echo "This script supports macOS and Linux. On Windows, open Arrow-Setup.bat." >&2
        exit 1
        ;;
esac
readonly CHANGES_FILE="$CHANGES_DIR/changes"

assume_yes=false

usage() {
    cat <<'USAGE'
Usage:
  bash setup.sh [--yes] [--screen vnc:PORT | rdp:PORT | off]
  bash setup.sh --undo [--yes]

  --screen  Use screen sharing you set up yourself, or leave it out with "off".
  --undo    Reverse the changes this script made.
  --yes     Don't ask questions. Steps that need you are skipped.
USAGE
}

say() { printf '%s\n' "$*"; }
warn() { printf 'Note: %s\n' "$*" >&2; }
die() {
    printf 'Error: %s\n' "$*" >&2
    exit 1
}

confirm() {
    "$assume_yes" && return
    local answer
    read -r -p "$1 [y/N] " answer </dev/tty
    case "$answer" in
        y | Y | yes) ;;
        *) die "Stopped. Nothing was changed." ;;
    esac
}

# Changes are written down before they are made, so an interrupted run can still be undone.

remember() {
    made_change "$1" && return
    sudo mkdir -p "$CHANGES_DIR"
    printf '%s\n' "$1" | sudo tee -a "$CHANGES_FILE" >/dev/null
}

made_change() { sudo grep -qxF -- "$1" "$CHANGES_FILE" 2>/dev/null; }

forget() {
    local rest
    rest="$(sudo grep -vxF -- "$1" "$CHANGES_FILE" || true)"
    if [ -n "$rest" ]; then
        printf '%s\n' "$rest" | sudo tee "$CHANGES_FILE" >/dev/null
    else
        sudo rm -rf "$CHANGES_DIR"
    fi
}

port_is_open() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }

# Tailscale

find_address() {
    local cli=/Applications/Tailscale.app/Contents/MacOS/Tailscale
    cli="$(command -v tailscale || echo "$cli")"
    [ -x "$cli" ] || die "Install Tailscale and sign in, then run this again: https://tailscale.com/download"

    local status name
    status="$(TAILSCALE_BE_CLI=1 "$cli" status --json --peers=false 2>/dev/null || true)"
    grep -q '"BackendState": *"Running"' <<<"$status" ||
        die "Tailscale isn't connected. Open it, sign in, then run this again."

    name="$(sed -n 's/^.*"DNSName": *"\([^"]*\)".*$/\1/p' <<<"$status" | sed -n '1s/\.$//p')"
    if [ -n "$name" ] && grep -q '"MagicDNSEnabled": *true' <<<"$status"; then
        say "$name"
    else
        TAILSCALE_BE_CLI=1 "$cli" ip -4
    fi
}

# Packages (Linux)

install_package() {
    local package="$1"
    say "Installing $package"
    remember "package $package"
    if command -v apt-get >/dev/null; then
        sudo apt-get update -qq
        sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq "$package" >/dev/null
    elif command -v dnf >/dev/null; then
        sudo dnf install -y -q "$package" >/dev/null
    elif command -v zypper >/dev/null; then
        sudo zypper --non-interactive --quiet install "$package" >/dev/null
    elif command -v pacman >/dev/null; then
        sudo pacman -S --noconfirm --needed "$package" >/dev/null
    else
        forget "package $package"
        die "Install $package with your package manager, then run this again."
    fi || {
        forget "package $package"
        die "Couldn't install $package. Install it yourself, then run this again."
    }
}

remove_package() {
    local package="$1" yes=""
    say "Removing $package"
    if command -v apt-get >/dev/null; then
        "$assume_yes" && yes=-y
        sudo apt-get remove $yes "$package"
    elif command -v dnf >/dev/null; then
        "$assume_yes" && yes=-y
        sudo dnf remove $yes "$package"
    elif command -v zypper >/dev/null; then
        "$assume_yes" && yes=--non-interactive
        sudo zypper $yes remove "$package"
    elif command -v pacman >/dev/null; then
        "$assume_yes" && yes=--noconfirm
        sudo pacman -R $yes "$package"
    fi
}

# SSH

linux_ssh_unit() {
    if systemctl cat ssh.service >/dev/null 2>&1; then echo ssh; else echo sshd; fi
}

ssh_is_on() {
    if [ "$SYSTEM" = macos ]; then
        launchctl print system/com.openssh.sshd >/dev/null 2>&1
    else
        local unit
        unit="$(linux_ssh_unit)"
        systemctl is-active -q "$unit.service" || systemctl is-active -q "$unit.socket"
    fi
}

turn_on_ssh() {
    if [ "$SYSTEM" = macos ]; then
        sudo systemsetup -f -setremotelogin on >/dev/null 2>&1 || true
        # systemsetup reports success even when macOS refuses, which it does unless the terminal app
        # has Full Disk Access.
        ssh_is_on || wait_for_owner ssh_is_on \
            "Turn on Remote Login in System Settings > General > Sharing." ||
            die "Remote Login is off. Turn it on, then run this again."
    else
        local unit
        unit="$(linux_ssh_unit)"
        systemctl is-enabled -q "$unit.socket" 2>/dev/null || sudo systemctl enable -q "$unit.service"
        sudo systemctl restart "$unit.service"
    fi
}

turn_off_ssh() {
    if [ "$SYSTEM" = macos ]; then
        sudo systemsetup -f -setremotelogin off >/dev/null 2>&1 || true
        ! ssh_is_on || wait_for_owner "! ssh_is_on" \
            "Turn off Remote Login in System Settings > General > Sharing." ||
            die "Remote Login is still on. Turn it off, then run --undo again."
    else
        local unit suffix
        unit="$(linux_ssh_unit)"
        for suffix in socket service; do
            if systemctl cat "$unit.$suffix" >/dev/null 2>&1; then
                sudo systemctl disable -q --now "$unit.$suffix"
            fi
        done
    fi
}

write_ssh_rules() {
    sudo mkdir -p "$(dirname "$RULES_FILE")"
    sudo tee "$RULES_FILE" >/dev/null <<'RULES'
# Written by the Arrow setup script. Passwords work only from Tailscale and this computer.
Match Address *,!100.64.0.0/10,!fd7a:115c:a1e0::/48,!127.0.0.0/8,!::1
    PasswordAuthentication no
    KbdInteractiveAuthentication no
RULES
    sudo chmod 644 "$RULES_FILE"
}

# Prints the settings SSH uses. Newer versions write the keywords in mixed case, so this lowers them.
ssh_settings() {
    sudo "$(command -v sshd)" -T "$@" | awk '{ $1 = tolower($1) } 1'
}

accepts_password_from() {
    local settings
    settings="$(ssh_settings -C "user=$USER,host=client,addr=$1")"
    grep -qx 'passwordauthentication yes' <<<"$settings"
}

prepare_ssh() {
    if ! ssh_is_on; then
        say "Turning on SSH"
        remember ssh
        write_ssh_rules
        [ "$SYSTEM" = macos ] || command -v sshd >/dev/null || install_package "$(ssh_package)"
        turn_on_ssh
    elif ! made_change ssh; then
        say "SSH was already on, so who can reach it stays as it is."
    fi
    if [ "$SYSTEM" = macos ]; then
        # macOS creates host keys only when the first connection arrives.
        sudo ssh-keygen -A >/dev/null
        mac_allows_login ||
            die "Remote Login doesn't allow $USER. Add this account in System Settings > General > Sharing > Remote Login, then run this again."
    fi
    accepts_password_from 100.100.100.100 ||
        warn "SSH here doesn't accept passwords, so the app can't install its key when you pair."
    if made_change ssh && accepts_password_from 192.0.2.1; then
        warn "SSH here ignores $RULES_FILE, so it also accepts passwords from your local network."
    fi
}

ssh_package() {
    if command -v pacman >/dev/null; then echo openssh; else echo openssh-server; fi
}

mac_allows_login() {
    ! dseditgroup -o read com.apple.access_ssh >/dev/null 2>&1 ||
        dseditgroup -o checkmember -m "$USER" com.apple.access_ssh >/dev/null 2>&1
}

ssh_port() {
    if [ "$SYSTEM" = macos ]; then
        echo 22
    else
        ssh_settings | awk '$1 == "port" && !port { port = $2 } END { print port }'
    fi
}

# The app supports Ed25519 and ECDSA host keys, not RSA.
host_fingerprints() {
    local key
    ssh_settings | awk '$1 == "hostkey" { print $2 }' | while read -r key; do
        sudo ssh-keygen -lf "$key" 2>/dev/null || true
    done | awk '$NF == "(ED25519)" || $NF == "(ECDSA)" { print $2 }'
}

remove_phone_keys() {
    local keys="$HOME/.ssh/authorized_keys"
    local pattern='^ecdsa-sha2-nistp256 [A-Za-z0-9+/=]* arrow-'
    if grep -q "$pattern" "$keys" 2>/dev/null; then
        say "Removing the keys of paired phones"
        local rest
        rest="$(grep -v "$pattern" "$keys" || true)"
        printf '%s' "${rest:+$rest
}" >"$keys"
    fi
}

# Screen sharing

# Asks the owner to change a setting until the check passes. Fails if they skip it.
wait_for_owner() {
    local check="$1" answer
    "$assume_yes" && return 1
    say "$2"
    if [ "$SYSTEM" = macos ]; then
        open "x-apple.systempreferences:com.apple.Sharing-Settings.extension" || true
    fi
    until eval "$check"; do
        read -r -p "Press Return when that's done, or type s to skip: " answer </dev/tty
        [ "$answer" != s ] || return 1
    done
}

gnome_rdp_port() {
    grdctl status 2>/dev/null | awk '
        /^[^ \t]/ { in_rdp = /^RDP/ }
        in_rdp && $1 == "Status:" { enabled = $2 == "enabled" }
        in_rdp && $1 == "Port:" { port = $2 }
        END { if (enabled) print port ? port : 3389; else exit 1 }'
}

# It answers on the same port as Screen Sharing and replaces it.
remote_management_is_on() {
    grep -qs enabled "/Library/Application Support/Apple/Remote Desktop/RemoteManagement.launchd"
}

find_screen() {
    if [ "$SYSTEM" = macos ]; then
        if ! port_is_open 5900; then
            wait_for_owner "port_is_open 5900" \
                "Turn on Screen Sharing in System Settings > General > Sharing. macOS lets only you do this." >&2 ||
                return 0
            remember screen
        fi
        if remote_management_is_on; then
            warn "Remote Management is on. It refuses accounts without their own permissions there, even with the right password. If the app can't log in to the screen, turn it off and turn on Screen Sharing in System Settings > General > Sharing."
        fi
        echo vnc:5900
    elif command -v grdctl >/dev/null; then
        if ! gnome_rdp_port >/dev/null; then
            wait_for_owner "gnome_rdp_port >/dev/null" \
                "Turn on Desktop Sharing and Remote Control in Settings > System > Remote Desktop." >&2 ||
                return 0
            remember screen
        fi
        echo "rdp:$(gnome_rdp_port)"
    fi
}

# Video and sound (macOS)

# Screen Sharing sends no sound and few pictures. This small program sends both, through SSH only.
readonly HELPER_DIR="$HOME/Library/Application Support/Arrow"
readonly HELPER_APP="$HELPER_DIR/Arrow Helper.app"
readonly HELPER_ID=app.arrow.helper
readonly HELPER_AGENT="$HOME/Library/LaunchAgents/$HELPER_ID.plist"

helper_fits() { [ "$SYSTEM" = macos ] && [ "$(sw_vers -productVersion | cut -d. -f1)" -ge 13 ]; }

helper_is_allowed() {
    rm -f "$HELPER_DIR/allowed"
    # Opened as an app of its own. Started from here, the question would be about Terminal.
    open -W -n "$HELPER_APP" --args --ask || true
    [ "$(cat "$HELPER_DIR/allowed" 2>/dev/null)" = yes ]
}

install_helper() {
    helper_fits || return 0
    xcode-select -p >/dev/null 2>&1 || {
        "$assume_yes" || xcode-select --install 2>/dev/null || true
        wait_for_owner "xcode-select -p >/dev/null 2>&1" \
            "Sound and smooth video need Apple's free Command Line Tools. Choose Install in the window that opened, and wait until it's done." || {
            warn "Skipped sound and smooth video. The screen still works without them."
            return 0
        }
    }
    say "Building Arrow Helper, for sound and smooth video"
    local work built
    work="$(mktemp -d)"
    built="$work/Arrow Helper.app"
    mkdir -p "$built/Contents/MacOS"
    helper_source >"$work/main.swift"
    if ! cmp -s "$work/main.swift" "$HELPER_DIR/main.swift" || [ ! -d "$HELPER_APP" ]; then
        cat >"$built/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>$HELPER_ID</string>
<key>CFBundleName</key><string>Arrow Helper</string>
<key>CFBundleExecutable</key><string>helper</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleShortVersionString</key><string>1.0</string>
<key>CFBundleVersion</key><string>1</string>
<key>LSMinimumSystemVersion</key><string>13.0</string>
<key>LSUIElement</key><true/>
</dict></plist>
PLIST
        if ! xcrun swiftc -O -swift-version 5 -suppress-warnings -target "$(uname -m)-apple-macos13.0" \
            -o "$built/Contents/MacOS/helper" "$work/main.swift" 2>"$work/errors" ||
            ! codesign --force --sign - --identifier "$HELPER_ID" "$built" 2>>"$work/errors"; then
            warn "Couldn't build Arrow Helper, so there is no sound yet. The screen still works. What went wrong:"
            head -40 "$work/errors" >&2
            rm -rf "$work"
            return 0
        fi
        remember helper
        launchctl bootout "gui/$UID/$HELPER_ID" 2>/dev/null || true
        mkdir -p "$HELPER_DIR"
        chmod 700 "$HELPER_DIR"
        rm -rf "$HELPER_APP"
        mv "$built" "$HELPER_APP"
        cp "$work/main.swift" "$HELPER_DIR/main.swift"
        # macOS gives its permission to exactly one build, so an old one doesn't count for this one.
        tccutil reset ScreenCapture "$HELPER_ID" >/dev/null 2>&1 || true
    fi
    rm -rf "$work"

    mkdir -p "$(dirname "$HELPER_AGENT")"
    cat >"$HELPER_AGENT" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key><string>$HELPER_ID</string>
<key>ProgramArguments</key><array><string>$HELPER_APP/Contents/MacOS/helper</string></array>
<key>LimitLoadToSessionType</key><string>Aqua</string>
<key>ProcessType</key><string>Interactive</string>
<key>inetdCompatibility</key><dict><key>Wait</key><false/></dict>
<key>Sockets</key><dict><key>Listeners</key><dict>
<key>SockPathName</key><string>$HELPER_DIR/socket</string>
<key>SockPathMode</key><integer>384</integer>
</dict></dict>
</dict></plist>
PLIST
    launchctl bootout "gui/$UID/$HELPER_ID" 2>/dev/null || true
    rm -f "$HELPER_DIR/socket"
    launchctl bootstrap "gui/$UID" "$HELPER_AGENT" ||
        warn "Couldn't start Arrow Helper. Run this from the Mac's own Terminal, not over SSH."

    helper_is_allowed || {
        "$assume_yes" || open "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture" || true
        wait_for_owner helper_is_allowed \
            "Turn on Arrow Helper in System Settings > Privacy & Security > Screen & System Audio Recording." ||
            warn "Without that permission there is no sound and no smooth video."
    }
}

remove_helper() {
    say "Removing Arrow Helper"
    launchctl bootout "gui/$UID/$HELPER_ID" 2>/dev/null || true
    tccutil reset ScreenCapture "$HELPER_ID" >/dev/null 2>&1 || true
    rm -f "$HELPER_AGENT"
    rm -rf "$HELPER_DIR"
}

helper_source() {
    cat <<'SWIFT'
// Sends this Mac's screen as video, and its sound, to a phone that is logged in over SSH.
// It has no network port. launchd starts it only while a phone watches, and it ends with that connection.
import AppKit
import CoreMedia
import ScreenCaptureKit
import VideoToolbox

let folder = NSHomeDirectory() + "/Library/Application Support/Arrow"
if CommandLine.arguments.contains("--ask") {
    _ = NSApplication.shared
    let allowed = CGPreflightScreenCaptureAccess() || CGRequestScreenCaptureAccess()
    try? (allowed ? "yes" : "no").write(toFile: folder + "/allowed", atomically: true, encoding: .utf8)
    exit(0)
}

// launchd hands over the connection as standard input, output and errors. Anything else that prints must not reach it.
let connection = dup(0)
let nowhere = open("/dev/null", O_RDWR)
for place: Int32 in 0...2 { dup2(nowhere, place) }
signal(SIGPIPE, SIG_IGN)

/// Only a login over SSH may watch. Otherwise any program on this Mac could borrow the permission to record the screen.
func comesFromSSH() -> Bool {
    var pid: pid_t = 0
    var size = socklen_t(MemoryLayout<pid_t>.size)
    guard getsockopt(connection, 0 /* SOL_LOCAL */, 2 /* LOCAL_PEERPID */, &pid, &size) == 0 else { return false }
    for _ in 0..<8 where pid > 1 {
        var path = [CChar](repeating: 0, count: 4096)
        if proc_pidpath(pid, &path, 4096) > 0,
           ["/usr/sbin/sshd", "/usr/libexec/sshd-session"].contains(String(cString: path)) { return true }
        var info = kinfo_proc()
        var length = MemoryLayout<kinfo_proc>.stride
        var name: [Int32] = [CTL_KERN, KERN_PROC, KERN_PROC_PID, pid]
        guard sysctl(&name, 4, &info, &length, nil, 0) == 0, length > 0 else { return false }
        pid = info.kp_eproc.e_ppid
    }
    return false
}

func bytes(_ value: UInt32) -> [UInt8] { withUnsafeBytes(of: value.bigEndian) { Array($0) } }
func number(_ all: [UInt8], _ at: Int) -> Int {
    var value: UInt32 = 0
    for i in 0..<4 { value = value << 8 | UInt32(all[at + i]) }
    return Int(Int32(bitPattern: value))
}

/// Each message is a kind, a length and its content.
final class Wire {
    static let video: UInt8 = 1, sound: UInt8 = 2, problem: UInt8 = 9
    private let queue = DispatchQueue(label: "app.arrow.wire", qos: .userInteractive)
    private let lock = NSLock()
    private var count = 0
    var waiting: Int { lock.lock(); defer { lock.unlock() }; return count }

    func send(_ kind: UInt8, _ content: Data, then: (() -> Void)? = nil) {
        lock.lock(); count += 1; lock.unlock()
        queue.async {
            var message = Data([kind])
            message.append(contentsOf: bytes(UInt32(content.count)))
            message.append(content)
            message.withUnsafeBytes { all in
                var at = 0
                while at < all.count {
                    let n = write(connection, all.baseAddress! + at, all.count - at)
                    if n <= 0 { exit(0) }
                    at += n
                }
            }
            self.lock.lock(); self.count -= 1; self.lock.unlock()
            then?()
        }
    }
    func fail(_ why: String) { send(Wire.problem, Data(why.utf8)) { exit(0) } }
}
let wire = Wire()

final class Screen: NSObject, SCStreamOutput, SCStreamDelegate {
    let work = DispatchQueue(label: "app.arrow.screen", qos: .userInteractive)
    private var capture: SCStream?
    private var encoder: VTCompressionSession?
    private var codec = kCMVideoCodecType_HEVC
    private var id: UInt8 = 0
    private var width = 0, height = 0
    private var wantsKey = true
    private var count: UInt32 = 0
    private var flying: [(number: UInt32, time: Double)] = []
    private var held: CMSampleBuffer?
    private var rate = 8_000_000.0
    private var wasHeld = false
    private var rated = 0.0
    private var quiet = 0

    func start(id: UInt8, x: Int, y: Int, limit: Int) {
        stop()
        self.id = id
        Task {
            do {
                let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: false)
                self.work.async { if self.id == id { self.open(content, x, y, limit) } }
            } catch { wire.fail("screen: \(error.localizedDescription)") }
        }
    }

    private func open(_ content: SCShareableContent, _ x: Int, _ y: Int, _ limit: Int) {
        guard let display = content.displays.first(where: { $0.frame.contains(CGPoint(x: x + 1, y: y + 1)) }) ?? content.displays.first
        else { wire.fail("no display"); return }
        let sharp = CGDisplayCopyDisplayMode(display.displayID).map { Double($0.pixelWidth) / Double(max($0.width, 1)) } ?? 1
        let scale = min(sharp, Double(limit) / Double(display.width))
        width = Int(Double(display.width) * scale) & ~1
        height = Int(Double(display.height) * scale) & ~1
        guard makeEncoder() else { wire.fail("no encoder"); return }

        let settings = SCStreamConfiguration()
        settings.width = width
        settings.height = height
        settings.minimumFrameInterval = CMTime(value: 1, timescale: 60)
        settings.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        settings.colorSpaceName = CGColorSpace.sRGB
        settings.queueDepth = 6
        settings.showsCursor = false // The phone draws the pointer itself, so that it follows the finger.
        settings.capturesAudio = true
        settings.sampleRate = 48_000
        settings.channelCount = 2
        settings.excludesCurrentProcessAudio = true

        let stream = SCStream(filter: SCContentFilter(display: display, excludingWindows: []), configuration: settings, delegate: self)
        capture = stream
        do {
            try stream.addStreamOutput(self, type: .screen, sampleHandlerQueue: work)
            try stream.addStreamOutput(self, type: .audio, sampleHandlerQueue: work)
        } catch { wire.fail("stream: \(error.localizedDescription)"); return }
        stream.startCapture { error in if let error = error { wire.fail("capture: \(error.localizedDescription)") } }
    }

    private func stop() {
        capture?.stopCapture { _ in }
        capture = nil
        if let encoder = encoder { VTCompressionSessionInvalidate(encoder) }
        encoder = nil
        held = nil
        flying = []
        wantsKey = true
    }

    func stream(_ stream: SCStream, didStopWithError error: Error) {
        work.async { if stream === self.capture { wire.fail("stopped: \(error.localizedDescription)") } }
    }

    func stream(_ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer, of type: SCStreamOutputType) {
        guard stream === capture, sample.isValid else { return }
        if type == .screen { picture(sample) } else if type == .audio { sound(sample) }
    }

    // Video

    private func makeEncoder() -> Bool {
        let fast = [kVTVideoEncoderSpecification_EnableLowLatencyRateControl: true] as CFDictionary
        for (kind, wish) in [(kCMVideoCodecType_HEVC, fast), (kCMVideoCodecType_HEVC, nil), (kCMVideoCodecType_H264, nil)] as [(CMVideoCodecType, CFDictionary?)] {
            var made: VTCompressionSession?
            guard VTCompressionSessionCreate(allocator: nil, width: Int32(width), height: Int32(height), codecType: kind,
                                             encoderSpecification: wish, imageBufferAttributes: nil, compressedDataAllocator: nil,
                                             outputCallback: nil, refcon: nil, compressionSessionOut: &made) == noErr, let new = made else { continue }
            let profile = kind == kCMVideoCodecType_HEVC ? kVTProfileLevel_HEVC_Main_AutoLevel : kVTProfileLevel_H264_High_AutoLevel
            VTSessionSetProperty(new, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
            VTSessionSetProperty(new, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse)
            VTSessionSetProperty(new, key: kVTCompressionPropertyKey_ProfileLevel, value: profile)
            VTSessionSetProperty(new, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: 60 as CFNumber)
            VTSessionSetProperty(new, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: 36_000 as CFNumber)
            VTSessionSetProperty(new, key: kVTCompressionPropertyKey_AverageBitRate, value: Int(rate) as CFNumber)
            guard VTCompressionSessionPrepareToEncodeFrames(new) == noErr else { VTCompressionSessionInvalidate(new); continue }
            encoder = new
            codec = kind
            return true
        }
        return false
    }

    private func picture(_ sample: CMSampleBuffer) {
        guard let info = (CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]])?.first,
              let status = info[.status] as? Int, status == SCFrameStatus.complete.rawValue else { return }
        let now = CACurrentMediaTime()
        // When the network can't keep up, wait and send only the newest picture later. Never build a queue.
        if flying.count > 1, now - flying[0].time > 0.12 { held = sample; wasHeld = true; return }
        encode(sample)
    }

    private func encode(_ sample: CMSampleBuffer) {
        guard let encoder = encoder, let image = sample.imageBuffer else { return }
        adjustRate()
        let id = self.id
        let options = wantsKey ? [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary : nil
        wantsKey = false
        VTCompressionSessionEncodeFrame(encoder, imageBuffer: image, presentationTimeStamp: sample.presentationTimeStamp, duration: .invalid,
                                        frameProperties: options, infoFlagsOut: nil) { status, _, coded in
            self.work.async {
                guard id == self.id else { return }
                if status == noErr, let coded = coded { self.send(coded) } else { self.wantsKey = true }
            }
        }
    }

    private func adjustRate() {
        let now = CACurrentMediaTime()
        guard now - rated > 1, let encoder = encoder else { return }
        rated = now
        rate = min(20_000_000, max(1_000_000, rate * (wasHeld ? 0.75 : 1.08)))
        wasHeld = false
        VTSessionSetProperty(encoder, key: kVTCompressionPropertyKey_AverageBitRate, value: Int(rate) as CFNumber)
    }

    private func send(_ coded: CMSampleBuffer) {
        guard let block = coded.dataBuffer, let format = coded.formatDescription else { return }
        let info = (CMSampleBufferGetSampleAttachmentsArray(coded, createIfNecessary: false) as? [[CFString: Any]])?.first
        let key = !(info?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false)
        let hevc = codec == kCMVideoCodecType_HEVC
        count += 1
        let flags: [UInt8] = [id, key ? 1 : 0, hevc ? 1 : 0]
        var out = Data(flags)
        for value in [UInt32(width), UInt32(height), count] { out.append(contentsOf: bytes(value)) }
        let mark: [UInt8] = [0, 0, 0, 1]
        if key {
            var sets = 1, i = 0
            while i < sets {
                var start: UnsafePointer<UInt8>?
                var size = 0
                let status = hevc
                    ? CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(format, parameterSetIndex: i, parameterSetPointerOut: &start, parameterSetSizeOut: &size, parameterSetCountOut: &sets, nalUnitHeaderLengthOut: nil)
                    : CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, parameterSetIndex: i, parameterSetPointerOut: &start, parameterSetSizeOut: &size, parameterSetCountOut: &sets, nalUnitHeaderLengthOut: nil)
                guard status == noErr, let from = start else { return }
                out.append(contentsOf: mark)
                out.append(from, count: size)
                i += 1
            }
        }
        // Apple puts a length before each piece. Android wants a mark there.
        var body = [UInt8](repeating: 0, count: CMBlockBufferGetDataLength(block))
        guard CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: body.count, destination: &body) == noErr else { return }
        var at = 0
        while at + 4 <= body.count {
            let length = number(body, at)
            body.replaceSubrange(at..<at + 4, with: mark)
            at += 4 + length
        }
        out.append(contentsOf: body)
        flying.append((count, CACurrentMediaTime()))
        wire.send(Wire.video, out)
    }

    func arrived(_ number: UInt32) {
        flying.removeAll { $0.number <= number }
        if let sample = held { held = nil; picture(sample) }
    }
    func key() { wantsKey = true; if let sample = held { held = nil; encode(sample) } }

    // Sound

    private func sound(_ sample: CMSampleBuffer) {
        guard wire.waiting < 20 else { return } // Late sound is worse than a gap.
        let count = sample.numSamples
        var out = [Int16](repeating: 0, count: count * 2)
        try? sample.withAudioBufferList { list, _ in
            for side in 0..<2 {
                let planar = list.count > 1
                let buffer = list[planar ? side : 0]
                guard let data = buffer.mData?.assumingMemoryBound(to: Float.self) else { return }
                let step = planar ? 1 : max(Int(buffer.mNumberChannels), 1)
                let have = Int(buffer.mDataByteSize) / 4 / step
                let first = planar ? 0 : min(side, step - 1)
                for i in 0..<min(count, have) {
                    let level: Float = max(-1, min(1, data[i * step + first]))
                    out[i * 2 + side] = Int16(level * 32767)
                }
            }
        }
        quiet = out.contains { $0 != 0 } ? 0 : quiet + count
        if quiet < 24_000 { wire.send(Wire.sound, out.withUnsafeBytes { Data($0) }) }
    }
}

_ = NSApplication.shared // ScreenCaptureKit needs the connection to the window server that this makes.
guard comesFromSSH() else { wire.fail("refused"); dispatchMain() }
guard CGPreflightScreenCaptureAccess() else { wire.fail("permission"); dispatchMain() }
let awake = ProcessInfo.processInfo.beginActivity(options: [.userInitiated, .idleDisplaySleepDisabled, .latencyCritical], reason: "A phone shows this screen")
let screen = Screen()

func take(_ count: Int) -> [UInt8] {
    var out = [UInt8](repeating: 0, count: count)
    var at = 0
    while at < count {
        let n = out.withUnsafeMutableBytes { read(connection, $0.baseAddress! + at, count - at) }
        if n <= 0 { exit(0) } // The phone left.
        at += n
    }
    return out
}

Thread.detachNewThread {
    while true {
        switch take(1)[0] {
        case 1:
            let b = take(13)
            let limit = min(4096, max(640, number(b, 9)))
            screen.work.async { screen.start(id: b[0], x: number(b, 1), y: number(b, 5), limit: limit) }
        case 2:
            let b = take(4)
            screen.work.async { screen.arrived(UInt32(bitPattern: Int32(number(b, 0)))) }
        case 3: screen.work.async { screen.key() }
        default: exit(0)
        }
    }
}
dispatchMain()
SWIFT
}

# Pairing code

computer_name() {
    local name=""
    if [ "$SYSTEM" = macos ]; then
        name="$(scutil --get ComputerName 2>/dev/null || true)"
    else
        name="$(hostnamectl --pretty 2>/dev/null || true)"
    fi
    say "${name:-$(uname -n)}"
}

# Prints the MAC address only when the computer is set to wake over the network.
wake_address() {
    local interface
    if [ "$SYSTEM" = macos ]; then
        interface="$(route -n get default 2>/dev/null | awk '$1 == "interface:" { print $2 }')"
        case "$interface" in en*) ;; *) return 0 ;; esac
        pmset -g | awk '$1 == "womp" && $2 == 1 { found = 1 } END { exit !found }' || return 0
        ifconfig "$interface" | awk '$1 == "ether" { print $2 }'
    else
        interface="$(ip route show default | awk '{ for (i = 1; i < NF; i++) if ($i == "dev" && !name) name = $(i + 1) } END { print name }')"
        [ "$(cat "/sys/class/net/$interface/device/power/wakeup" 2>/dev/null)" = enabled ] || return 0
        cat "/sys/class/net/$interface/address"
    fi
}

percent_encode() {
    local byte
    for byte in $(printf '%s' "$1" | od -An -v -tx1); do
        case "$byte" in
            2d | 2e | 5f | 7e | 3[0-9] | 4[1-9a-f] | 5[0-9a] | 6[1-9a-f] | 7[0-9a])
                printf '%b' "\\x$byte"
                ;;
            *) printf '%%%s' "$byte" ;;
        esac
    done
}

# The format is described in docs/pairing-code.md.
pairing_code() {
    local address="$1" screen="$2" port fingerprints fingerprint wake
    port="$(ssh_port)"
    fingerprints="$(host_fingerprints)"
    [ -n "$fingerprints" ] || die "SSH has no Ed25519 or ECDSA host key, which the app needs."
    wake="$(wake_address)"

    printf 'arrow://pair?v=1&name=%s&addr=%s&user=%s&os=%s' \
        "$(percent_encode "$(computer_name)")" "$(percent_encode "$address")" "$(percent_encode "$USER")" "$SYSTEM"
    [ "$port" = 22 ] || printf '&port=%s' "$port"
    [ -z "$screen" ] || printf '&screen=%s' "$screen"
    [ -z "$wake" ] || printf '&mac=%s' "$(percent_encode "$wake")"
    for fingerprint in $fingerprints; do
        printf '&fp=%s' "$(percent_encode "$fingerprint")"
    done
}

# Prints the QR code with block characters for the dark squares.
qr_blocks() {
    if [ "$SYSTEM" = linux ]; then
        printf '%s' "$1" | qrencode -t UTF8i -l L -m 2
        return
    fi
    osascript -l JavaScript - "$1" <<'JXA'
ObjC.import("AppKit");
ObjC.import("CoreImage");

function run([text]) {
    const filter = $.CIFilter.filterWithName("CIQRCodeGenerator");
    filter.setValueForKey($(text).dataUsingEncoding($.NSUTF8StringEncoding), "inputMessage");
    filter.setValueForKey("L", "inputCorrectionLevel");
    const image = $.NSBitmapImageRep.alloc.initWithCIImage(filter.outputImage);
    const size = image.pixelsWide;
    const isDark = (x, y) =>
        x >= 0 && y >= 0 && x < size && y < size && image.colorAtXY(x, y).redComponent < 0.5;

    const lines = [];
    for (let y = -1; y <= size; y += 2) {
        let line = "";
        for (let x = -1; x <= size; x++) {
            line += " ▀▄█"[(isDark(x, y) ? 1 : 0) + (isDark(x, y + 1) ? 2 : 0)];
        }
        lines.push(line);
    }
    return lines.join("\n");
}
JXA
}

# Sets the colors explicitly, because cameras need dark squares on white even in a dark terminal.
show_qr() {
    local line
    qr_blocks "$1" | while IFS= read -r line; do
        printf '\033[38;5;16;48;5;231m%s\033[0m\n' "$line"
    done
}

# Commands

list_changes() {
    say "Arrow setup changes only what is missing:"
    if ssh_is_on; then
        say "  - SSH is already on. Its settings stay as they are."
    else
        [ "$SYSTEM" = macos ] || command -v sshd >/dev/null || say "  - Installs $(ssh_package)"
        say "  - Turns on SSH, now and after a restart"
        say "  - Writes $RULES_FILE, so passwords work only over Tailscale"
    fi
    [ "$SYSTEM" = macos ] && say "  - Creates SSH host keys if there are none"
    [ "$SYSTEM" = macos ] || command -v qrencode >/dev/null || say "  - Installs qrencode, which draws the code"
    [ "$1" != auto ] || say "  - Asks you to turn on screen sharing yourself, if it's off"
    if helper_fits; then
        say "  - Builds Arrow Helper, which sends sound and smooth video through SSH, in"
        say "    $HELPER_DIR"
        say "    and starts it only while a phone shows the screen, with $HELPER_AGENT"
        say "  - Asks you to allow Arrow Helper to record the screen and sound"
        xcode-select -p >/dev/null 2>&1 ||
            say "  - Asks you to install Apple's Command Line Tools, which build it. --undo leaves those."
    fi
    say "  - Notes its changes in $CHANGES_FILE, for --undo"
    say "It opens no firewall port for screen sharing. When you pair, the app adds the phone's"
    say "public key to ~/.ssh/authorized_keys. Your password is needed to change system settings."
}

set_up() {
    local screen="$1" address code
    address="$(find_address)"

    list_changes "$screen"
    confirm "Continue?"
    sudo -v

    if [ "$SYSTEM" = linux ]; then
        command -v systemctl >/dev/null || die "This script needs a Linux system that uses systemd."
        command -v qrencode >/dev/null || install_package qrencode
    fi
    prepare_ssh
    case "$screen" in
        auto) screen="$(find_screen)" ;;
        off) screen="" ;;
        *) port_is_open "${screen#*:}" || warn "Nothing is listening on port ${screen#*:} yet." ;;
    esac
    [ -n "$screen" ] || warn "Screen sharing is off. Everything else in the app still works."

    [ -z "$screen" ] || install_helper

    code="$(pairing_code "$address" "$screen")"
    say ""
    show_qr "$code"
    say ""
    say "Scan this with the Arrow app. If you can't see all of it, make this window taller."
    say "Address:      $address"
    say "Account:      $USER"
    host_fingerprints | sed 's/^/Fingerprint:  /'
}

undo() {
    confirm "Reverse the changes setup made and remove paired phones?"
    sudo -v
    remove_phone_keys

    if ! sudo test -f "$CHANGES_FILE"; then
        say "Setup changed nothing else on this computer."
        return
    fi
    if made_change screen; then
        say "Turn off screen sharing yourself, in the same settings where you turned it on."
        forget screen
    fi
    if made_change helper; then
        remove_helper
        forget helper
    fi
    if made_change ssh; then
        say "Turning off SSH"
        turn_off_ssh
        sudo rm -f "$RULES_FILE"
        forget ssh
    fi
    local package
    for package in "$(ssh_package)" qrencode; do
        if made_change "package $package"; then
            remove_package "$package"
            forget "package $package"
        fi
    done
    say "Done."
}

main() {
    local action=set_up screen=auto
    while [ $# -gt 0 ]; do
        case "$1" in
            --undo) action=undo ;;
            --yes) assume_yes=true ;;
            --screen)
                screen="${2:-}"
                [[ "$screen" =~ ^(off|(vnc|rdp):[1-9][0-9]{0,4})$ ]] ||
                    die "--screen needs vnc:PORT, rdp:PORT or off."
                shift
                ;;
            -h | --help)
                usage
                return
                ;;
            *)
                usage >&2
                exit 2
                ;;
        esac
        shift
    done
    [ "$(id -u)" != 0 ] ||
        die "Run this without sudo, from the account you want to connect to."
    USER="$(id -un)"

    if [ "$action" = undo ]; then undo; else set_up "$screen"; fi
}

main "$@"
