package app.arrow

import android.app.Activity
import android.app.Application
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

class ArrowApp : Application() { override fun onCreate() { super.onCreate(); Notices.prepare(this) } }

sealed interface Status {
    data object Checking : Status
    data class On(val health: Health?) : Status
    data object Asleep : Status
    data object Unreachable : Status
    data object Waking : Status
    data object Changed : Status
    data object Refused : Status
}

sealed interface Route {
    data object Home : Route
    data object Scan : Route
    data class Address(val address: String = "", val user: String = "", val port: String = "22") : Route
    data class Fingerprint(val computer: Computer) : Route
    /** [detect] is set after typing an address, because only a code says which system it is. */
    data class Password(val computer: Computer, val detect: Boolean) : Route
    data class Done(val id: String) : Route
    data class Detail(val id: String) : Route
    data class CantReach(val computer: Computer) : Route
    data class Changed(val computer: Computer) : Route
    data class Terminal(val id: String) : Route
    data class FullTerminal(val id: String) : Route
    data class Files(val id: String) : Route
    data class Screen(val id: String) : Route
    data class Preview(val id: String, val file: RemoteFile) : Route
    data class Processes(val id: String) : Route
    data class Power(val id: String) : Route
    data class Commands(val id: String) : Route
    data class EditCommand(val id: String, val command: SavedCommand?) : Route
    data class Wake(val id: String) : Route
    data class Look(val id: String) : Route
    data class Edit(val id: String) : Route
    data object Licenses : Route
    data object Update : Route
    data class License(val name: String, val file: String) : Route
}

class AppModel(app: Application) : AndroidViewModel(app) {
    private val store = Store(app.noBackupFilesDir)
    private var real: Saved = store.load()
    private val ssh = SshComputers({ app.assets.open("windows-sound.cs").use { it.readBytes() } }) { DeviceKey.pair() }
    private val demoComputers = DemoComputers()

    var demo by mutableStateOf(false); private set
    var saved by mutableStateOf(real); private set
    init { java.io.File(app.cacheDir, "shared").deleteRecursively(); java.io.File(app.cacheDir, "preview").deleteRecursively() }
    val statuses = mutableStateMapOf<String, Status>()
    val stack = mutableStateListOf<Route>(Route.Home)
    /** Shown before Home when there are computers and the key is locked. */
    var locked by mutableStateOf(false); private set
    var unlockProblem by mutableStateOf<String?>(null); private set
    var busy by mutableStateOf<String?>(null); private set
    var problem by mutableStateOf<String?>(null)
    var activity = WeakReference<Activity>(null)
    val computers: Computers get() = if (demo) demoComputers else ssh
    private val unlocking = Mutex()

    fun go(route: Route) { problem = null; stack.add(route) }
    fun back() { problem = null; if (stack.size > 1) stack.removeAt(stack.lastIndex) }
    fun home() { problem = null; stack.clear(); stack.add(Route.Home) }
    fun find(id: String) = saved.computers.find { it.id == id }

    private fun update(change: (Saved) -> Saved) {
        saved = change(saved)
        if (!demo) { real = saved; store.save(saved) }
    }

    fun showDemo(on: Boolean) {
        demo = on; saved = if (on) DemoComputers.SAVED else real
        terminals.values.forEach { it.close() }; terminals.clear(); transcripts.clear(); fileModels.values.forEach { it.close() }; fileModels.clear()
        statuses.clear(); locked = false; home(); refresh()
    }

    fun start() = viewModelScope.launch {
        if (!demo && saved.computers.isNotEmpty() && withContext(Dispatchers.IO) { DeviceKey.state() } == DeviceKey.State.LOCKED &&
            saved.computers.none { ssh.isConnected(it) }) { locked = true; unlock() } else refresh()
    }

    fun unlock(): kotlinx.coroutines.Job = viewModelScope.launch { if (ensureUnlocked()) { locked = false; refresh() } }

    private suspend fun ensureUnlocked(): Boolean = unlocking.withLock {
        val app = getApplication<Application>()
        if (!DeviceKey.hasScreenLock(app)) { unlockProblem = "Set a screen lock on this phone first. It protects your computers."; return false }
        when (withContext(Dispatchers.IO) { DeviceKey.state() }) {
            DeviceKey.State.READY -> { unlockProblem = null; true }
            DeviceKey.State.INVALID -> {
                withContext(Dispatchers.IO) { DeviceKey.replace() }
                unlockProblem = "Android removed Arrow’s key, because the screen lock changed. Pair your computers again."; false
            }
            DeviceKey.State.LOCKED -> { unlockProblem = activity.get()?.let { DeviceKey.unlock(it) } ?: if (activity.get() == null) "Open Arrow to unlock it." else null; unlockProblem == null }
        }
    }

    /** Checks every computer at once. This also logs in to each one, so that opening it later is instant. */
    fun refresh() = viewModelScope.launch { saved.computers.map { c -> launch { check(c) } }.joinAll() }

    suspend fun check(c: Computer) {
        if (c.id in waking) return
        if (statuses[c.id] == null) statuses[c.id] = Status.Checking
        statuses[c.id] = try {
            val computers = computers
            if (!computers.isReachable(c)) if (c.mac != null) Status.Asleep else Status.Unreachable
            else if (demo || computers.isConnected(c) || withContext(Dispatchers.IO) { DeviceKey.state() } == DeviceKey.State.READY) {
                val health = parseHealth(c.platform, computers.run(c, healthScript(c.platform)))
                if (!demo) real.computers.find { it.id == c.id }?.let { old ->
                    if (System.currentTimeMillis() - (old.lastSeen ?: 0) > 60_000) change(old.id) { it.copy(lastSeen = System.currentTimeMillis()) }
                }
                Status.On(health)
            } else (statuses[c.id] as? Status.On) ?: Status.On(null)
        } catch (e: CancellationException) { throw e
        } catch (_: IdentityChanged) { Status.Changed
        } catch (_: LoginRefused) { Status.Refused
        } catch (_: UnexpectedOutput) { Status.On(null)
        } catch (_: Locked) { Status.On(null)
        } catch (_: java.io.IOException) { if (c.mac != null) Status.Asleep else Status.Unreachable }
    }

    fun open(c: Computer) {
        when (statuses[c.id]) {
            Status.Changed -> go(Route.Changed(c))
            Status.Unreachable, Status.Asleep -> go(Route.CantReach(c))
            else -> {
                go(Route.Detail(c.id)); update { it.copy(lastUsed = c.id) }
                viewModelScope.launch { if (demo || ssh.isConnected(c) || ensureUnlocked()) check(c) }
            }
        }
    }

    // Terminal

    val terminals = mutableStateMapOf<String, TerminalSession>()
    private val transcripts = mutableMapOf<String, Transcript>()
    fun transcript(id: String) = transcripts.getOrPut(id) { Transcript() }

    /** Asks for the fingerprint only when a new login needs it. */
    private suspend fun ready(c: Computer) { if (!demo && !ssh.isConnected(c) && !ensureUnlocked()) throw Locked() }

    fun openTerminal(c: Computer) {
        if (c.id in terminals) return
        terminals[c.id] = TerminalSession(viewModelScope, c) { ready(c); computers.shell(c, it) }
    }
    fun closeTerminal(id: String) { terminals.remove(id)?.close() }

    /** One at a time, because the next command may depend on the folder this one ends in. */
    fun runCommand(c: Computer, text: String, folder: String? = null) {
        val log = transcript(c.id); val command = text.trim()
        if (command.isEmpty() || log.running) return
        val entry = Transcript.Entry(command); log.entries.add(entry)
        log.job = viewModelScope.launch {
            try {
                ready(c)
                val script = CommandScript(command, folder ?: log.folder, c.platform)
                val result = Notices.working(getApplication()) { computers.run(c, script.script) }
                val (printed, endedIn) = script.read(result.text + result.error)
                if (endedIn != null) log.folder = endedIn
                val output = plainOutput(printed)
                entry.output = output.takeLast(20_000)
                entry.note = listOfNotNull("Only the end is shown.".takeIf { output.length > 20_000 },
                    result.status?.takeIf { it != 0 }?.let { "Ended with status $it" }, "No output".takeIf { output.isEmpty() && result.status == 0 }).joinToString(" ").ifEmpty { null }
            } catch (e: CancellationException) { entry.note = "Stopped waiting. It may still be running."; throw e
            } catch (e: Exception) { entry.note = explain(e, c.name) } finally { entry.running = false }
            Notices.show(getApplication(), Notice.COMMAND, c.id, "A command on ${c.name} has ended", command.lineSequence().first().take(80) + (entry.note?.let { "\n$it" } ?: ""))
        }
    }
    fun stopCommand(id: String) { transcript(id).job?.cancel() }

    // Manage

    fun change(id: String, how: (Computer) -> Computer) = update { s -> s.copy(computers = s.computers.map { if (it.id == id) how(it) else it }) }
    /** Changes how a computer is reached. Its pins stay, so another computer at the new address is refused. */
    fun reconnect(id: String, how: (Computer) -> Computer) {
        closeTerminal(id); fileModels.remove(id)?.close(); ssh.disconnect(id); change(id, how); find(id)?.let { viewModelScope.launch { check(it) } }
    }
    fun commands(c: Computer) = saved.commands.filter { it.computer == null || it.computer == c.id }
    fun saveCommand(command: SavedCommand) = update { s -> s.copy(commands = s.commands.filter { it.id != command.id } + command) }
    fun deleteCommand(id: String) = update { s -> s.copy(commands = s.commands.filter { it.id != id }) }

    /** Runs [block] once the computer may be used. Returns what went wrong. */
    suspend fun attempt(c: Computer, block: suspend () -> String?): String? = try { ready(c); block() } catch (e: CancellationException) { throw e } catch (e: Exception) { explain(e, c.name) }
    suspend fun ask(c: Computer, script: Script): Reply { var reply: Reply? = null; val problem = attempt(c) { reply = readReply(computers.run(c, script), c.name); null }; return reply ?: Reply(problem) }
    /** The computer is going away, so its old connection is worth nothing. */
    fun leftFor(c: Computer, action: PowerAction) { if (!demo) { closeTerminal(c.id); ssh.disconnect(c.id) }; statuses[c.id] = if (action == PowerAction.SLEEP && c.mac != null) Status.Asleep else Status.Unreachable }

    private val waking = mutableStateMapOf<String, kotlinx.coroutines.Job>()
    var wakeNote by mutableStateOf<String?>(null)
    fun wake(c: Computer) {
        val mac = c.mac ?: return; val through = find(c.wakeThrough ?: "")
        if (through == null) { wakeNote = "Pick the computer that wakes ${c.name} first."; return }
        if (c.id in waking) return
        wakeNote = "Waking ${c.name} through ${through.name}"; statuses[c.id] = Status.Waking
        waking[c.id] = viewModelScope.launch {
            var awake = false
            try {
                val problem = ask(through, wakeScript(through.platform, mac)).problem
                if (problem != null) wakeNote = problem else {
                    // Waking and finding the network again takes some computers more than a minute.
                    awake = kotlinx.coroutines.withTimeoutOrNull(120_000) { while (!computers.isReachable(c)) kotlinx.coroutines.delay(2_000); true } == true
                    wakeNote = if (awake) null else "${c.name} didn’t wake up. Check that waking over the network is on in its own settings, and that ${through.name} is on the same network."
                }
            } finally { waking.remove(c.id); statuses[c.id] = if (awake) Status.On(null) else Status.Asleep }
            if (awake) check(c)
        }
    }
    fun stopWaking(id: String) { waking[id]?.cancel(); wakeNote = null }

    // Screen

    private val screenLogins = ScreenLogins(app.noBackupFilesDir)
    fun openScreen(c: Computer) = ScreenSession(viewModelScope, c, if (demo) null else screenLogins, { ready(c) }, { computers.live(c)?.let { Live(it, video = c.platform == Platform.MAC) } }, { ready(c); windowsScreenPassword(c)?.let { computers.run(c, it) }?.let { readWindowsScreenPassword(it.text) } }) { computers.screen(c) }

    // Files

    private val fileModels = mutableMapOf<String, FilesModel>()
    fun files(c: Computer) = fileModels.getOrPut(c.id) {
        FilesModel(getApplication(), viewModelScope, c, { ready(c); computers.files(c) }, { ready(c); computers.run(c, it) })
    }

    // Updates

    var release by mutableStateOf<Release?>(null); private set
    /** The question is open. "Later" closes it until Arrow starts anew; the link on Home stays. */
    var offers by mutableStateOf(false)
    var updating by mutableStateOf<Updating?>(null); private set
    private var updateJob: kotlinx.coroutines.Job? = null; private var looked = 0L; private var allowing = false
    fun lookForUpdate() {
        // Back from Android's settings, with the answer.
        if (allowing) { allowing = false; if (mayInstall()) install() }
        // GitHub answers each address 60 times an hour, and phones on one Wi-Fi share theirs.
        val now = android.os.SystemClock.elapsedRealtime(); if (demo || (looked != 0L && now - looked < 5 * 60_000)) return
        checkForUpdate(false)
    }
    /** What the line on Home says after the owner asked. */
    var updateNote by mutableStateOf<String?>(null); private set
    fun checkForUpdate(asked: Boolean = true) {
        looked = android.os.SystemClock.elapsedRealtime(); updateNote = if (asked) "Checking" else null
        viewModelScope.launch {
            val note = try {
                val new = Updates.find(getApplication())
                if (new != null && (asked || new.version != release?.version)) { if (new.version != release?.version) { stopUpdate(); release = new }; offers = true }
                if (new == null) "This is the newest version" else null
            } catch (_: java.io.IOException) { looked = 0; "Couldn’t ask GitHub. Check the internet connection." }
            if (asked) updateNote = note
        }
    }
    val version = Updates.mine(app)
    /** Opens the page that shows it, and downloads unless that is done or under way. */
    fun update() {
        val new = release ?: return; offers = false; if (stack.last() != Route.Update) go(Route.Update)
        if (updating is Updating.Loading || (updating as? Updating.Ready)?.file?.exists() == true) return
        updating = Updating.Loading(0f); val app = getApplication<Application>()
        updateJob = viewModelScope.launch {
            try { updating = Updating.Ready(Notices.working(app) { Updates.download(app, new) { updating = Updating.Loading(it) } }); if (stack.last() == Route.Update && Notices.visible && mayInstall()) install()
            } catch (e: CancellationException) { throw e } catch (_: java.io.IOException) { updating = Updating.Failed("The download stopped. Check the internet connection and try again.") }
        }
    }
    fun stopUpdate() { updateJob?.cancel(); updating = null }
    fun mayInstall() = getApplication<Application>().packageManager.canRequestPackageInstalls()
    /** Android shows its own question before it replaces the app. The first time it also wants Arrow allowed in its settings. */
    fun install() {
        val file = (updating as? Updating.Ready)?.file ?: return; val app = getApplication<Application>(); val on = activity.get() ?: return
        try {
            if (!mayInstall()) { allowing = true; on.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:" + app.packageName))); return }
            val uri = androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", file)
            on.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: android.content.ActivityNotFoundException) { updating = Updating.Failed("This phone doesn’t let Arrow install updates.") }
    }

    // Pairing

    fun readFingerprint(address: String, user: String, port: Int) = working("Asking $address who it is") {
        val seen = withContext(Dispatchers.IO) { Ssh.readFingerprint(address, port) }
        go(Route.Fingerprint(Computer(name = address.substringBefore('.').takeIf { ':' !in address && !address.all { c -> c.isDigit() || c == '.' } } ?: address,
            address = address, user = user, port = port, platform = Platform.LINUX, pins = setOf(seen))))
    }

    /** Tries this phone's key first. Only a computer that doesn't have it yet asks for a password. */
    fun scanned(new: Computer) { go(Route.Password(new, detect = false)); working("Adding ${new.name}") {
        if (!ensureUnlocked()) { problem = unlockProblem; return@working }
        try { add(new) { Ssh.pair(new, DeviceKey.pair()) } } catch (_: LoginRefused) {}
    } }

    /** [password] is wiped before this returns, whatever happened. */
    fun pair(route: Route.Password, password: CharArray) = working("Adding ${route.computer.name}") {
        try {
            if (!ensureUnlocked()) { problem = unlockProblem; return@working }
            add(route.computer) { Ssh.pair(route.computer, password, DeviceKey.pair(), route.detect) }
        } catch (_: LoginRefused) { problem = "Wrong password. Use the account password, not the PIN."
        } finally { password.fill('\u0000') }
    }
    private suspend fun add(new: Computer, pair: () -> Computer) {
            // The same account on the same computer keeps its place in the list.
            val old = real.computers.find { it.id == new.id || (it.address == new.address && it.port == new.port && it.user == new.user) }
            val paired = withContext(Dispatchers.IO) { pair() }
                .let { if (old == null) it else it.copy(id = old.id, name = old.name, drawing = old.drawing, wakeThrough = old.wakeThrough, mac = it.mac ?: old.mac, screen = it.screen ?: old.screen) }
            ssh.disconnect(paired.id)
            update { s -> s.copy(computers = s.computers.filter { it.id != paired.id } + paired, lastUsed = paired.id) }
            home(); go(Route.Done(paired.id)); check(paired)
    }

    private fun working(what: String, block: suspend () -> Unit) {
        if (busy != null) return
        busy = what; problem = null
        viewModelScope.launch {
            try { block() } catch (e: CancellationException) { throw e
            } catch (e: IdentityChanged) { problem = "Another computer answered. Its fingerprint is not the one in the code, so nothing was sent."
            } catch (e: Unreachable) { problem = "Can’t reach it. Check that it’s awake, and that Tailscale is on for both devices."
            } catch (e: Exception) { problem = e.message ?: "Something went wrong." } finally { busy = null }
        }
    }

    fun remove(id: String) { if (!demo) screenLogins.forget(id); closeTerminal(id); transcripts.remove(id); fileModels.remove(id)?.close(); ssh.disconnect(id); statuses.remove(id); update { s -> s.copy(computers = s.computers.filter { it.id != id }, lastUsed = s.lastUsed.takeIf { it != id }, commands = s.commands.filter { it.computer != id }) }; home() }
}
