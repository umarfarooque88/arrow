package app.arrow

import kotlinx.serialization.Serializable
import java.net.URLDecoder
import java.util.UUID

@Serializable enum class Platform(val code: String, val label: String) {
    MAC("macos", "Mac"), WINDOWS("windows", "Windows"), LINUX("linux", "Linux")
}

@Serializable enum class ScreenKind { VNC, RDP }
@Serializable data class ScreenMethod(val kind: ScreenKind, val port: Int)

/** [pins] are the SHA-256 fingerprints of the host keys this computer may show. Nothing else is ever trusted. */
@Serializable data class Computer(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val address: String,
    val port: Int = 22,
    val user: String,
    val platform: Platform,
    val screen: ScreenMethod? = null,
    val mac: String? = null,
    val wakeThrough: String? = null,
    val drawing: String = when (platform) {
        Platform.MAC -> "macbook"; Platform.WINDOWS -> "desktop-pc"; Platform.LINUX -> "server"
    },
    val pins: Set<String>,
    val lastSeen: Long? = null,
)

class PairingCodeError(message: String) : Exception(message)

/** Reads the QR code a setup script shows. Same fields as Plugged In's format, under our own scheme. */
fun parsePairingCode(text: String): Computer {
    fun bad(what: String): Nothing = throw PairingCodeError(what)
    val query = text.takeIf { it.length <= 2048 && it.startsWith("arrow://pair?") }?.substringAfter('?')
        ?: bad("This isn’t an Arrow code.")
    val fields = query.split('&').groupBy({ it.substringBefore('=') }) { part ->
        try {
            // Plus is a literal in our codes, but URLDecoder reads it as a space.
            URLDecoder.decode(part.substringAfter('=', "").replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) { bad("This code is damaged.") }
    }
    fun optional(name: String): String? {
        val values = fields[name] ?: return null
        return values.singleOrNull()?.takeIf { it.isNotEmpty() } ?: bad("This code has an invalid “$name”.")
    }
    fun required(name: String) = optional(name) ?: bad("This code has no “$name”.")
    fun <T> check(name: String, value: T?): T = value ?: bad("This code has an invalid “$name”.")

    if (required("v") != "1") bad("This code needs a newer version of Arrow.")
    val pins = fields["fp"].orEmpty().map { check("fp", it.takeIf(::isFingerprint)) }.toSet()
    if (pins.isEmpty()) bad("This code has no “fp”.")
    return Computer(
        name = check("name", required("name").takeIf(::isPrintable)),
        address = check("addr", required("addr").takeIf(::isAddress)),
        port = optional("port")?.let { check("port", parsePort(it)) } ?: 22,
        user = check("user", required("user").takeIf(::isPrintable)),
        platform = required("os").let { os -> check("os", Platform.entries.find { it.code == os }) },
        screen = optional("screen")?.let { check("screen", parseScreen(it)) },
        mac = optional("mac")?.let { check("mac", parseMac(it)) },
        pins = pins,
    )
}

private val FINGERPRINT = Regex("SHA256:[A-Za-z0-9+/]{43}")
fun isFingerprint(text: String) = FINGERPRINT.matches(text)
fun isPrintable(text: String) = text.isNotBlank() && text.length <= 128 && text.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
fun parsePort(text: String): Int? = text.takeIf { it.length <= 5 && it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 1..65535 }
fun parseScreen(text: String): ScreenMethod? {
    val (kind, port) = text.split(':').takeIf { it.size == 2 } ?: return null
    return ScreenMethod(when (kind) { "vnc" -> ScreenKind.VNC; "rdp" -> ScreenKind.RDP; else -> return null }, parsePort(port) ?: return null)
}
fun parseMac(text: String): String? =
    text.takeIf { Regex("[0-9A-Fa-f]{2}([:-][0-9A-Fa-f]{2}){5}").matches(it) }?.replace('-', ':')?.lowercase()
fun isAddress(text: String): Boolean =
    text.length in 1..253 && text[0] != '-' && text[0] != '.' &&
        if (':' in text) text.all { it in "0123456789abcdefABCDEF:." } else text.all { it.code < 128 && (it.isLetterOrDigit() || it in "-._") }
