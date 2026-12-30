package app.arrow.ui

import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import app.arrow.*

/** From here on a computer counts as busy. */
private const val BUSY = 0.8

fun statusWords(status: Status?): String = when (status) {
    null, Status.Checking -> "Checking"
    Status.Asleep -> "Asleep"
    Status.Unreachable -> "Out of reach"
    Status.Waking -> "Waking"
    Status.Changed -> "Identity changed"
    Status.Refused -> "Needs pairing again"
    is Status.On -> listOfNotNull(
        status.health?.cpu?.takeIf { it >= BUSY }?.let { "Busy, ${(it * 100).toInt()}%" } ?: "On",
        status.health?.battery?.let { "battery ${it.percent}%" },
    ).joinToString(", ")
}

@Composable fun HomePage(model: AppModel) {
    val computers = model.saved.computers
    if (computers.isEmpty()) return EmptyHome(model)
    val c = colors; val context = LocalContext.current
    var search by remember { mutableStateOf("") }
    val main = computers.find { it.id == model.saved.lastUsed } ?: computers.first()
    val rest = computers.filter { if (search.isBlank()) it.id != main.id else it.name.contains(search.trim(), true) }
    Page(null, {}, scroll = false, action = {
        Row(Modifier.heightIn(min = 44.dp).tap { model.go(Route.Scan) }.padding(horizontal = 4.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) { Icon("plus", 16.dp); Words("Add", Type.label) }
    }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp, 8.dp)) {
            if (search.isBlank()) item { MainComputer(model, main) }
            item {
                BasicTextField(search, { search = it }, Modifier.padding(top = 12.dp, bottom = 8.dp).fillMaxWidth().semantics { contentDescription = "Find a computer" },
                    singleLine = true, textStyle = Type.label.copy(color = c.ink), cursorBrush = SolidColor(c.ink), decorationBox = { field ->
                        Box(Modifier.heightIn(min = 44.dp).border(1.dp, c.edge, Curve).padding(horizontal = 14.dp, vertical = 12.dp), Alignment.CenterStart) {
                            if (search.isEmpty()) Words("Find a computer", Type.label, color = c.soft); field()
                        }
                    })
            }
            if (search.isNotBlank() && rest.isEmpty()) item { Column(Modifier.padding(vertical = 20.dp)) { Words("Nothing found", Type.nameL); Words("No computer has “${search.trim()}” in its name.", Type.body, color = c.soft) } }
            itemsIndexed(rest, key = { _, it -> it.id }) { index, computer ->
                val status = model.statuses[computer.id]; val on = status is Status.On
                if (index > 0) Rule()
                Row(Modifier.fillMaxWidth().heightIn(min = 68.dp).tap { model.open(computer) }, Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                    val color = if (on) c.ink else c.soft
                    Drawing(computer.drawing, 48.dp, color, dashed = status == Status.Unreachable)
                    Words(computer.name, Type.title, Modifier.weight(1f), color)
                    Words(statusWords(status), Type.note, color = c.soft)
                    if (status == Status.Asleep) Key("Wake", { model.wake(computer) }, height = 44.dp)
                    if (status == Status.Waking) Key("Stop", { model.stopWaking(computer.id) }, height = 44.dp)
                }
            }
            item {
                model.wakeNote?.let { Alert(it, Modifier.padding(vertical = 12.dp)) }
                UpdateNote(model)
                Spacer(Modifier.height(8.dp)); Rule()
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    Words(if (computers.size == 1) "1 computer" else "${computers.size} computers", Type.note, color = c.soft)
                    if (model.demo) Link("Leave the demo") { model.showDemo(false) }
                    Link("Notifications") { context.startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)) }
                    Link("Licenses") { model.go(Route.Licenses) }
                }
            }
        }
    }
}

@Composable fun UpdateQuestion(model: AppModel, new: Release) = Ask("Arrow ${new.version} is ready", "The download is ${size(new.size, 1000)}. Your computers and settings stay as they are.", "Later", "Update",
    { model.offers = false }, model::update, onClose = { model.offers = false })

@Composable private fun UpdateNote(model: AppModel) {
    val at = model.updating; val new = model.release ?: return Item("Arrow ${model.version}", model.updateNote ?: "Check for updates", trailing = "restart") { model.checkForUpdate() }
    Item(if (at is Updating.Loading) "Downloading Arrow ${new.version}" else "Update to Arrow ${new.version}", when (at) { is Updating.Loading -> "${(at.part * 100).toInt()}%"; is Updating.Ready -> "Ready to install"; else -> null }, trailing = "arrow-right") { model.update() }
}

/** The mark fills from the bottom while the update comes in. */
@Composable fun UpdatePage(model: AppModel) {
    val new = model.release; val at = model.updating
    if (new == null) { LaunchedEffect(Unit) { model.home() }; return }
    val part = when (at) { is Updating.Loading -> at.part; is Updating.Ready -> 1f; else -> 0f }; val allowed = model.mayInstall()
    Page("Computers", model::back, keys = {
        when (at) {
            is Updating.Loading -> Key("Stop", { model.stopUpdate(); model.back() }, Modifier.fillMaxWidth())
            is Updating.Ready -> Key(if (allowed) "Install" else "Allow and install", model::install, Modifier.fillMaxWidth(), filled = true)
            else -> Key("Try again", model::update, Modifier.fillMaxWidth(), filled = true)
        }
    }) {
        FillingMark(part, Modifier.padding(start = 20.dp, top = 28.dp, bottom = 12.dp))
        Column(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(4.dp)) {
            Words(when (at) { is Updating.Loading -> "${(part * 100).toInt()}%"; is Updating.Ready -> "Ready to install"; else -> "Not downloaded" }, Type.nameXl)
            Words(when (at) {
                is Updating.Loading -> "Downloading Arrow ${new.version}, ${size((new.size * part).toLong(), 1000)} of ${size(new.size, 1000)}"
                is Updating.Ready -> if (allowed) "Android asks you once more. Then Arrow closes, and you open it again." else "Android first wants to know that Arrow may install updates. Turn on the switch for Arrow, then come back."
                is Updating.Failed -> at.why
                null -> "The download was stopped."
            }, Type.body, color = colors.soft)
        }
        val news = new.notes.lines().map { it.trim().removePrefix("- ").removePrefix("* ") }.filter { it.isNotEmpty() }
        if (news.isNotEmpty()) Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 32.dp)) {
            Words("New in ${new.version}", Type.title, Modifier.padding(bottom = 10.dp))
            news.forEach { Rule(); Words(it, Type.body, Modifier.padding(vertical = 12.dp)) }
        }
    }
}

@Composable private fun Link(text: String, onClick: () -> Unit) = Box(Modifier.heightIn(min = 44.dp).tap(onClick = onClick).padding(horizontal = 4.dp), Alignment.CenterStart) {
    Words(text, Type.note.copy(textDecoration = TextDecoration.Underline), color = colors.soft)
}

@Composable private fun MainComputer(model: AppModel, computer: Computer) {
    val status = model.statuses[computer.id]; val color = if (status is Status.On) colors.ink else colors.soft
    Column(Modifier.fillMaxWidth().border(1.dp, colors.ink, Curve).padding(16.dp), Arrangement.spacedBy(18.dp)) {
        Row(Modifier.fillMaxWidth().tap { model.open(computer) }, Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Words(computer.name, Type.nameL, color = color); Words(statusWords(status), Type.note, color = colors.soft) }
            Drawing(computer.drawing, 84.dp, color, dashed = status == Status.Unreachable)
        }
        Keys({ Key("Screen", { model.go(Route.Screen(computer.id)) }, it, enabled = status is Status.On, height = 44.dp) }, { Key("Files", { model.go(Route.Files(computer.id)) }, it, enabled = status is Status.On, height = 44.dp) }, { Key("Terminal", { model.go(Route.Terminal(computer.id)) }, it, enabled = status is Status.On, height = 44.dp) })
    }
}

@Composable private fun EmptyHome(model: AppModel) {
    val context = LocalContext.current
    Page(null, {}, keys = {
        Key("Add a computer", { model.go(Route.Scan) }, Modifier.fillMaxWidth(), filled = true)
        Key("Open Tailscale", {
            context.startActivity(context.packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
                ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://tailscale.com/download/android")))
        }, Modifier.fillMaxWidth())
        Key("Look around with sample computers", { model.showDemo(true) }, Modifier.fillMaxWidth())
    }) {
        Box(Modifier.padding(start = 20.dp, top = 56.dp, bottom = 24.dp)) { Drawing("macbook", 168.dp) }
        Column(Modifier.padding(horizontal = 20.dp)) { UpdateNote(model) }
        Head("No computers yet", "Add a Mac, a Windows PC or a Linux machine. You need Tailscale on this phone and on the computer.")
    }
}

@Composable fun UnlockPage(model: AppModel) = Page(null, {}, keys = { Key("Unlock", { model.unlock() }, Modifier.fillMaxWidth(), filled = true) }) {
    Box(Modifier.padding(start = 20.dp, top = 120.dp, bottom = 10.dp)) { Icon("fingerprint", 72.dp) }
    Head("Unlock Arrow", "The key to your computers stays on this phone. Use your fingerprint, face or screen lock.", large = true)
    model.unlockProblem?.let { Row(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(6.dp)) { Icon("alert", 16.dp); Words(it, Type.note) } }
}

@Composable fun ComputerPage(model: AppModel, computer: Computer) {
    val status = model.statuses[computer.id]; val health = (status as? Status.On)?.health
    var more by remember { mutableStateOf(false) }; var asking by remember { mutableStateOf(false) }
    Page("Computers", model::home, action = { Box(Modifier.heightIn(min = 44.dp).tap { more = !more }.padding(horizontal = 4.dp), Alignment.Center) { Words("More", Type.label) } }) {
        Column(Modifier.padding(20.dp, 14.dp)) {
            Words(computer.name, Type.nameXl)
            val up = health?.uptime?.let { "On for " + duration(it) }
            Words(listOfNotNull(up ?: statusWords(status), health?.battery?.let { "battery ${it.percent}%" + if (it.charging) ", plugged in" else "" }).distinct().joinToString(", "), Type.note, color = colors.soft)
        }
        if (more) Column(Modifier.padding(horizontal = 20.dp)) {
            Item("Edit", "Address, user name, port and live screen", trailing = "arrow-right") { model.go(Route.Edit(computer.id)) }
            Item("Name and drawing", trailing = "arrow-right") { model.go(Route.Look(computer.id)) }
            Item("Wake when asleep", if (computer.mac == null) "Off" else model.find(computer.wakeThrough ?: "")?.let { "On, through ${it.name}" } ?: "Pick what wakes it", trailing = "arrow-right") { model.go(Route.Wake(computer.id)) }
            Item("Pair again", "After you reinstalled it, or changed its keys", trailing = "arrow-right") { model.go(Route.Scan) }
            Item("Remove from this phone", trailing = "trash") { asking = true }
            Item(computer.address, "${computer.user}, port ${computer.port}")
        }
        model.unlockProblem?.let { if (health == null) Words(it, Type.note, Modifier.padding(20.dp, 0.dp)) }
        val gauges: List<@Composable (Modifier) -> Unit> = listOf(
            { Gauge("Processor", health?.cpu?.let { v -> "${(v * 100).toInt()}%" } ?: "–", health?.cpu, it) },
            { Gauge("Memory", health?.memory?.let { v -> "${size(v.used, 1024)} of ${size(v.total, 1024)}" } ?: "–", health?.memory?.fraction, it) },
            { Gauge("Storage", health?.disk?.let { v -> "${size(v.total - v.used, 1000)} free" } ?: "–", health?.disk?.fraction, it) },
        )
        if (largeText()) Column(Modifier.padding(20.dp, 14.dp), Arrangement.spacedBy(16.dp)) { gauges.forEach { it(Modifier.fillMaxWidth()) } }
        else Row(Modifier.padding(20.dp, 14.dp), Arrangement.spacedBy(10.dp)) { gauges.forEach { it(Modifier.weight(1f)) } }
        Column(Modifier.padding(20.dp, 12.dp)) {
            RunLine(computer.name, !model.transcript(computer.id).running) { model.runCommand(computer, it); model.go(Route.Terminal(computer.id)) }
            Spacer(Modifier.height(14.dp))
            val links: List<Pair<String, Route>> = listOf("Screen" to Route.Screen(computer.id), "Terminal" to Route.Terminal(computer.id), "Files" to Route.Files(computer.id), "Processes" to Route.Processes(computer.id), "Commands" to Route.Commands(computer.id), "Power" to Route.Power(computer.id))
            links.chunked(if (largeText()) 1 else 2).forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) { row.forEach { (name, route) -> Column(Modifier.weight(1f)) { Item(name, trailing = "arrow-right") { model.go(route) } } }
                if (row.size == 1 && !largeText()) Spacer(Modifier.weight(1f)) } }
        }
    }
    if (asking) Ask("Remove ${computer.name}?", "Arrow forgets this computer. The phone’s key stays on it until you run the setup script there with its undo option.",
        "Remove", "Keep it", { model.remove(computer.id) }, { asking = false })
}

fun duration(seconds: Long): String {
    fun n(count: Long, unit: String) = "$count $unit" + if (count == 1L) "" else "s"
    return when { seconds >= 86400 -> n(seconds / 86400, "day"); seconds >= 3600 -> n(seconds / 3600, "hour"); else -> n(maxOf(1, seconds / 60), "minute") }
}
/** Memory counts in 1024s and storage in 1000s, as the computers themselves show them. */
fun size(bytes: Long, base: Int): String {
    var value = bytes.toDouble(); var unit = 0
    while (value >= base && unit < 4) { value /= base; unit++ }
    val text = if (value < 10 && unit > 1) "%.1f".format(java.util.Locale.US, value).removeSuffix(".0") else value.toLong().toString()
    return "$text ${listOf("bytes", "kB", "MB", "GB", "TB")[unit]}"
}

@Composable fun CantReachPage(model: AppModel, computer: Computer) = Page("Computers", model::home, keys = {
    Key("Try again", { model.home(); model.refresh() }, Modifier.fillMaxWidth(), filled = true)
    model.find(computer.wakeThrough ?: "")?.takeIf { computer.mac != null }?.let { Key("Wake it through ${it.name}", { model.wake(computer); model.home() }, Modifier.fillMaxWidth()) }
}) {
    Box(Modifier.padding(start = 20.dp, top = 20.dp)) { Drawing(computer.drawing, 120.dp, colors.soft, dashed = true) }
    Head("Can’t reach ${computer.name}", computer.lastSeen?.let { "Arrow last saw it " + DateUtils.getRelativeTimeSpanString(it).toString().replaceFirstChar(Char::lowercase) + "." })
    Column(Modifier.padding(horizontal = 20.dp)) {
        Item("Is it awake?", "Open the lid or press a key", "sleep"); Item("Is Tailscale on?", "On both devices, with the same account", "link"); Item("Is it online?", "Check its Wi-Fi or cable", "activity")
    }
}

@Composable fun ChangedPage(model: AppModel, computer: Computer) = Page("Computers", model::home, keys = {
    Key("Don’t connect", model::home, Modifier.fillMaxWidth(), filled = true); Key("I reinstalled it, pair again", { model.go(Route.Scan) }, Modifier.fillMaxWidth())
}) {
    Box(Modifier.padding(start = 20.dp, top = 20.dp)) { Icon("alert", 72.dp) }
    Head("${computer.name} isn’t who it was", "Its identity changed, so Arrow stopped before sending anything.")
    Column(Modifier.padding(horizontal = 20.dp)) {
        Item("Did you reinstall it?", "Run the setup script again, then pair again", "restart"); Item("If you didn’t, don’t connect", "Another computer may be answering", "close")
    }
}

private val LIBRARIES = listOf(
    Triple("IBM Plex Mono", "SIL Open Font License", "IBM Plex Mono"), Triple("Manrope", "SIL Open Font License", "Manrope"),
    Triple("ConnectBot Terminal", "Apache License 2.0", "Apache-2.0"), Triple("libvterm", "MIT License", "libvterm"), Triple("Plugged In", "MIT License", "Plugged In"), Triple("remotex", "MIT License", "remotex"), Triple("sshj", "Apache License 2.0", "Apache-2.0"), Triple("ZXing", "Apache License 2.0", "Apache-2.0"),
    Triple("AndroidX and Kotlin", "Apache License 2.0", "Apache-2.0"), Triple("Bouncy Castle", "Bouncy Castle Licence (MIT)", "Bouncy Castle"), Triple("SLF4J", "MIT License", "SLF4J"),
)
@Composable fun LicensesPage(model: AppModel) = Page("Computers", model::back) {
    Head("Licenses", "Arrow is built with work that other people share.", large = true)
    Column(Modifier.padding(horizontal = 20.dp)) { LIBRARIES.forEach { (name, license, file) -> Item(name, license, trailing = "arrow-right") { model.go(Route.License(name, file)) } } }
}
@Composable fun LicensePage(model: AppModel, route: Route.License) = Page("Licenses", model::back) {
    val assets = LocalContext.current.assets
    Head(route.name); Words(remember { assets.open("licenses/${route.file}.txt").bufferedReader().use { it.readText() } }, Type.note, Modifier.padding(horizontal = 20.dp), colors.soft)
}
