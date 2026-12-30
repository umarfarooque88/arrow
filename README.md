# Arrow

Reach and control your own Mac, Windows and Linux computers from an Android phone, over [Tailscale](https://tailscale.com) and SSH.

- **Screen**: tap, trackpad, scroll, zoom, full keyboard, shared clipboard, several monitors. Sound from Macs and Windows PCs.
- **Terminal**: a list of commands and their output, or a full interactive shell.
- **Files**: browse, search, preview, upload and download.
- **Manage**: load, memory, storage and battery, processes, power, saved commands.
- **Wake**: wake a sleeping computer through another one on the same network.
- **Notifications**: a new version, a computer that stops answering or comes back, a finished transfer or command.

There is no Arrow account, no server of ours and no telemetry.

## Install

1. Download `arrow.apk` from the [latest release](https://github.com/umarfarooque88/arrow/releases/latest) and open it on the phone. Android asks you to allow installing from your browser.
2. Install Tailscale on the phone and on each computer, and sign in with the same account.
3. Open Arrow, tap **Add a computer**, and send the setup file to the computer.

Arrow needs Android 11 or newer, because from that version a key in the phone's secure hardware can ask for "fingerprint or screen lock" and stay usable for a few minutes. When a newer version is out, Arrow offers it.

**Look around with sample computers** on the first page shows everything without a computer or a network.

## Set up a computer

Send the setup file from the app, or download it from the [latest release](https://github.com/umarfarooque88/arrow/releases/latest). It lists every change before it makes any, and ends with a QR code to scan with Arrow. If Windows says it protected your PC, that is because the file was downloaded: choose **More info**, then **Run anyway**.

| Computer | Run |
|---|---|
| Mac | `bash setup.sh` |
| Linux with systemd | `bash setup.sh` |
| Windows 10 or 11 | double-click `Arrow-Setup.bat` |

It turns on SSH, and screen sharing where the system has it. On Windows Home it installs TightVNC. On a Mac it can add Arrow Helper, a small program built on the Mac itself, for video and sound. It never opens a firewall port for screen sharing. To take it all back, run it again with `--undo` (Mac, Linux) or `Arrow-Setup.bat -Undo` (Windows).

What works for the screen today:

| | Picture | Sound |
|---|---|---|
| Mac | yes | yes, with Arrow Helper |
| Windows Home | yes, through TightVNC | yes, nothing to install |
| Windows Pro | not yet: Remote Desktop is planned. `Arrow-Setup.bat -Screen Vnc` uses TightVNC instead | yes, with TightVNC |
| Linux | VNC servers only, little tested. GNOME's Remote Desktop is planned | yes, with PulseAudio or PipeWire, while a screen is open |

## How it is protected

- The phone's SSH key is made in the Android Keystore, can't be copied out, and needs your fingerprint, face or screen lock.
- The QR code carries the fingerprint of the computer's SSH key. If the computer ever shows another one, Arrow stops before sending anything.
- The screen travels inside SSH. Its port is never open to a network.
- Saved screen passwords are encrypted with a second Keystore key. Nothing is included in Android backups.

### What it doesn't protect against

- Someone who can unlock your phone can use Arrow.
- Someone who controls the computer sees and changes whatever they like on it, including what Arrow shows.
- Anyone in your tailnet can reach a computer's SSH port and try to log in. Limit that with Tailscale's access rules.
- The setup file and the QR code must reach the computer and the phone unchanged. Send them yourself.
- Releases are signed with one key. Android accepts an update only with that key, but you trust whoever holds it.

### What Arrow sends, and to whom

It talks to your computers, and to GitHub: about once a day, and every few minutes while it is open, it asks for the newest version. That request says nothing about you or your computers, but GitHub sees your IP address, as with any website.

## When something doesn't work

| What you see | What to do |
|---|---|
| Out of reach, for every computer | Tailscale is off on the phone. Open it and check that it says Connected. |
| Out of reach, for one computer | Wake it, and check Tailscale there. |
| Needs pairing again | The computer no longer accepts the phone's key. Run the setup file and scan again. |
| Identity changed | Did you reinstall the computer? Then pair again. If not, don't connect. |
| Windows Update can't install OpenSSH | `Arrow-Setup.bat` then installs Microsoft's own package through winget. |
| No sound from a Mac | Allow Arrow Helper under Privacy & Security, Screen & System Audio Recording. |
| No notifications | Tap **Notifications** at the bottom of the first page. Some phones also put apps to sleep: set Arrow's battery use to Unrestricted. |

Arrow looks for computers about every 15 minutes, the shortest Android allows, so a notice can come late.

## Build it

You need JDK 17 and the Android SDK.

```
./gradlew testDebugUnitTest assembleRelease
```

Add `-Pquick` to skip shrinking. A debug build installs next to the released app. Your own release build has another key, so remove the released app first.

Making a release is described in [docs/releasing.md](docs/releasing.md), the QR code in [docs/pairing-code.md](docs/pairing-code.md).

## License

[MIT](LICENSE). Arrow contains and adapts other people's work, listed in [THIRD_PARTY.md](THIRD_PARTY.md).
