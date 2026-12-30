package app.arrow.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Paint
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import app.arrow.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp

private enum class Panel { NONE, KEYBOARD, MENU, CLIPBOARD, GESTURES, SHORTCUTS }

@Composable fun ScreenPage(model: AppModel, computer: Computer) {
    val context = LocalContext.current; val activity = LocalActivity.current
    val session = remember(computer.id, computer.screen) { model.openScreen(computer) }
    val clipboard = remember { context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }
    LifecycleStartEffect(session) { session.start(); onStopOrDispose { session.pause() } }
    DisposableEffect(session) {
        session.onTheirText = { clipboard.setPrimaryClip(ClipData.newPlainText("Arrow", it)) }
        val ours = ClipboardManager.OnPrimaryClipChangedListener { if (session.sharesText) phoneText(clipboard, context)?.takeIf { it != session.theirText }?.let { session.send(DeskInput.Clipboard(it)) } }
        clipboard.addPrimaryClipChangedListener(ours)
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The list of open apps would otherwise keep a picture of the computer.
        if (android.os.Build.VERSION.SDK_INT >= 33) activity?.setRecentsScreenshotEnabled(false)
        onDispose { if (android.os.Build.VERSION.SDK_INT >= 33) activity?.setRecentsScreenshotEnabled(true); clipboard.removePrimaryClipChangedListener(ours); session.close(); activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    when (val state = session.state) {
        ScreenSession.State.Connecting -> Page(computer.name, model::back) {
            var long by remember { mutableStateOf(false) }; LaunchedEffect(Unit) { kotlinx.coroutines.delay(6000); long = true }
            Waiting(if (long && computer.platform == Platform.MAC) "${computer.name} is starting its screen sharing. This can take a minute." else "Opening the screen of ${computer.name}", Modifier.padding(20.dp)) }
        is ScreenSession.State.NeedsLogin -> ScreenLogin(model, session, state.problem)
        ScreenSession.State.Off -> NoScreenPage(model, session)
        is ScreenSession.State.Failed -> Page(computer.name, model::back, keys = { Key("Try again", { session.start() }, Modifier.fillMaxWidth(), filled = true) }) { Head("The screen isn’t available", state.why) }
        ScreenSession.State.Open -> OpenScreen(model, session, clipboard, activity)
    }
}
private fun phoneText(clipboard: ClipboardManager, context: Context) = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.takeIf { it.isNotEmpty() }

@Composable private fun ScreenLogin(model: AppModel, session: ScreenSession, problem: String?) {
    val computer = session.computer; val mac = computer.platform == Platform.MAC
    var user by remember { mutableStateOf(if (mac) computer.user else "") }; var password by remember { mutableStateOf("") }; var save by remember { mutableStateOf(true) }
    val window = LocalActivity.current?.window
    DisposableEffect(window) { window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE); onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) } }
    val ready = password.isNotEmpty() && (!mac || user.isNotBlank())
    val show = { if (ready) { val once = password.toCharArray(); password = ""; session.connect(user.trim(), once, save) } }
    val plain = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Next)
    Page(computer.name, model::back, keys = { Key("Show the screen", show, Modifier.fillMaxWidth(), filled = true, enabled = ready) }) {
        Head("Log in to the screen", if (mac) "Screen sharing has its own login. On a Mac it is your account’s name and password." else "This is the password you set for screen sharing. It can differ from the one you added ${computer.name} with.")
        Column(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(20.dp)) {
            Field("User name", user, { user = it }, if (mac) null else "Leave it empty if the screen has only a password.", mono = true, options = plain)
            Field("Password", password, { password = it }, error = problem, password = true, options = plain.copy(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done), onDone = show)
            OnOff("Save on this phone", save) { save = it }
        }
    }
}

@Composable private fun NoScreenPage(model: AppModel, session: ScreenSession) {
    val computer = session.computer; val unset = computer.screen == null
    Page(computer.name, model::back, keys = {
        if (unset && computer.platform != Platform.WINDOWS) Key("Use the live screen", { model.change(computer.id) { it.copy(screen = ScreenMethod(ScreenKind.VNC, 5900)) } }, Modifier.fillMaxWidth(), filled = true)
        else Key("Try again", { session.start() }, Modifier.fillMaxWidth(), filled = true)
        Key("Edit ${computer.name}", { model.go(Route.Edit(computer.id)) }, Modifier.fillMaxWidth())
    }) {
        Head(if (unset) "See and control ${computer.name}" else "The screen isn’t available", if (unset) "Turn on screen sharing there first, if it isn’t on yet." else "${computer.name} is on, but it doesn’t share its screen.")
        Column(Modifier.padding(horizontal = 20.dp)) {
            when (computer.platform) {
                Platform.MAC -> Item("Turn on Screen Sharing", "In System Settings, under General, then Sharing", "screen")
                Platform.WINDOWS -> Item("Turn on screen sharing", "Run the setup script there again", "screen")
                Platform.LINUX -> Item("Turn on a VNC server", "Run the setup script there again", "screen")
            }
            if (!unset) Item("Check the screen port", "It is ${computer.screen?.port} now. 5900 is usual for VNC", "link")
        }
    }
}

/** Where the picture sits in its box. */
private class Viewport {
    var box by mutableStateOf(Size.Zero); var zoom by mutableFloatStateOf(1f); var offset by mutableStateOf(Offset.Zero)
    /** The part of the picture that fills the frame: one monitor. It glides to the next one. */
    var area by mutableStateOf(Rect.Zero)
    fun scale() = if (box.width <= 0f || box.height <= 0f || area.isEmpty) 1f else minOf(box.width / area.width, box.height / area.height) * zoom
    private fun place(at: Float, room: Float, content: Float) = if (content <= room) (room - content) / 2 else at.coerceIn(room - content, 0f)
    fun origin(): Offset { val k = scale(); return Offset(place(offset.x, box.width, area.width * k), place(offset.y, box.height, area.height * k)) }
    fun desk(at: Offset) = (at - origin()) / scale() + area.topLeft
    fun spot(desk: Offset) = origin() + (desk - area.topLeft) * scale()
    fun zoom(by: Float, center: Offset, moved: Offset) {
        val on = desk(center) - area.topLeft; zoom = (zoom * by).coerceIn(1f, 8f); offset = center + moved - on * scale(); offset = origin()
    }
    fun reset() { zoom = 1f; offset = Offset.Zero }
    /** Moves the picture along when the pointer nears the edge of what shows. */
    fun follow(pointer: Offset) {
        val at = spot(pointer); val rim = minOf(box.width, box.height) * .12f
        fun push(v: Float, room: Float) = if (v < rim) rim - v else if (v > room - rim) room - rim - v else 0f
        offset = origin() + Offset(push(at.x, box.width), push(at.y, box.height)); offset = origin()
    }
}

private enum class Doing { NOTHING, DRAG, SCROLL, ZOOM, SWIPED }

/** On the picture a finger touches things. On the trackpad it moves the pointer. Two and three fingers do the same on both. */
private fun Modifier.desk(session: ScreenSession, view: Viewport, shortcuts: DeskShortcuts, scope: CoroutineScope, trackpad: Boolean, touching: (Boolean) -> Unit) = pointerInput(session, trackpad) {
    val slop = 8.dp.toPx(); val perStep = when (session.computer.platform) { Platform.MAC -> 15f; Platform.WINDOWS -> 100f; Platform.LINUX -> 60f }
    var lastTap = 0L; var lastSpot = Offset.Zero; var glide: Job? = null; var rest = Offset.Zero
    /** The page follows the fingers, so moving them up scrolls down. */
    fun scroll(by: Offset) { rest -= by / view.scale() / perStep; val x = rest.x.toInt(); val y = rest.y.toInt(); rest -= Offset(x.toFloat(), y.toFloat()); session.wheel(x, y) }
    awaitEachGesture {
        val first = awaitFirstDown(requireUnconsumed = false); glide?.cancel(); touching(true)
        var most = 1; var doing = Doing.NOTHING; var start = first.position; var last = start; var spread = 0f; var startSpread = 0f
        val speed = VelocityTracker(); val began = first.uptimeMillis; var ended = began
        try {
            while (true) {
                val wait = 280 - (ended - began)
                val event = if (trackpad && most == 1 && doing == Doing.NOTHING && wait > 0) withTimeoutOrNull(wait) { awaitPointerEvent() } else awaitPointerEvent()
                if (event == null) { session.point(session.pointer, 1); doing = Doing.DRAG; continue } // Held still: the next move drags.
                ended = event.changes.maxOf { it.uptimeMillis }
                val down = event.changes.filter { it.pressed }; event.changes.forEach { it.consume() }
                if (down.isEmpty()) break
                val center = down.fold(Offset.Zero) { sum, it -> sum + it.position } / down.size.toFloat()
                val wide = down.map { (it.position - center).getDistance() }.average().toFloat()
                if (down.size > most) {
                    if (doing == Doing.DRAG) session.point(session.pointer, 0)
                    most = down.size; doing = Doing.NOTHING; start = center; last = center; startSpread = wide; spread = wide; rest = Offset.Zero; speed.resetTracking(); continue
                }
                if (down.size < most) continue // The other fingers are leaving too.
                val p = session.picture ?: continue; val moved = center - last
                when (most) {
                    1 -> if (trackpad) {
                        if (doing == Doing.NOTHING && (center - start).getDistance() > slop / 2) doing = Doing.SWIPED // A move, and no longer a tap.
                        if (doing != Doing.NOTHING) {
                            // Slow fingers are exact, fast ones cross the screen.
                            val fast = (moved.getDistance() / 6.dp.toPx()).coerceIn(.6f, 3f)
                            session.point(session.pointer + moved * fast / view.scale(), crosses = true); view.follow(session.pointer); last = center
                        }
                    } else {
                        if (doing == Doing.NOTHING && (center - start).getDistance() > slop) { doing = Doing.DRAG; session.point(view.desk(start), 0); session.point(view.desk(start), 1) }
                        if (doing == Doing.DRAG) session.point(view.desk(center), 1)
                    }
                    2 -> {
                        if (doing == Doing.NOTHING) { if (abs(wide - startSpread) > slop) doing = Doing.ZOOM else if ((center - start).getDistance() > slop) { doing = Doing.SCROLL; if (!trackpad) session.point(view.desk(start), 0) } }
                        if (doing == Doing.ZOOM && spread > 0f) view.zoom(wide / spread, last, moved)
                        if (doing == Doing.SCROLL) { scroll(moved); speed.addPosition(ended, center) }
                        if (doing != Doing.NOTHING) { last = center; spread = wide }
                    }
                    3 -> { val far = center - start; if (doing == Doing.NOTHING && far.getDistance() > 48.dp.toPx()) { doing = Doing.SWIPED
                        session.press((if (abs(far.x) > abs(far.y)) if (far.x < 0) shortcuts.right else shortcuts.left else if (far.y < 0) shortcuts.overview else shortcuts.windows).keys.toList()) } }
                }
            }
            val p = session.picture
            if (p != null && doing == Doing.NOTHING && ended - began < 500 && most <= 2) {
                if (!trackpad) {
                    // Two quick taps land on the same spot, so that they count as a double click.
                    val spot = if (ended - lastTap < 400 && (start - lastSpot).getDistance() < 24.dp.toPx()) lastSpot else start
                    session.point(view.desk(spot), 0); lastSpot = spot; lastTap = ended
                }
                session.click(if (most == 2) 4 else 1)
            }
            if (doing == Doing.SCROLL) speed.calculateVelocity().let { v ->
                var left = Offset(v.x, v.y).let { val s = it.getDistance(); val limit = 4000.dp.toPx(); if (s > limit) it * (limit / s) else it }
                glide = scope.launch { var then = withFrameNanos { it }
                    while (left.getDistance() > 25.dp.toPx()) { val now = withFrameNanos { it }; val t = (now - then) / 1e9f; then = now; scroll(left * t); left *= exp(-2f * t) } }
            }
        } finally { if (doing == Doing.DRAG) session.point(session.pointer, 0); touching(false) }
    }
}

@Composable private fun DeskPicture(session: ScreenSession, view: Viewport, showsPointer: Boolean, modifier: Modifier) {
    val paint = remember { Paint().apply { isFilterBitmap = true; isAntiAlias = false } }; val place = remember { android.graphics.Rect() }; val c = colors
    Box(modifier.clipToBounds().background(c.ground).onSizeChanged { view.box = it.toSize() }.semantics { contentDescription = "The screen of ${session.computer.name}" }) {
    Canvas(Modifier.fillMaxSize()) {
        session.frame.intValue
        if (session.picture == null) return@Canvas; val k = view.scale(); val at = view.spot(Offset.Zero)
        // Whole pixels, or a thin line shows where two pieces meet.
        fun x(v: Int) = Math.round(at.x + v * k)
        fun y(v: Int) = Math.round(at.y + v * k)
        val monitor = Rect(view.origin(), view.area.size * k)
        clipRect(monitor.left, monitor.top, monitor.right, monitor.bottom) { drawIntoCanvas { session.pieces?.all?.forEach { piece ->
            place.set(x(piece.x), y(piece.y), x(piece.x + piece.bitmap.width), y(piece.y + piece.bitmap.height))
            if (place.right > 0 && place.bottom > 0 && place.left < size.width && place.top < size.height) it.nativeCanvas.drawBitmap(piece.bitmap, null, place, paint)
        } } }
    }
    session.live?.takeIf { it.video }?.let { live -> LiveVideo(live, session, view) }
    Canvas(Modifier.fillMaxSize()) {
        if (session.picture == null) return@Canvas; val k = view.scale(); val at = view.spot(Offset.Zero)
        // The computer draws its own pointer, one trip later. This ring is where it will be.
        session.cursor?.let { val size = maxOf(k, 20.dp.toPx() / it.cursor.height); val spot = at + session.pointer * k; val left = spot.x - it.cursor.x * size; val top = spot.y - it.cursor.y * size
            place.set(left.toInt(), top.toInt(), (left + it.cursor.width * size).toInt(), (top + it.cursor.height * size).toInt()); drawIntoCanvas { canvas -> canvas.nativeCanvas.drawBitmap(it.bitmap, null, place, paint) } }
        if (showsPointer && session.cursor == null) { val spot = at + session.pointer * k; drawCircle(c.onInk, 9.dp.toPx(), spot, style = Stroke(4.dp.toPx())); drawCircle(c.ink, 9.dp.toPx(), spot, style = Stroke(2.dp.toPx())) }
    }
    }
}
/** Lies over the older picture, and is clear until its own first one is there. */
@Composable private fun LiveVideo(live: Live, session: ScreenSession, view: Viewport) = key(live) {
    // Read here, so that zooming and changing monitor move the video too.
    val origin = view.origin(); val size = view.area.size * view.scale(); val box = view.box; val shows = session.isLive()
    AndroidView({ context -> android.view.TextureView(context).apply { isOpaque = false; surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
        private var surface: android.view.Surface? = null
        override fun onSurfaceTextureAvailable(texture: android.graphics.SurfaceTexture, w: Int, h: Int) { surface = android.view.Surface(texture).also(live::showOn); Thread { runCatching { live.askKey() } }.start() }
        override fun onSurfaceTextureDestroyed(texture: android.graphics.SurfaceTexture): Boolean { live.showOn(null); surface?.release(); surface = null; return true }
        override fun onSurfaceTextureSizeChanged(texture: android.graphics.SurfaceTexture, w: Int, h: Int) {}
        override fun onSurfaceTextureUpdated(texture: android.graphics.SurfaceTexture) {}
    } } }, Modifier.fillMaxSize()) { if (box.width > 0 && box.height > 0) it.setTransform(android.graphics.Matrix().apply { setScale(size.width / box.width, size.height / box.height); postTranslate(origin.x, origin.y) }); it.alpha = if (shows) 1f else 0f }
}

@Composable private fun OpenScreen(model: AppModel, session: ScreenSession, clipboard: ClipboardManager, activity: Activity?) {
    val computer = session.computer; val view = remember { Viewport() }; val shortcuts = remember(computer.platform) { DeskShortcuts(computer.platform) }; val scope = rememberCoroutineScope(); val context = LocalContext.current
    var panel by remember { mutableStateOf(Panel.NONE) }; var onPad by remember { mutableStateOf(false) }
    val sideways = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp }
    BackHandler(panel != Panel.NONE) { panel = Panel.NONE }
    // The phone's keyboard belongs to the keyboard page only, also after turning the phone.
    fun hideKeyboard() { activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView).hide(WindowInsetsCompat.Type.ime()) } }
    LaunchedEffect(panel == Panel.KEYBOARD) { if (panel != Panel.KEYBOARD) hideKeyboard() }
    DisposableEffect(Unit) { onDispose { hideKeyboard() } }
    val picture = session.picture
    if (picture == null) { Page(computer.name, model::back) { Waiting("Waiting for the first picture", Modifier.padding(20.dp)) }; return }
    val area = session.area(picture); val still = remainStill()
    LaunchedEffect(area) {
        val from = view.area; if (from.isEmpty || still) view.area = area
        else animate(0f, 1f, animationSpec = tween(260, easing = CubicBezierEasing(.2f, 0f, 0f, 1f))) { t, _ -> view.area = androidx.compose.ui.geometry.lerp(from, area, t) }
    }
    fun turn() { activity?.requestedOrientation = if (sideways) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE; panel = Panel.NONE }
    fun toggle(to: Panel) { panel = if (panel == to) Panel.NONE else to }
    DisposableEffect(sideways) {
        val bars = activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        if (sideways) { bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE; bars?.hide(WindowInsetsCompat.Type.systemBars()) }
        onDispose { bars?.show(WindowInsetsCompat.Type.systemBars()) }
    }
    val touch: @Composable (Modifier) -> Unit = { DeskPicture(session, view, onPad, it.desk(session, view, shortcuts, scope, false) {}) }
    val panels: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            when (panel) {
                Panel.MENU -> {
                    Item("Shortcuts", icon = "keyboard") { panel = Panel.SHORTCUTS }; Item(if (sideways) "Turn upright" else "Turn sideways", icon = "turn", onClick = ::turn)
                    Item("Gestures", icon = "activity") { panel = Panel.GESTURES }; Item("Clipboard", icon = "clipboard") { panel = Panel.CLIPBOARD }; if (session.monitors.size > 1) Item(if (session.shown < 0) "Show one monitor" else "Show all monitors", icon = "screen") { view.reset(); session.show(if (session.shown < 0) 0 else -1); panel = Panel.NONE }
                    if (session.live != null) OnOff("Sound", !session.muted) { session.mute(!it) }
                    else if (computer.platform == Platform.MAC) Item("Get sound and smoother video", when (session.liveProblem) { "permission" -> "Allow Arrow Helper under Screen & System Audio Recording on the Mac"; else -> "Run the newest setup file on the Mac" })
                    else if (computer.platform != Platform.MAC && session.liveProblem != null) Item("No sound", if (computer.platform == Platform.LINUX) "Install pulseaudio-utils on this computer" else "This computer didn’t let Arrow listen to what it plays")
                    Item("Close the screen", icon = "close", onClick = model::back)
                }
                Panel.SHORTCUTS -> listOf("Desktop on the left" to shortcuts.left, "Desktop on the right" to shortcuts.right, shortcuts.overview.name to shortcuts.overview, shortcuts.windows.name to shortcuts.windows, shortcuts.search.name to shortcuts.search, shortcuts.switch.name to shortcuts.switch)
                    .forEach { (name, keys) -> Item(name) { session.press(keys.keys.toList()) } }
                Panel.GESTURES -> GESTURES.forEach { (title, rows) -> Words(title, Type.title, Modifier.padding(top = 16.dp, bottom = 8.dp)); rows.forEach { (how, what) -> Item(how, what) } }
                Panel.CLIPBOARD -> Clipboards(session, clipboard, context)
                else -> {}
            }
        }
    }
    if (sideways && panel != Panel.KEYBOARD) Row(Modifier.fillMaxSize().background(colors.ground)) { // To the very edges: a monitor is narrower than a phone, so the camera hides none of it.
        touch(Modifier.weight(1f).fillMaxHeight())
        if (panel != Panel.NONE) Column(Modifier.width(320.dp).fillMaxHeight()) { Side("Close this", "close") { panel = Panel.NONE }; panels() }
        else Column(Modifier.width(64.dp).fillMaxHeight(), Arrangement.SpaceEvenly, Alignment.CenterHorizontally) {
            Side("Close", "close", model::back); Side("Keyboard", "keyboard") { panel = Panel.KEYBOARD }; if (session.monitors.size > 1) Side("Next monitor, now " + session.monitorName(), "arrow-right") { view.reset(); session.nextMonitor(1) } else Side("Clipboard", "clipboard") { panel = Panel.CLIPBOARD }
            Side(shortcuts.overview.name, "screen") { session.press(shortcuts.overview.keys.toList()) }; Side("Turn", "turn", ::turn); Side("More", "more") { panel = Panel.MENU }
        }
    } else Page(computer.name, model::back, scroll = false, action = {
        val typing = panel == Panel.KEYBOARD
        Box(Modifier.heightIn(min = 44.dp).tap { panel = if (panel == Panel.NONE) Panel.MENU else Panel.NONE }.padding(horizontal = 4.dp), Alignment.Center) { Words(if (typing) "Hide" else if (panel == Panel.NONE) "More" else "Done", Type.label) }
    }) {
        if (panel == Panel.KEYBOARD) { touch(Modifier.weight(1f).fillMaxWidth()); Keyboard(session, shortcuts) }
        else {
            touch(Modifier.fillMaxWidth().aspectRatio((area.width / area.height).coerceIn(.9f, 3f)))
            if (panel != Panel.NONE) panels() else Column(Modifier.weight(1f).padding(20.dp, 12.dp), Arrangement.spacedBy(8.dp)) {
                if (session.monitors.size > 1) Monitors(session, view)
                Box(Modifier.weight(1f).fillMaxWidth().border(1.dp, colors.edge, Curve).semantics { contentDescription = "Trackpad" }.desk(session, view, shortcuts, scope, true) { onPad = it }, Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) { Words("Trackpad", Type.label); Words("One finger moves, a tap clicks.", Type.note, color = colors.soft) } }
                fun key(name: String, icon: String? = null, act: () -> Unit): @Composable (Modifier) -> Unit = { Key(name, act, it, height = 44.dp, icon = icon) }
                fun key(shortcut: DeskShortcut, name: String = shortcut.name, icon: String? = null) = key(name, icon) { session.press(shortcut.keys.toList()) }
                Keys(key(shortcuts.search), key(shortcuts.overview))
                Keys(key(shortcuts.left, "Desk", "arrow-left"), key(shortcuts.right, "Desk", "arrow-right"), key("Clipboard") { toggle(Panel.CLIPBOARD) })
                Key("Keyboard", { panel = Panel.KEYBOARD }, Modifier.fillMaxWidth(), filled = true, icon = "keyboard")
            }
        }
    }
}
/** Slides to the monitor beside this one, as they stand on the desk. */
private fun ScreenSession.nextMonitor(by: Int) = show((shown.coerceAtLeast(0) + by + monitors.size) % monitors.size)
private fun ScreenSession.monitorName() = if (shown < 0) "All monitors" else "Monitor ${shown + 1} of ${monitors.size}"
@Composable private fun Monitors(session: ScreenSession, view: Viewport) {
    fun go(by: Int) { view.reset(); session.nextMonitor(by) }
    var pulled by remember { mutableFloatStateOf(0f) }; val far = with(LocalDensity.current) { 40.dp.toPx() }
    Row(Modifier.fillMaxWidth().draggable(rememberDraggableState { pulled += it }, Orientation.Horizontal, onDragStarted = { pulled = 0f }, onDragStopped = { if (abs(pulled) > far) go(if (pulled < 0) 1 else -1) }), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Side("Monitor on the left", "arrow-left") { go(-1) }; Words(session.monitorName(), Type.label); Side("Monitor on the right", "arrow-right") { go(1) }
    }
}
@Composable private fun Side(name: String, icon: String, onClick: () -> Unit) = Box(Modifier.size(48.dp).tap(name, onClick = onClick), Alignment.Center) { Icon(icon, label = name) }

private val GESTURES = listOf(
    "On the picture" to listOf("Tap" to "Click", "Move one finger" to "Drag"),
    "On the trackpad" to listOf("Move one finger" to "Move the pointer", "Tap" to "Click", "Hold, then move" to "Drag"),
    "Everywhere" to listOf("Tap with two fingers" to "Right click", "Move two fingers" to "Scroll", "Pinch" to "Zoom", "Three fingers sideways" to "Change desktop", "Three fingers up" to "See every window", "Three fingers down" to "App windows or the desktop"),
)

@Composable private fun Clipboards(session: ScreenSession, clipboard: ClipboardManager, context: Context) {
    val name = session.computer.name; val theirs = session.theirText; var ours by remember { mutableStateOf(phoneText(clipboard, context)) }
    Column(Modifier.padding(vertical = 14.dp), Arrangement.spacedBy(8.dp)) {
        Words("On $name", Type.label); Words(theirs ?: "Copy something there and it shows here.", if (theirs != null) Type.data else Type.note, color = colors.soft, maxLines = 6)
        Key("Copy to this phone", { theirs?.let { session.onTheirText(it); ours = it } }, Modifier.fillMaxWidth(), filled = true, enabled = theirs != null)
        Spacer(Modifier.height(8.dp))
        Words("On this phone", Type.label); Words(ours ?: "Nothing yet.", if (ours != null) Type.data else Type.note, color = colors.soft, maxLines = 6)
        Key("Send to $name", { ours?.let { session.send(DeskInput.Clipboard(it)) } }, Modifier.fillMaxWidth(), enabled = ours != null)
    }
    OnOff("Share by itself", session.sharesText) { session.sharesText = it }
    Words("Both sides then always hold the same text.", Type.note, color = colors.soft)
}

/** The phone's own keyboard for letters, and rows for the keys it lacks. */
@Composable private fun Keyboard(session: ScreenSession, shortcuts: DeskShortcuts) = Column(Modifier.padding(12.dp, 6.dp), Arrangement.spacedBy(6.dp)) {
    val mac = session.computer.platform == Platform.MAC
    fun name(key: NamedKey) = when (key) { NamedKey.ALT -> if (mac) "opt" else "alt"; NamedKey.CMD -> if (mac) "cmd" else if (session.computer.platform == Platform.WINDOWS) "win" else "super"; else -> key.name.lowercase() }
    if (session.held.isNotEmpty()) Words(session.held.joinToString(" and ") { name(it) } + (if (session.held.size == 1) " is" else " are") + " held for the next key", Type.note, color = colors.soft)
    Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(5.dp)) {
        shortcuts.editing.forEach { DeskCap(it.name) { session.press(it.keys.toList()) } }
        for (key in NamedKey.entries.filter { it >= NamedKey.F1 }) DeskCap(key.name) { session.tap(DeskKey.Named(key)) }
        for (key in listOf(NamedKey.HOME, NamedKey.END, NamedKey.PAGE_UP, NamedKey.PAGE_DOWN, NamedKey.DELETE)) DeskCap(key.name.lowercase().replace('_', ' ')) { session.tap(DeskKey.Named(key)) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        for (key in listOf(NamedKey.ESC, NamedKey.TAB)) DeskCap(name(key), Modifier.weight(1f)) { session.tap(DeskKey.Named(key)) }
        for (key in listOf(NamedKey.SHIFT, NamedKey.CTRL, NamedKey.ALT, NamedKey.CMD)) DeskCap(name(key), Modifier.weight(1f), on = key in session.held) { if (!session.held.remove(key)) session.held.add(key) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) { for (key in listOf(NamedKey.LEFT, NamedKey.DOWN, NamedKey.UP, NamedKey.RIGHT)) DeskCap(key.name.lowercase(), Modifier.weight(1f), icon = "arrow-" + key.name.lowercase()) { session.tap(DeskKey.Named(key)) } }
    AndroidView({ TypingView(it, session) }, Modifier.size(1.dp))
}
@Composable private fun DeskCap(name: String, modifier: Modifier = Modifier, icon: String? = null, on: Boolean = false, onClick: () -> Unit) {
    val c = colors; val shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp)
    Box(modifier.height(44.dp).widthIn(min = 44.dp).background(if (on) c.level else c.ground, shape).border(1.dp, if (on) c.ink else c.edge, shape).tap(onClick = onClick)
        .semantics { contentDescription = name; if (on) stateDescription = "Held for the next key" }.padding(horizontal = 8.dp), Alignment.Center) { if (icon != null) Icon(icon) else Words(name, Type.label, maxLines = 1) }
}

/** Takes what the phone's keyboard, or one plugged in, types and passes it on at once. It keeps no text itself. */
private class TypingView(context: Context, private val session: ScreenSession) : View(context) {
    private val keyboard = context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
    init { isFocusable = true; isFocusableInTouchMode = true }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post { requestFocus(); keyboard.showSoftInput(this, 0) } }
    override fun onWindowFocusChanged(has: Boolean) { super.onWindowFocusChanged(has); if (has) { requestFocus(); keyboard.showSoftInput(this, 0) } }
    override fun onCheckIsTextEditor() = true
    override fun onCreateInputConnection(info: EditorInfo): InputConnection {
        // No suggestions, no learning: this may be a password.
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            private var composing = ""
            /** Some keyboards change a word while it is written. Only the difference is typed. */
            private fun replace(with: String) { val same = composing.commonPrefixWith(with).length; delete(composing.codePointCount(same, composing.length)); session.type(with.substring(same)) }
            private fun delete(count: Int) = repeat(count) { session.tap(DeskKey.Named(NamedKey.BACKSPACE)) }
            override fun setComposingText(text: CharSequence, at: Int): Boolean { replace("$text"); composing = "$text"; return true }
            override fun commitText(text: CharSequence, at: Int): Boolean { replace("$text"); composing = ""; return true }
            override fun finishComposingText(): Boolean { composing = ""; return true }
            override fun deleteSurroundingText(before: Int, after: Int): Boolean { delete(before); composing = composing.dropLast(before); repeat(after) { session.tap(DeskKey.Named(NamedKey.DELETE)) }; return true }
            override fun deleteSurroundingTextInCodePoints(before: Int, after: Int) = deleteSurroundingText(before, after)
            override fun performEditorAction(action: Int): Boolean { session.tap(DeskKey.Named(NamedKey.ENTER)); return true }
        }
    }
    override fun onKeyDown(code: Int, event: KeyEvent): Boolean = pass(event, true) || super.onKeyDown(code, event)
    override fun onKeyUp(code: Int, event: KeyEvent): Boolean = pass(event, false) || super.onKeyUp(code, event)
    private fun pass(event: KeyEvent, down: Boolean): Boolean {
        val key = NAMED[event.keyCode]?.let { DeskKey.Named(it) } ?: event.getUnicodeChar(event.metaState and (KeyEvent.META_SHIFT_MASK or KeyEvent.META_CAPS_LOCK_ON)).takeIf { it > 0 }?.let { DeskKey.Char(it) } ?: return false
        // With keys held on the screen, the whole combination goes out at once.
        if (session.held.isNotEmpty() && !KeyEvent.isModifierKey(event.keyCode)) { if (down) session.tap(key) } else session.send(DeskInput.Key(key, down))
        return true
    }
    private companion object { val NAMED = mapOf(
        KeyEvent.KEYCODE_SHIFT_LEFT to NamedKey.SHIFT, KeyEvent.KEYCODE_SHIFT_RIGHT to NamedKey.SHIFT, KeyEvent.KEYCODE_CTRL_LEFT to NamedKey.CTRL, KeyEvent.KEYCODE_CTRL_RIGHT to NamedKey.CTRL,
        KeyEvent.KEYCODE_ALT_LEFT to NamedKey.ALT, KeyEvent.KEYCODE_ALT_RIGHT to NamedKey.ALT, KeyEvent.KEYCODE_META_LEFT to NamedKey.CMD, KeyEvent.KEYCODE_META_RIGHT to NamedKey.CMD,
        KeyEvent.KEYCODE_ESCAPE to NamedKey.ESC, KeyEvent.KEYCODE_TAB to NamedKey.TAB, KeyEvent.KEYCODE_ENTER to NamedKey.ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER to NamedKey.ENTER, KeyEvent.KEYCODE_DEL to NamedKey.BACKSPACE, KeyEvent.KEYCODE_FORWARD_DEL to NamedKey.DELETE, KeyEvent.KEYCODE_INSERT to NamedKey.INSERT,
        KeyEvent.KEYCODE_DPAD_UP to NamedKey.UP, KeyEvent.KEYCODE_DPAD_DOWN to NamedKey.DOWN, KeyEvent.KEYCODE_DPAD_LEFT to NamedKey.LEFT, KeyEvent.KEYCODE_DPAD_RIGHT to NamedKey.RIGHT, KeyEvent.KEYCODE_MOVE_HOME to NamedKey.HOME, KeyEvent.KEYCODE_MOVE_END to NamedKey.END, KeyEvent.KEYCODE_PAGE_UP to NamedKey.PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN to NamedKey.PAGE_DOWN,
    ) + (0..11).associate { KeyEvent.KEYCODE_F1 + it to NamedKey.entries[NamedKey.F1.ordinal + it] } }
}
