package app.arrow

import kotlinx.coroutines.runBlocking
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.command.AbstractCommandSupport
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.atomic.AtomicInteger

/** Pins and pairing against a real SSH server on this machine. */
class PinningTest {
    private fun ec(): KeyPair = KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1")); generateKeyPair() }
    private val phone = ec()
    private var hostKey = ec()
    private val port = ServerSocket(0).use { it.localPort }
    private val logins = AtomicInteger()
    @Volatile private var installed: PublicKey? = null
    private var server = start()

    private fun start(): SshServer = SshServer.setUpDefaultServer().apply {
        host = "127.0.0.1"; port = this@PinningTest.port
        keyPairProvider = KeyPairProvider.wrap(hostKey)
        passwordAuthenticator = PasswordAuthenticator { user, password, _ -> logins.incrementAndGet(); user == "ana" && password == "right" }
        publickeyAuthenticator = PublickeyAuthenticator { _, key, _ -> logins.incrementAndGet(); key == installed }
        setCommandFactory { _, line -> object : AbstractCommandSupport(line, null) {
            override fun run() {
                val answer = when {
                    line == DETECT -> "Darwin"
                    "authorized_keys" in line -> { installed = phone.public; "arrow:done" }
                    else -> "echo " + line
                }
                outputStream.write("$answer\n".toByteArray()); outputStream.flush(); onExit(0)
            }
        } }
        start()
    }
    @After fun stop() { server.stop(true) }
    private fun computer(vararg pins: String) = Computer(name = "Mac", address = "127.0.0.1", port = port, user = "ana", platform = Platform.LINUX, pins = pins.toSet())

    @Test fun pairsAndThenLogsInWithTheKeyAlone() {
        val seen = Ssh.readFingerprint("127.0.0.1", port)
        assertEquals(fingerprint(hostKey.public), seen); assertEquals("Reading a fingerprint must not log in", 0, logins.get())
        val paired = Ssh.pair(computer(seen), "right".toCharArray(), phone, detect = true)
        assertEquals(Platform.MAC, paired.platform)
        val computers = SshComputers({ ByteArray(0) }) { phone }
        assertTrue(runBlocking { computers.run(paired, Script(Platform.MAC, "hi")) }.text.startsWith("echo /bin/sh -c"))
        assertTrue(computers.isConnected(paired)); computers.disconnect(paired.id)
    }
    @Test fun wrongPasswordInstallsNothing() {
        assertThrows(LoginRefused::class.java) { Ssh.pair(computer(fingerprint(hostKey.public)), "wrong".toCharArray(), phone, false) }
        assertNull(installed); assertEquals("One password, one attempt", 1, logins.get())
    }
    @Test fun stopsBeforeSendingAnythingWhenTheIdentityChanges() {
        val pinned = computer(fingerprint(hostKey.public))
        server.stop(true); hostKey = ec(); server = start()
        assertThrows(IdentityChanged::class.java) { Ssh.withKey(pinned, phone) }
        val e = assertThrows(IdentityChanged::class.java) { Ssh.pair(pinned, "right".toCharArray(), phone, false) }
        assertEquals(fingerprint(hostKey.public), e.seen); assertEquals("No key or password may be offered", 0, logins.get())
    }
    @Test fun trustsNothingWithoutAPin() { assertThrows(IdentityChanged::class.java) { Ssh.withKey(computer(), phone) } }
    @Test fun saysWhenNobodyAnswers() { server.stop(true); assertThrows(Unreachable::class.java) { Ssh.withKey(computer("x"), phone) } }
    @Test fun readsEd25519KeysUnderAnyName() {
        // The key and fingerprint are what ssh-keygen prints for it. Android 17 calls such keys something else than Java does.
        val line = "AAAAC3NzaC1lZDI1NTE5AAAAIKMJrfVXW53VkKLIvXP1vDyHiTso+yge6lKD7Q0zyhds"
        val encoded = java.util.Base64.getDecoder().decode("MCowBQYDK2VwAyEA") + java.util.Base64.getDecoder().decode(line).takeLast(32)
        val key = object : PublicKey { override fun getAlgorithm() = "1.3.101.112"; override fun getFormat() = "X.509"; override fun getEncoded() = encoded }
        assertEquals("SHA256:0tX1kpOk7dBSYgOD0uw2bT/fA11ei3TP8HLVq1Hwjwo", fingerprint(key))
    }
    @Test fun quotesForEachShell() {
        assertEquals("'a'\\''b'", shQuote("a'b")); assertEquals("'a''b\u2019\u2019'", psQuote("a'b\u2019"))
    }
}
