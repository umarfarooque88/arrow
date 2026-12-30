package app.arrow.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.res.ResourcesCompat
import app.arrow.*
import app.arrow.R
import kotlinx.coroutines.*
import kotlin.math.abs
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.VTermKey

/** The line where a command is typed, on the computer page and in the terminal. */
@Composable fun RunLine(name: String, enabled: Boolean, onRun: (String) -> Unit) {
    val c = colors; var text by remember { mutableStateOf("") }
    val run = { if (enabled && text.isNotBlank()) { val command = text; text = ""; onRun(command) } }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
        BasicTextField(text, { text = it }, Modifier.weight(1f).semantics { contentDescription = "Run a command on $name" }, textStyle = Type.data.copy(color = c.ink),
            maxLines = 4, cursorBrush = SolidColor(c.ink),
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onAny = { run() }),
            decorationBox = { field ->
                Row(Modifier.heightIn(min = 44.dp).border(1.dp, c.edge, Curve).padding(14.dp, 12.dp), Arrangement.spacedBy(10.dp)) {
                    Words(">", Type.data, color = c.soft)
                    Box { if (text.isEmpty()) Words("Type a command", Type.data, color = c.soft); field() }
                }
            })
        Key("Run", run, filled = true, enabled = enabled, height = 44.dp)
    }
}

@Composable fun CommandsRunPage(model: AppModel, computer: Computer) {
    val log = model.transcript(computer.id); val scroll = rememberScrollState()
    val last = log.entries.lastOrNull()
    LaunchedEffect(log.entries.size, last?.running) { withFrameNanos {}; scroll.animateScrollTo(scroll.maxValue) }
    Page(computer.name, model::back, action = {
        Box(Modifier.heightIn(min = 44.dp).tap { model.go(Route.FullTerminal(computer.id)) }.padding(horizontal = 4.dp), Alignment.Center) { Words("Full terminal", Type.label) }
    }, scroll = false, keys = {
        if (log.running) Key("Stop waiting", { model.stopCommand(computer.id) }, Modifier.fillMaxWidth(), height = 44.dp)
        RunLine(computer.name, !log.running) { model.runCommand(computer, it) }
    }) {
        if (log.entries.isEmpty()) Head("Run something on ${computer.name}", "Each command stays here with its output, so you can scroll back to it.").also {
            Column(Modifier.padding(horizontal = 20.dp).verticalScroll(rememberScrollState())) { model.commands(computer).forEach { SavedRow(model, computer, it) { model.go(Route.EditCommand(computer.id, it)) } } } }
        else SelectionContainer(Modifier.fillMaxSize()) {
            Column(Modifier.verticalScroll(scroll).padding(horizontal = 20.dp)) {
                log.entries.forEach { entry ->
                    Rule()
                    Column(Modifier.padding(vertical = 16.dp), Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            val strong = Type.data.copy(fontWeight = FontWeight.Medium); Words(">", strong); Words(entry.command, strong)
                        }
                        if (entry.running) Waiting("Running")
                        if (entry.output.isNotEmpty()) Words(entry.output, Type.data, Modifier.padding(start = 18.dp), colors.soft)
                        entry.note?.let { Words(it, Type.note, Modifier.padding(start = 18.dp)) }
                    }
                }
            }
        }
    }
}

@Composable fun FullTerminalPage(model: AppModel, computer: Computer) {
    val context = LocalContext.current; val c = colors; val dark = isSystemInDarkTheme()
    val session = model.terminals[computer.id]
    LaunchedEffect(session == null) { if (session == null) model.openTerminal(computer) }
    if (session == null) return
    val clipboard = remember { context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }
    var paste by remember { mutableStateOf<String?>(null) }; var link by remember { mutableStateOf<String?>(null) }
    val emulator = session.emulator
    LaunchedEffect(emulator, dark) { emulator.applyColorScheme(if (dark) Palette.dark else Palette.light, c.ink.toArgb(), c.ground.toArgb()) }
    val onPaste = {
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        if (linesIn(text) > 1) paste = text else if (text.isNotEmpty()) emulator.pasteText(safePaste(text))
    }
    Page(computer.name, model::back, action = {
        Row {
            Box(Modifier.heightIn(min = 44.dp).tap(onClick = onPaste).padding(horizontal = 8.dp), Alignment.Center) { Words("Paste", Type.label) }
            Box(Modifier.heightIn(min = 44.dp).tap { model.closeTerminal(computer.id); model.back() }.padding(horizontal = 8.dp), Alignment.Center) { Words("End", Type.label) }
        }
    }, scroll = false) {
        Rule()
        val ended = session.ended
        if (ended != null) Row(Modifier.padding(20.dp, 10.dp).fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Words(ended, Type.note, Modifier.weight(1f)); Key("Start again", { model.closeTerminal(computer.id) }, filled = true, height = 44.dp)
        } else if (!session.connected) Waiting("Opening a shell on ${computer.name}", Modifier.padding(20.dp, 10.dp))
        Terminal(emulator, Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp).programScroll(session),
            typeface = remember { ResourcesCompat.getFont(context, R.font.plex_mono)!! }, initialFontSize = 13.sp,
            backgroundColor = c.ground, foregroundColor = c.ink, selectionBackgroundColor = c.level, selectionForegroundColor = c.ink,
            keyboardEnabled = ended == null, modifierManager = session.held, onPasteRequest = onPaste,
            onHyperlinkClick = { link = webAddress(it) })
        KeyRow(session)
    }
    paste?.let { text ->
        Ask("Paste ${linesIn(text)} lines?", "Each line runs as soon as it lands.", "Paste", "Don’t", { emulator.pasteText(safePaste(text)); paste = null }, { paste = null }, quote = text)
    }
    link?.let { address ->
        Ask("Open this link?", "A program on ${computer.name} wants to open it on this phone.", "Open", "Don’t",
            { link = null; runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address))) } }, { link = null }, quote = address)
    }
    session.copy?.let { text ->
        Ask("Copy to this phone?", "A program on ${computer.name} wants to put this on your clipboard.", "Copy", "Don’t",
            { clipboard.setPrimaryClip(ClipData.newPlainText("Arrow", text)); session.copy = null }, { session.copy = null }, quote = text)
    }
}

/** Hands a swipe to a program that scrolls by itself. Everything else stays with the terminal. */
private fun Modifier.programScroll(session: TerminalSession) = pointerInput(session) {
    val line = 18.dp.toPx(); val scope = CoroutineScope(currentCoroutineContext()); var glide: Job? = null
    awaitEachGesture {
        val down = awaitFirstDown(false, PointerEventPass.Initial); glide?.cancel(); if (!session.scrollsItself) return@awaitEachGesture
        val size = session.emulator.dimensions; val column = (down.position.x / this.size.width * size.columns).toInt().coerceIn(0, size.columns - 1) + 1; val row = (down.position.y / this.size.height * size.rows).toInt().coerceIn(0, size.rows - 1) + 1
        val speed = VelocityTracker(); var scrolling = false; var rest = 0f
        fun move(by: Float) { rest += by; while (abs(rest) >= line) { session.wheel(rest > 0, column, row); rest -= if (rest > 0) line else -line } }
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial); val finger = event.changes.first()
            if (event.changes.size > 1 && !scrolling) return@awaitEachGesture
            val far = finger.position - down.position
            if (!scrolling) { if (finger.uptimeMillis - down.uptimeMillis > viewConfiguration.longPressTimeoutMillis || abs(far.x) > viewConfiguration.touchSlop && abs(far.x) > abs(far.y)) return@awaitEachGesture; scrolling = abs(far.y) > viewConfiguration.touchSlop }
            if (scrolling) { speed.addPosition(finger.uptimeMillis, finger.position); move(finger.position.y - finger.previousPosition.y); event.changes.forEach { it.consume() } }
            if (event.changes.none { it.pressed }) break
        }
        if (scrolling) { var left = speed.calculateVelocity().y.coerceIn(-line * 120, line * 120)
            glide = scope.launch { while (abs(left) > line * 4) { delay(16); move(left * .016f); left *= .95f } } }
    }
}

@Composable private fun KeyRow(session: TerminalSession) = Column(Modifier.padding(12.dp, 6.dp), Arrangement.spacedBy(6.dp)) {
    val held = session.held; val emulator = session.emulator
    fun press(key: Int) { emulator.dispatchKey(held.mask, key); held.clearTransients() }
    fun type(char: Char) { emulator.dispatchCharacter(held.mask, char.code); held.clearTransients() }
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Cap("esc") { press(VTermKey.ESCAPE) }; Cap("tab") { press(VTermKey.TAB) }
        Cap("ctrl", held = held.ctrl) { held.ctrl = held.next(held.ctrl) }; Cap("alt", held = held.alt) { held.alt = held.next(held.alt) }
        for (char in "|/~") Cap(char.toString()) { type(char) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Cap("left", "arrow-left") { press(VTermKey.LEFT) }; Cap("down", "arrow-down") { press(VTermKey.DOWN) }
        Cap("up", "arrow-up") { press(VTermKey.UP) }; Cap("right", "arrow-right") { press(VTermKey.RIGHT) }
        for (char in "-_:") Cap(char.toString()) { type(char) }
    }
}

@Composable private fun RowScope.Cap(name: String, icon: String? = null, held: HeldKeys.Held = HeldKeys.Held.NO, onClick: () -> Unit) {
    val c = colors; val on = held != HeldKeys.Held.NO; val shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp)
    Box(Modifier.weight(1f).height(44.dp).background(if (on) c.level else c.ground, shape)
        .border(if (held == HeldKeys.Held.KEPT) 2.dp else 1.dp, if (on) c.ink else c.edge, shape)
        .tap(onClick = onClick).semantics { contentDescription = name; if (on) stateDescription = if (held == HeldKeys.Held.KEPT) "Kept down" else "Held for the next key" }, Alignment.Center) {
        if (icon != null) Icon(icon) else Words(name, Type.label)
    }
}
