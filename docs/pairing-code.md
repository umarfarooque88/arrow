# The pairing code

The setup scripts show a QR code with one line of text:

```
arrow://pair?v=1&name=Studio&addr=100.64.0.7&user=sam&os=macos&screen=vnc:5900&fp=SHA256%3A...
```

Values are percent-encoded. A plus sign is a plus sign, not a space. The whole text is at most 2048 characters.

| Field | Needed | Meaning |
|---|---|---|
| `v` | yes | Always `1` |
| `name` | yes | What the app calls the computer |
| `addr` | yes | Its Tailscale address or name |
| `user` | yes | The account to log in to |
| `os` | yes | `macos`, `windows` or `linux` |
| `fp` | yes, may repeat | SHA-256 fingerprint of an SSH host key, as `ssh-keygen -l` prints it |
| `port` | no | The SSH port, when it isn't 22 |
| `screen` | no | `vnc:PORT` or `rdp:PORT` on the computer itself |
| `mac` | no | Hardware address for waking it |

A field that is missing, repeated or invalid makes Arrow refuse the whole code. The code holds no password or key. The fingerprint is what makes pairing safe, so the code has to come from the computer's own screen.
