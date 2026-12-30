# Work by other people

The full license texts are in [app/src/main/assets/licenses](app/src/main/assets/licenses), and in the app under Licenses.

Adapted code:

| Project | License | Used for |
|---|---|---|
| [Plugged In](https://github.com/TimBlazic/PluggedIn), Tim Blažič | MIT | The setup scripts, the pairing code, the terminal's output filter, VNC |
| remotex, Andrew Chen | MIT | The format of Apple's screen tiles, through Plugged In |

Libraries and fonts in the app:

| Project | License |
|---|---|
| AndroidX, Kotlin | Apache 2.0 |
| ConnectBot Terminal | Apache 2.0 |
| sshj | Apache 2.0 |
| ZXing | Apache 2.0 |
| libvterm | MIT |
| SLF4J | MIT |
| Bouncy Castle | Bouncy Castle Licence (MIT) |
| IBM Plex Mono, Manrope (also, reduced and renamed, in `Arrow-Setup.bat`) | SIL Open Font License |

The Windows setup installs TightVNC (GPL) and, when needed, Microsoft's OpenSSH from their own publishers through winget. Arrow doesn't contain them.
