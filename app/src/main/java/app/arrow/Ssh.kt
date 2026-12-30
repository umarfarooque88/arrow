package app.arrow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import com.hierynomus.sshj.key.KeyAlgorithms
import com.hierynomus.sshj.transport.cipher.ChachaPolyCiphers
import com.hierynomus.sshj.transport.cipher.GcmCiphers
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.keyprovider.KeyPairWrapper
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive
import net.schmizz.sshj.userauth.method.AuthPassword
import net.schmizz.sshj.userauth.method.PasswordResponseProvider
import net.schmizz.sshj.userauth.password.PasswordUtils
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Security
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory

class IdentityChanged(val seen: String) : IOException("Its identity changed, so Arrow stopped before sending anything.")
class LoginRefused : IOException("The computer refused the login.")
class Unreachable(cause: Throwable) : IOException("Can’t reach the computer.", cause)
/** Something answered, but no secure connection came of it. That is not the same as being out of reach. */
class HandshakeFailed(cause: Throwable) : IOException("It answered, but the secure connection failed: ${generateSequence(cause) { it.cause }.last().let { it.message ?: it.javaClass.simpleName }}", cause)
class Locked : IOException("Unlock Arrow first.")
class TookTooLong(seconds: Int) : IOException("Not finished after ${seconds / 60} minutes. It may still be running. Use the full terminal for long commands.")
class TooLong : IOException("This command is too long for Windows.")

fun fingerprint(key: PublicKey): String = "SHA256:" + Base64.getEncoder().withoutPadding()
    .encodeToString(MessageDigest.getInstance("SHA-256").digest(blob(key)))
/** The key as SSH sends it. Android 17 has its own Ed25519 keys under a name sshj doesn't know, so those are told by their standard encoding. */
private fun blob(key: PublicKey): ByteArray {
    val encoded = key.encoded
    if (encoded != null && encoded.size == ED25519.size + 32 && encoded.copyOf(ED25519.size).contentEquals(ED25519))
        return Buffer.PlainBuffer().putString("ssh-ed25519").putString(encoded.copyOfRange(ED25519.size, encoded.size)).compactData
    return Buffer.PlainBuffer().putPublicKey(key).compactData
}
private val ED25519 = Base64.getDecoder().decode("MCowBQYDK2VwAyEA")
fun authorizedKeyLine(key: PublicKey, label: String) =
    "${KeyType.fromKey(key)} ${Base64.getEncoder().encodeToString(blob(key))} $label"

/** SSH calls this before the phone offers a key or password. There is no way to continue past a false. */
class PinnedHost(private val pins: Set<String>) : HostKeyVerifier {
    @Volatile var seen: String? = null
    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean =
        fingerprint(key).also { seen = it } in pins
    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()
}

object Ssh {
    init {
        // Android's own provider goes first: it does AES in hardware, and it alone can use the Keystore key.
        // Android's cut-down Bouncy Castle has no X25519, so the full one takes its place at the end.
        Security.removeProvider("BC")
        Security.addProvider(BouncyCastleProvider())
        SecurityUtils.setRegisterBouncyCastle(false)
    }

    private val config = DefaultConfig().apply {
        // Hardware AES first. It is the fastest choice on every phone this app runs on.
        cipherFactories = listOf(GcmCiphers.AES128GCM(), GcmCiphers.AES256GCM(), ChachaPolyCiphers.CHACHA_POLY_OPENSSH()) +
            cipherFactories.filter { it.name.endsWith("-ctr") }
        // Only the key types the setup scripts print. Any other type would look like a changed identity.
        keyAlgorithms = listOf(KeyAlgorithms.EdDSA25519(), KeyAlgorithms.ECDSASHANistp256(),
            KeyAlgorithms.ECDSASHANistp384(), KeyAlgorithms.ECDSASHANistp521())
        keepAliveProvider = KeepAliveProvider.KEEP_ALIVE
    }

    /** Sends every key press at once instead of waiting to fill a packet. */
    private object NoDelay : SocketFactory() {
        override fun createSocket() = Socket().apply { tcpNoDelay = true }
        override fun createSocket(h: String?, p: Int) = throw UnsupportedOperationException()
        override fun createSocket(h: String?, p: Int, l: java.net.InetAddress?, lp: Int) = throw UnsupportedOperationException()
        override fun createSocket(h: java.net.InetAddress?, p: Int) = throw UnsupportedOperationException()
        override fun createSocket(h: java.net.InetAddress?, p: Int, l: java.net.InetAddress?, lp: Int) = throw UnsupportedOperationException()
    }

    private fun connect(address: String, port: Int, host: PinnedHost): SSHClient {
        val client = SSHClient(config)
        client.setSocketFactory(NoDelay)
        client.connectTimeout = 8_000
        client.addHostKeyVerifier(host)
        client.connection.keepAlive.keepAliveInterval = 10
        try { client.connect(address, port) } catch (e: IOException) {
            client.close()
            throw if (host.seen != null) IdentityChanged(host.seen!!) else if (e is net.schmizz.sshj.common.SSHException) HandshakeFailed(e) else Unreachable(e)
        }
        return client
    }

    /** Asks a computer who it is and hangs up. It sends no user name, key or password. */
    fun readFingerprint(address: String, port: Int): String {
        val host = PinnedHost(emptySet())
        try { connect(address, port, host).close() } catch (e: IdentityChanged) { return e.seen }
        throw IllegalStateException("A host without pins was trusted")
    }

    fun withKey(computer: Computer, keys: KeyPair): SSHClient {
        val client = connect(computer.address, computer.port, PinnedHost(computer.pins))
        try { client.authPublickey(computer.user, KeyPairWrapper(keys)) } catch (e: IOException) {
            client.close()
            val causes = generateSequence<Throwable>(e) { it.cause }
            if (causes.any { it.javaClass.simpleName == "UserNotAuthenticatedException" }) throw Locked()
            throw if (e is UserAuthException) LoginRefused() else Unreachable(e)
        }
        return client
    }

    private fun withPassword(computer: Computer, password: CharArray): SSHClient {
        val client = connect(computer.address, computer.port, PinnedHost(computer.pins))
        try {
            try { client.auth(computer.user, AuthPassword(PasswordUtils.createOneOff(password.copyOf()))) } catch (e: UserAuthException) {
                // Some computers take passwords only as an answer to a question. Don't try a wrong password twice.
                if (client.userAuth.allowedMethods.let { "password" in it || "keyboard-interactive" !in it }) throw e
                client.auth(computer.user, AuthKeyboardInteractive(PasswordResponseProvider(PasswordUtils.createOneOff(password.copyOf()))))
            }
        } catch (e: IOException) {
            client.close()
            throw if (e is UserAuthException) LoginRefused() else Unreachable(e)
        }
        return client
    }

    /**
     * Logs in with the password, adds the phone's key, and proves that the key works on its own. The caller saves the
     * computer, and with it the pins, only after this returns.
     */
    fun pair(computer: Computer, password: CharArray, keys: KeyPair, detect: Boolean): Computer {
        var paired = computer
        withPassword(computer, password).use { client ->
            if (detect) {
                val platform = parsePlatform(run(client, DETECT, null).text)
                paired = Computer(id = computer.id, name = computer.name, address = computer.address, port = computer.port,
                    user = computer.user, platform = platform, pins = computer.pins,
                    screen = if (platform == Platform.MAC) ScreenMethod(ScreenKind.VNC, 5900) else null)
            }
            val script = installKeyScript(paired.platform, authorizedKeyLine(keys.public, KEY_LABEL))
            if ("arrow:done" !in run(client, script.line, null).lines) throw IOException("The computer couldn’t save this phone’s key.")
        }
        withKey(paired, keys).close()
        return paired
    }

    /** For a computer that already has this phone's key, from its setup file. */
    fun pair(computer: Computer, keys: KeyPair): Computer { withKey(computer, keys).close(); return computer }

    fun run(client: SSHClient, line: String, input: ByteArray?): Output = client.startSession().use { session ->
        val command = session.exec(line)
        command.outputStream.use { if (input != null) it.write(input) }
        val text = command.inputStream.readAtMost(LIMIT); val error = command.errorStream.readAtMost(LIMIT)
        command.join()
        Output(text, error, command.exitStatus)
    }

    /** A computer could answer forever, so stop reading at some point. */
    private const val LIMIT = 8 shl 20
    private fun InputStream.readAtMost(limit: Int): String {
        val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(32 shl 10)
        while (true) {
            val n = read(buffer); if (n < 0) return out.toString("UTF-8")
            out.write(buffer, 0, n)
            if (out.size() > limit) throw IOException("The answer was too long.")
        }
    }
}

/** What the screens use to reach a computer. The demo has its own. */
interface Computers {
    suspend fun run(computer: Computer, script: Script): Output
    suspend fun isReachable(computer: Computer): Boolean
    fun isConnected(computer: Computer): Boolean
    fun disconnect(id: String)
    /** Runs an interactive shell until it ends or the caller is cancelled. */
    suspend fun shell(computer: Computer, session: TerminalSession)
    suspend fun files(computer: Computer): FileStore
    /** Connects to the shared screen. Call it off the main thread. */
    suspend fun screen(computer: Computer): ScreenEngine
    /** The way to Arrow's own small program there, which sends sound, and from a Mac video. `null` where there is none. */
    suspend fun live(computer: Computer): Tunnel? = null
}

/** A Mac shares all its monitors as one wide picture and doesn't say where each begins. AppKit does. It counts upwards from the main one, which comes first. */
private const val MAC_MONITORS = "osascript -l JavaScript -e 'ObjC.import(\"AppKit\"); var s = $.NSScreen.screens, o = []; for (var i = 0; i < s.count; i++) { var f = s.objectAtIndex(i).frame; o.push([f.origin.x, f.origin.y, f.size.width, f.size.height, s.objectAtIndex(i).backingScaleFactor].map(Math.round).join(\" \")) } o.join(\"\\n\")'"
fun macMonitors(answer: String): List<Monitor> {
    val all = answer.trim().lines().map { line -> line.trim().split(" ").mapNotNull { it.toIntOrNull() } }.filter { it.size == 5 && it[2] > 0 && it[3] > 0 && it[4] in 1..4 }
    val height = all.firstOrNull()?.get(3) ?: return emptyList()
    return all.mapIndexed { i, (x, y, w, h, density) -> Monitor(x, height - y - h, w, h, i == 0, density.toFloat()) }
}

/** Keeps one warm connection per computer, so opening anything costs one trip and not a whole login. */
class SshComputers(private val windowsSound: () -> ByteArray, private val keys: () -> KeyPair) : Computers {
    private class Slot { val mutex = Mutex(); @Volatile var client: SSHClient? = null; var files: SftpFiles? = null }
    private val slots = ConcurrentHashMap<String, Slot>()

    suspend fun client(computer: Computer): SSHClient {
        val slot = slots.getOrPut(computer.id) { Slot() }
        slot.client?.takeIf { it.isConnected && it.isAuthenticated }?.let { return it }
        return slot.mutex.withLock {
            slot.client?.takeIf { it.isConnected && it.isAuthenticated }
                ?: withContext(Dispatchers.IO) { Ssh.withKey(computer, keys()) }.also { slot.client = it }
        }
    }

    override suspend fun files(computer: Computer): FileStore {
        val client = client(computer); val slot = slots.getOrPut(computer.id) { Slot() }
        return synchronized(slot) { slot.files?.takeIf { it.client === client } ?: SftpFiles(client, computer.platform).also { slot.files = it } }
    }

    override suspend fun screen(computer: Computer): ScreenEngine {
        val method = computer.screen ?: throw NoScreen()
        if (method.kind == ScreenKind.RDP) throw ScreenProblem("Arrow can’t show Remote Desktop yet.")
        // Windows tries only the first address of "localhost", which is ::1, where TightVNC doesn't listen.
        // The port is opened by the computer itself, through SSH. Nothing listens on the phone or the network.
        val client = client(computer)
        val direct = try { client.newDirectConnection(if (computer.platform == Platform.WINDOWS) "127.0.0.1" else "localhost", method.port) } catch (e: net.schmizz.sshj.connection.channel.OpenFailException) {
            throw if (e.reason == net.schmizz.sshj.connection.channel.OpenFailException.Reason.ADMINISTRATIVELY_PROHIBITED) ScreenProblem("The SSH server on ${computer.name} doesn’t allow tunnels. AllowTcpForwarding is off there.") else NoScreen() }
        return VncEngine(Tunnel(direct.inputStream, direct.outputStream) { Thread { runCatching { direct.close() } }.start() }) { if (computer.platform == Platform.MAC) macMonitors(Ssh.run(client, MAC_MONITORS, null).text) else emptyList() }
    }

    override suspend fun live(computer: Computer): Tunnel? {
        val session = client(computer).startSession(); val windows = computer.platform == Platform.WINDOWS
        // On a Mac the program listens only on a file in the owner's own folder, which this connects to.
        val command = try { session.exec(if (windows) WINDOWS_SOUND.line else if (computer.platform == Platform.LINUX) LINUX_SOUND.line else "exec nc -U \"\$HOME/Library/Application Support/Arrow/socket\" 2>/dev/null").also { if (windows) { it.outputStream.write(Base64.getEncoder().encode(windowsSound()) + 10); it.outputStream.flush() } } } catch (e: IOException) { session.close(); throw e }
        return Tunnel(command.inputStream, command.outputStream) { runCatching { session.close() } }
    }

    override suspend fun shell(computer: Computer, session: TerminalSession) {
        val client = client(computer)
        withContext(Dispatchers.IO) {
            client.startSession().use { ssh ->
                // Without this a Mac's shell doesn't know the terminal shows more than English.
                if (computer.platform == Platform.MAC) try { ssh.setEnvVar("LANG", "en_US.UTF-8") } catch (_: ConnectionException) {}
                val size = session.emulator.dimensions
                ssh.allocatePTY("xterm-256color", size.columns, size.rows, 0, 0, emptyMap())
                val shell = ssh.startShell()
                session.connected = true
                val writer = launch {
                    for (item in session.input) when (item) {
                        is ToShell.Keys -> { shell.outputStream.write(item.bytes); shell.outputStream.flush() }
                        is ToShell.Size -> shell.changeWindowDimensions(item.columns, item.rows, 0, 0)
                    }
                }
                try {
                    runInterruptible {
                        val buffer = ByteArray(32 shl 10)
                        while (true) { val n = shell.inputStream.read(buffer); if (n < 0) break; session.show(buffer, n) }
                    }
                } finally { writer.cancel() }
            }
        }
    }

    override suspend fun run(computer: Computer, script: Script): Output = client(computer).let { client ->
        if (computer.platform == Platform.WINDOWS && script.line.length > 8_000) throw TooLong()
        try {
            withTimeout(script.seconds * 1000L) { runInterruptible(Dispatchers.IO) { Ssh.run(client, script.line, script.input) } }
        } catch (e: TimeoutCancellationException) {
            // The owner's own command may just be slow. Arrow's never are, so then the connection is dead.
            if (script.seconds > 60) throw TookTooLong(script.seconds)
            disconnect(computer.id); throw Unreachable(e)
        }
    }

    /** Opens the SSH port and closes it again, without sending anything. */
    override suspend fun isReachable(computer: Computer): Boolean = isConnected(computer) || withContext(Dispatchers.IO) {
        try { Socket().use { it.connect(InetSocketAddress(computer.address, computer.port), 4_000) }; true } catch (_: IOException) { false }
    }

    override fun isConnected(computer: Computer) = slots[computer.id]?.client?.let { it.isConnected && it.isAuthenticated } == true
    override fun disconnect(id: String) { slots.remove(id)?.client?.let { Thread { runCatching { it.close() } }.start() } }
}
