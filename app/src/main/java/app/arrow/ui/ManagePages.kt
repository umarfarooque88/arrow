package app.arrow.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.arrow.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable fun Choice(text: String, on: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) = Box(
    modifier.heightIn(min = 44.dp).border(if (on) 2.dp else 1.dp, if (on) colors.ink else colors.edge, Curve).tap(role = Role.RadioButton, onClick = onClick).semantics { selected = on }.padding(8.dp), Alignment.Center,
) { Words(text, Type.label.copy(textAlign = TextAlign.Center), color = if (on) colors.ink else colors.soft) }
@Composable fun OnOff(title: String, on: Boolean, onChange: (Boolean) -> Unit) { Rule()
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).tap(role = Role.Switch) { onChange(!on) }.semantics { toggleableState = androidx.compose.ui.state.ToggleableState(on) }, Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Words(title, Type.label, Modifier.weight(1f)); Words(if (on) "On" else "Off", Type.label, color = if (on) colors.ink else colors.soft) } }
@Composable fun Alert(text: String, modifier: Modifier = Modifier) = Row(modifier.semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(6.dp)) { Icon("alert", 16.dp); Words(text, Type.note) }
private val PLAIN = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii)

@Composable fun ProcessesPage(model: AppModel, computer: Computer) {
    var list by remember { mutableStateOf<List<Process>?>(null) }; var problem by remember { mutableStateOf<String?>(null) }; var sort by remember { mutableStateOf(SortBy.CPU) }
    var search by remember { mutableStateOf("") }; var open by remember { mutableStateOf<Process?>(null) }; val scope = rememberCoroutineScope(); val c = colors
    suspend fun load() { model.attempt(computer) { list = parseProcesses(computer.platform, model.computers.run(computer, processScript(computer.platform))); null }.let { problem = it } }
    LaunchedEffect(computer.id) { while (true) { load(); delay(5_000) } }
    fun end(p: Process, force: Boolean) { open = null; scope.launch { problem = model.ask(computer, endScript(computer.platform, p, force)).problem; if (problem == null) { delay(600); load() } } }
    Page(computer.name, model::back, scroll = false) {
        Column(Modifier.padding(20.dp, 8.dp), Arrangement.spacedBy(12.dp)) {
            Words("Processes", Type.nameL, Modifier.semantics { heading() }); SearchField("Find a process", search, { search = it })
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { SortBy.entries.forEach { by -> Choice(by.label, sort == by, Modifier.weight(1f)) { sort = by } } }
            problem?.let { Alert(it) }; if (list == null && problem == null) Waiting("Asking ${computer.name}")
        }
        val all = list ?: return@Page; val shown = sorted(all, sort, search)
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(20.dp, 4.dp)) {
            item { Row(Modifier.padding(vertical = 6.dp)) { Words("${shown.size} of ${all.size}", Type.note, Modifier.weight(1f), c.soft); Words("Processor", Type.note.copy(textAlign = TextAlign.End), Modifier.width(76.dp), c.soft); Words("Memory", Type.note.copy(textAlign = TextAlign.End), Modifier.width(76.dp), c.soft) } }
            items(shown, key = { "${it.id} ${it.start}" }) { p -> Rule()
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).tap { open = p }, verticalAlignment = Alignment.CenterVertically) {
                    Words(shownName(p.name), Type.label, Modifier.weight(1f), maxLines = 1); Words(p.cpu?.let { "${it.toInt()}%" } ?: "–", Type.data.copy(textAlign = TextAlign.End), Modifier.width(76.dp)); Words(p.memory?.let { size(it, 1024) } ?: "–", Type.data.copy(textAlign = TextAlign.End), Modifier.width(76.dp)) } }
        }
    }
    open?.let { p -> Panel({ open = null }) {
        Words("Quit ${shownName(p.name)}?", Type.nameL, Modifier.semantics { heading() }); Words("It closes on ${computer.name} and stops what it is doing.", Type.body, color = c.soft)
        for ((name, value) in listOf("Processor" to (p.cpu?.let { "${it.toInt()}%" } ?: "–"), "Memory" to (p.memory?.let { size(it, 1024) } ?: "–"), "Number" to "${p.id}")) Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Words(name, Type.label, color = c.soft); Words(value, Type.data) }
        Key("Keep it running", { open = null }, Modifier.fillMaxWidth(), filled = true)
        if (computer.platform != Platform.WINDOWS) Key("Quit", { end(p, false) }, Modifier.fillMaxWidth())
        Key("Force quit", { end(p, true) }, Modifier.fillMaxWidth())
    } }
}

@Composable fun PowerPage(model: AppModel, computer: Computer) {
    var asking by remember { mutableStateOf<PowerAction?>(null) }; var password by remember { mutableStateOf<PowerAction?>(null) }; var note by remember { mutableStateOf<String?>(null) }; var busy by remember { mutableStateOf(false) }; val scope = rememberCoroutineScope()
    fun go(action: PowerAction, secret: CharArray?) { asking = null; password = null; busy = true; note = null; scope.launch {
        val reply = try { model.ask(computer, powerScript(computer.platform, action, secret)) } finally { secret?.fill('\u0000') }; busy = false
        if (reply.needsPassword) { if (secret != null) note = "That password didn’t work."; password = action } else { note = reply.problem ?: "${computer.name}: done."; if (reply.problem == null && action != PowerAction.LOCK) model.leftFor(computer, action) }
    } }
    Page(computer.name, model::back) {
        Head("Power", "Each one asks before it acts.")
        Column(Modifier.padding(horizontal = 20.dp)) {
            if (busy) Waiting("Asking ${computer.name}", Modifier.padding(bottom = 16.dp)); note?.let { Alert(it, Modifier.padding(bottom = 16.dp)) }
            val icons = listOf("lock", "sleep", "restart", "power"); PowerAction.entries.forEach { Item(it.title, it.note, icons[it.ordinal]) { if (!busy) asking = it } }
        }
    }
    asking?.let { action ->
        val wake = model.find(computer.wakeThrough ?: "")?.takeIf { computer.mac != null }
        val button = if (wake != null) "Arrow can wake it again through ${wake.name}." else "Someone may have to press its power button to start it again."
        Ask("${action.title} ${computer.name}?", when (action) {
            PowerAction.LOCK -> "Its screen asks for the password. Apps keep running."
            PowerAction.SLEEP -> if (wake != null) button else "Arrow can’t reach it while it sleeps. Someone has to wake it there."
            PowerAction.RESTART -> "Every app closes, and unsaved work may be lost." + if (computer.platform == Platform.MAC) " If FileVault is on, someone must log in at the Mac before Arrow can reach it again." else ""
            PowerAction.SHUT_DOWN -> "Every app closes, and unsaved work may be lost. $button"
        }, action.act, action.keep, { go(action, null) }, { asking = null })
    }
    password?.let { action -> Panel({ password = null }) { var text by remember { mutableStateOf("") }; val act = { if (text.isNotEmpty()) go(action, text.toCharArray()) }
        Words("${computer.name} asks for your password", Type.nameL, Modifier.semantics { heading() }); Words("Only an administrator may do this. Arrow uses it once, then forgets it.", Type.body, color = colors.soft)
        Field("Password for ${computer.user}", text, { text = it }, error = note, password = true, options = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password), onDone = act)
        Keys({ Key(action.act, act, it, enabled = text.isNotEmpty()) }, { Key(action.keep, { password = null }, it, filled = true) }) } }
}

@Composable fun CommandsPage(model: AppModel, computer: Computer) = Page(computer.name, model::back, action = { TextKey("New") { model.go(Route.EditCommand(computer.id, null)) } }) {
    val list = model.commands(computer); Head("Commands", if (list.isEmpty()) "Keep the ones you use often here, and run them with one tap." else "Tap Run to start one. Tap its name to change it.")
    Column(Modifier.padding(horizontal = 20.dp)) { list.forEach { SavedRow(model, computer, it) { model.go(Route.EditCommand(computer.id, it)) } }
        if (list.isEmpty()) Key("New command", { model.go(Route.EditCommand(computer.id, null)) }, Modifier.fillMaxWidth(), filled = true) }
}
@Composable fun SavedRow(model: AppModel, computer: Computer, command: SavedCommand, onName: () -> Unit) {
    var asking by remember { mutableStateOf(false) }; fun run() { asking = false; model.runCommand(computer, command.command, command.folder); if (model.stack.last() !is Route.Terminal) model.go(Route.Terminal(computer.id)) }
    Rule(); Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f).tap(onClick = onName).padding(vertical = 8.dp)) { Words(command.name, Type.label); Words(command.command, Type.data, color = colors.soft, maxLines = 1) }
        Key("Run", { if (command.ask) asking = true else run() }, height = 44.dp, enabled = !model.transcript(computer.id).running) }
    if (asking) Ask("Run ${command.name}?", "It runs on ${computer.name}.", "Run", "Don’t", ::run, { asking = false }, quote = command.command)
}
@Composable fun EditCommandPage(model: AppModel, computer: Computer, old: SavedCommand?) {
    var name by remember { mutableStateOf(old?.name ?: "") }; var command by remember { mutableStateOf(old?.command ?: "") }; var folder by remember { mutableStateOf(old?.folder ?: "") }
    var ask by remember { mutableStateOf(old?.ask ?: false) }; var everywhere by remember { mutableStateOf(old?.let { it.computer == null } ?: false) }; val ready = name.isNotBlank() && command.isNotBlank()
    Page("Commands", model::back, action = { Key("Save", { model.saveCommand((old ?: SavedCommand(name = "", command = "")).copy(name = name.trim(), command = command.trim(), folder = folder.trim().ifEmpty { null }, ask = ask, computer = if (everywhere) null else computer.id)); model.back() }, filled = true, enabled = ready, height = 40.dp) }) {
        Column(Modifier.padding(20.dp), Arrangement.spacedBy(20.dp)) {
            Field("Name", name, { name = it }); Field("Command", command, { command = it }, mono = true, options = PLAIN, note = "Don’t write passwords in it. It is kept as plain text on this phone.")
            Field("Start in this folder", folder, { folder = it }, mono = true, options = PLAIN, note = "Leave it empty for your home folder.")
            Column { OnOff("Ask before running", ask) { ask = it }; OnOff("Show on every computer", everywhere) { everywhere = it }; if (old != null) Item("Delete this command", trailing = "trash") { model.deleteCommand(old.id); model.back() } }
        }
    }
}

@Composable fun WakePage(model: AppModel, computer: Computer) {
    var mac by remember { mutableStateOf(computer.mac ?: "") }; var found by remember { mutableStateOf(false) }; val on = computer.mac != null; val c = colors
    LaunchedEffect(Unit) { if (mac.isEmpty()) model.attempt(computer) { parseCard(model.computers.run(computer, cardScript(computer.platform)))?.let { if (mac.isEmpty()) { mac = it; found = true } }; null } }
    val address = parseMac(mac.trim()); val others = model.saved.computers.filter { it.id != computer.id }
    Page(computer.name, model::back, keys = { if (on && computer.wakeThrough != null) Key("Test it now", { model.wake(computer); model.home() }, Modifier.fillMaxWidth()) }) {
        Head("Wake when asleep", "A sleeping computer cannot be reached from far away. Another one on the same network wakes it for you.")
        Column(Modifier.padding(horizontal = 20.dp)) {
            OnOff("Wake ${computer.name}", on) { model.change(computer.id) { it.copy(mac = if (on) null else address) } }
            Words("Waking must also be on in ${computer.name}’s own settings. Most computers need a network cable for it.", Type.note, Modifier.padding(bottom = 16.dp), c.soft)
            Field("Network card address", mac, { mac = it; found = false; parseMac(it.trim())?.let { ok -> if (on) model.change(computer.id) { c -> c.copy(mac = ok) } } }, if (found) "Arrow found this one by itself." else null, if (mac.isNotEmpty() && address == null) "It looks like 3c:07:54:1a:9e:20." else null, mono = true, options = PLAIN)
            Words("Woken by", Type.title, Modifier.padding(top = 20.dp, bottom = 8.dp)); if (others.isEmpty()) Words("Pair another computer on the same network first.", Type.body, color = c.soft)
            others.forEach { Item(it.name, statusWords(model.statuses[it.id]), trailing = if (computer.wakeThrough == it.id) "check" else null) { model.change(computer.id) { me -> me.copy(wakeThrough = it.id) } } }
        }
    }
}

private val LOOKS = listOf("macbook" to "MacBook", "mac-mini" to "Mac mini", "mac-studio" to "Mac Studio", "imac" to "iMac", "mac-pro" to "Mac Pro", "laptop" to "Laptop", "desktop-pc" to "Desktop PC", "mini-pc" to "Mini PC", "raspberry-pi" to "Raspberry Pi", "nas" to "Network storage", "server" to "Server")
@Composable fun LookPage(model: AppModel, computer: Computer) {
    var name by remember { mutableStateOf(computer.name) }; var drawing by remember { mutableStateOf(computer.drawing) }; val c = colors
    Page(computer.name, model::back, action = { Key("Done", { model.change(computer.id) { it.copy(name = name.trim(), drawing = drawing) }; model.back() }, filled = true, enabled = isPrintable(name.trim()), height = 40.dp) }) {
        Column(Modifier.padding(20.dp), Arrangement.spacedBy(16.dp)) {
            Box(Modifier.fillMaxWidth(), Alignment.Center) { Drawing(drawing, 168.dp) }; Field("Name", name, { name = it }); Words("Drawing", Type.label)
            LOOKS.chunked(3).forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { row.forEach { (key, label) ->
                Box(Modifier.weight(1f).height(84.dp).border(if (drawing == key) 2.dp else 1.dp, if (drawing == key) c.ink else c.edge, Curve).tap(role = Role.RadioButton) { drawing = key }.semantics { contentDescription = label; selected = drawing == key }, Alignment.Center) { Drawing(key, 64.dp) } }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) } } }
        }
    }
}

@Composable fun EditComputerPage(model: AppModel, computer: Computer) {
    var address by remember { mutableStateOf(computer.address) }; var user by remember { mutableStateOf(computer.user) }; var port by remember { mutableStateOf("${computer.port}") }
    var kind by remember { mutableStateOf(computer.screen?.kind) }; var screenPort by remember { mutableStateOf("${computer.screen?.port ?: 5900}") }
    val ready = isAddress(address.trim()) && isPrintable(user.trim()) && parsePort(port) != null && (kind == null || parsePort(screenPort) != null)
    fun save() { model.reconnect(computer.id) { it.copy(address = address.trim(), user = user.trim(), port = parsePort(port)!!, screen = kind?.let { k -> ScreenMethod(k, parsePort(screenPort)!!) }) }; model.back() }
    Page(computer.name, model::back, action = { Key("Save", ::save, filled = true, enabled = ready, height = 40.dp) }) {
        Column(Modifier.padding(20.dp), Arrangement.spacedBy(20.dp)) {
            Field("Address", address, { address = it }, mono = true, options = PLAIN); Field("User name", user, { user = it }, mono = true, options = PLAIN); Field("SSH port", port, { port = it }, mono = true, options = PLAIN.copy(keyboardType = KeyboardType.Number))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { Words("Live screen", Type.label); Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                fun pick(new: ScreenKind?) { kind = new; if (new != null) screenPort = if (new == ScreenKind.RDP) "3389" else "5900" }
                Choice(if (computer.platform == Platform.MAC) "Mac" else "VNC", kind == ScreenKind.VNC, Modifier.weight(1f)) { pick(ScreenKind.VNC) }; if (computer.platform != Platform.MAC) Choice("RDP", kind == ScreenKind.RDP, Modifier.weight(1f)) { pick(ScreenKind.RDP) }; Choice("Off", kind == null, Modifier.weight(1f)) { pick(null) } } }
            if (kind != null) Field("Screen port", screenPort, { screenPort = it }, "It stays inside the computer. Arrow reaches it through SSH.", mono = true, options = PLAIN.copy(keyboardType = KeyboardType.Number))
        }
    }
}
