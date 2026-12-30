package app.arrow.ui

import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.arrow.R

class Colors(val ground: Color, val level: Color, val line: Color, val edge: Color, val soft: Color, val ink: Color, val onInk: Color)
private val Light = Colors(Color(0xFFFCFCFC), Color(0xFFDEDEE1), Color(0xFFE6E6E8), Color(0xFF85878E), Color(0xFF55575E), Color(0xFF0A0A0B), Color(0xFFFCFCFC))
private val Dark = Colors(Color(0xFF0A0A0B), Color(0xFF2A2B2F), Color(0xFF1F2023), Color(0xFF6B6E76), Color(0xFFA3A6AE), Color(0xFFECEDF0), Color(0xFF0A0A0B))
private val LocalColors = staticCompositionLocalOf { Light }
val colors: Colors @Composable @ReadOnlyComposable get() = LocalColors.current

@Composable fun ArrowTheme(content: @Composable () -> Unit) {
    val c = if (isSystemInDarkTheme()) Dark else Light
    // Selected text is blue unless told otherwise.
    CompositionLocalProvider(LocalColors provides c, LocalTextSelectionColors provides TextSelectionColors(c.ink, c.ink.copy(alpha = 0.25f)), content = content)
}

private fun manrope(weight: FontWeight) = Font(R.font.manrope, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))
private val Words = FontFamily(manrope(FontWeight.Normal), manrope(FontWeight.Medium), manrope(FontWeight.SemiBold))
private val Mono = FontFamily(Font(R.font.plex_mono, FontWeight.Normal), Font(R.font.plex_mono_medium, FontWeight.Medium))

object Type {
    private fun words(size: Int, line: Int, weight: FontWeight, spacing: Float = 0f) =
        TextStyle(fontFamily = Words, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, letterSpacing = spacing.em)
    val nameXl = words(36, 42, FontWeight.SemiBold, -0.03f)
    val nameL = words(24, 30, FontWeight.SemiBold, -0.02f)
    val title = words(18, 24, FontWeight.SemiBold, -0.01f)
    val body = words(16, 24, FontWeight.Normal)
    val label = words(15, 20, FontWeight.Medium)
    val note = words(13, 18, FontWeight.Normal)
    val data = TextStyle(fontFamily = Mono, fontSize = 14.sp, lineHeight = 20.sp)
}
val Curve = RoundedCornerShape(8.dp)

@Composable fun Words(text: String, style: TextStyle, modifier: Modifier = Modifier, color: Color = colors.ink, maxLines: Int = Int.MAX_VALUE) =
    BasicText(text, modifier, style.copy(color = color), maxLines = maxLines, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)

/** From 1.3 times the normal text size, keys go under each other and gauges lie flat. */
@Composable fun largeText() = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f

@Composable fun Line(path: String, box: Size, size: Dp, stroke: Dp, color: Color, dashed: Boolean = false, label: String? = null) {
    val shape = remember(path) { PathParser().parsePathString(path).toPath() }
    Canvas(Modifier.size(size, size * (box.height / box.width)).then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier)) {
        val k = this.size.width / box.width
        val w = stroke.toPx() / k
        scale(k, Offset.Zero) {
            drawPath(shape, color, style = Stroke(w, cap = StrokeCap.Round, join = StrokeJoin.Round,
                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(w * 2, w * 2.6f)) else null))
        }
    }
}
@Composable fun Icon(name: String, size: Dp = 18.dp, color: Color = colors.ink, label: String? = null, stroke: Dp = 1.75.dp) =
    Line(ICONS.getValue(name), Size(18f, 18f), size, stroke, color, label = label)
@Composable fun Drawing(name: String, size: Dp, color: Color = colors.ink, dashed: Boolean = false) =
    Line(DRAWINGS[name] ?: DRAWINGS.getValue("desktop-pc"), Size(96f, 72f), size, 1.75.dp, color, dashed)
@Composable fun Mark(size: Dp) = Line(MARK, Size(24f, 24f), size, 1.75.dp, colors.ink)

/** Pressed shows `level`, focus a 3dp outline. Used by everything that can be tapped. */
@Composable fun Modifier.tap(label: String? = null, enabled: Boolean = true, pressed: Color = colors.level, role: Role = Role.Button, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    val down by source.collectIsPressedAsState(); val focused by source.collectIsFocusedAsState()
    val fill by animateColorAsState(if (down) pressed else Color.Transparent, tween(120), label = "press")
    val ink = colors.ink
    return this.drawBehind { drawRoundRect(fill, cornerRadius = CornerRadius(8.dp.toPx())) }
        .then(if (focused) Modifier.border(3.dp, ink, Curve) else Modifier)
        .clickable(source, null, enabled, label, role, onClick)
}

@Composable fun Key(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, filled: Boolean = false, enabled: Boolean = true, height: Dp = 52.dp, icon: String? = null) {
    val c = colors
    val words = if (!enabled) c.soft else if (filled) c.onInk else c.ink
    val source = remember { MutableInteractionSource() }
    val down by source.collectIsPressedAsState(); val focused by source.collectIsFocusedAsState()
    val fill by animateColorAsState(when { !enabled -> Color.Transparent; filled -> if (down) c.soft else c.ink; down -> c.level; else -> Color.Transparent }, tween(120), label = "key")
    Row(
        modifier.heightIn(min = height).then(if (focused) Modifier.border(3.dp, c.ink, Curve) else Modifier)
            .drawBehind {
                val r = CornerRadius(8.dp.toPx()); val w = 1.dp.toPx()
                drawRoundRect(fill, cornerRadius = r)
                if (!filled || !enabled) drawRoundRect(c.edge, Offset(w / 2, w / 2), Size(size.width - w, size.height - w), r,
                    Stroke(w, pathEffect = if (enabled) null else PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))))
            }
            .clickable(source, null, enabled, role = Role.Button, onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, 16.dp, words)
        Words(text, Type.label.copy(textAlign = TextAlign.Center), color = words)
    }
}

/** Keys side by side, or under each other when the text is large. */
@Composable fun Keys(vararg keys: @Composable (Modifier) -> Unit) =
    if (largeText()) Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { keys.forEach { it(Modifier.fillMaxWidth()) } }
    else Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { keys.forEach { it(Modifier.weight(1f)) } }

@Composable fun Field(
    label: String, value: String, onChange: (String) -> Unit, note: String? = null, error: String? = null, mono: Boolean = false,
    password: Boolean = false, options: KeyboardOptions = KeyboardOptions.Default, onDone: () -> Unit = {},
) {
    val c = colors
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    var shown by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Words(label, Type.label)
        BasicTextField(value, onChange, Modifier.fillMaxWidth().semantics { contentDescription = label; if (error != null) error(error) },
            textStyle = (if (mono) Type.data else Type.label).copy(color = c.ink), singleLine = true, interactionSource = source,
            keyboardOptions = options, keyboardActions = KeyboardActions(onAny = { onDone() }), cursorBrush = SolidColor(c.ink),
            visualTransformation = if (password && !shown) PasswordVisualTransformation() else VisualTransformation.None,
            decorationBox = { field ->
                Row(Modifier.heightIn(min = 48.dp).border(if (focused || error != null) 2.dp else 1.dp, if (focused || error != null) c.ink else c.edge, Curve)
                    .padding(start = 14.dp, end = if (password) 4.dp else 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).padding(vertical = 12.dp)) { field() }
                    if (password) Box(Modifier.size(44.dp).tap(if (shown) "Hide password" else "Show password") { shown = !shown }, Alignment.Center) {
                        Icon("eye", label = if (shown) "Hide password" else "Show password", color = if (shown) c.ink else c.soft)
                    }
                }
            })
        if (error != null) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { Icon("alert", 16.dp); Words(error, Type.note) }
        else if (note != null) Words(note, Type.note, color = c.soft)
    }
}

@Composable fun Rule() = Box(Modifier.fillMaxWidth().height(1.dp).background(colors.line))

@Composable fun Item(title: String, note: String? = null, icon: String? = null, trailing: String? = null, onClick: (() -> Unit)? = null) {
    Rule()
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).then(if (onClick != null) Modifier.tap(onClick = onClick) else Modifier).padding(vertical = 8.dp),
        Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        if (icon != null) Icon(icon)
        Column(Modifier.weight(1f)) { Words(title, Type.label); if (note != null) Words(note, Type.note, color = colors.soft) }
        if (trailing != null) Icon(trailing, 16.dp)
    }
}

@Composable fun remainStill(): Boolean {
    val resolver = LocalContext.current.contentResolver
    return remember { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
}

@Composable fun Waiting(text: String, modifier: Modifier = Modifier) = Column(modifier.semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(10.dp)) {
    val c = colors
    Words(text, Type.label)
    val at = if (remainStill()) 0.5f else rememberInfiniteTransition(label = "wait").animateFloat(0f, 1f,
        infiniteRepeatable(tween(1400, easing = CubicBezierEasing(.4f, 0f, .2f, 1f)), RepeatMode.Reverse), label = "travel").value
    Canvas(Modifier.fillMaxWidth().height(4.dp)) {
        val r = CornerRadius(size.height); drawRoundRect(c.line, cornerRadius = r)
        drawRoundRect(c.ink, Offset(size.width * .68f * at, 0f), Size(size.width * .32f, size.height), r)
    }
}

/** Arrow's mark, drawn as far up as [part] of something is done. */
@Composable fun FillingMark(part: Float, modifier: Modifier = Modifier) {
    val path = "M0 0" + MARK.substringAfter("M5 3"); val box = Size(14.5f, 16.5f); val stroke = 6.dp // Without the space around it.
    Box(modifier.semantics { progressBarRangeInfo = ProgressBarRangeInfo(part, 0f..1f) }.padding(stroke / 2)) {
        Line(path, box, 96.dp, stroke, colors.level)
        Box(Modifier.drawWithContent {
            val edge = stroke.toPx(); val high = size.height + 2 * edge
            clipRect(-edge, size.height + edge - high * part, size.width + edge, size.height + edge) { this@drawWithContent.drawContent() }
        }) { Line(path, box, 96.dp, stroke, colors.ink) }
    }
}

/** A screen with one way back, words at the top, and its keys at the bottom. */
@Composable fun Page(back: String?, onBack: () -> Unit, action: @Composable () -> Unit = {}, keys: (@Composable ColumnScope.() -> Unit)? = null, scroll: Boolean = true, content: @Composable ColumnScope.() -> Unit) =
    Box(Modifier.fillMaxSize().background(colors.ground).safeDrawingPadding(), Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 560.dp).fillMaxSize()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 20.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                if (back != null) Row(Modifier.weight(1f, false).heightIn(min = 44.dp).tap("Back", onClick = onBack), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    Icon("arrow-left"); Words(back, Type.title)
                } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { Mark(22.dp); Words("Arrow", Type.title) }
                action()
            }
            Column(Modifier.weight(1f).then(if (scroll) Modifier.verticalScroll(rememberScrollState()) else Modifier), content = content)
            if (keys != null) Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 16.dp), Arrangement.spacedBy(8.dp), content = keys)
        }
    }

@Composable fun Head(title: String, body: String? = null, large: Boolean = false) = Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 20.dp), Arrangement.spacedBy(8.dp)) {
    Words(title, if (large) Type.nameXl else Type.nameL, Modifier.semantics { heading() })
    if (body != null) Words(body, Type.body, color = colors.soft)
}

/** The filled key is always the safe one. */
@Composable fun Ask(title: String, body: String, act: String, keep: String, onAct: () -> Unit, onKeep: () -> Unit, quote: String? = null, onClose: () -> Unit = onKeep) =
    androidx.compose.ui.window.Dialog(onClose) {
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth().background(colors.ground, Curve).border(1.dp, colors.ink, Curve).padding(20.dp), Arrangement.spacedBy(8.dp)) {
            Words(title, Type.nameL, Modifier.semantics { heading() }); Words(body, Type.body, color = colors.soft)
            if (quote != null) Box(Modifier.padding(top = 8.dp).fillMaxWidth().heightIn(max = 220.dp).border(1.dp, colors.edge, Curve).verticalScroll(rememberScrollState()).padding(14.dp)) { Words(quote, Type.data) }
            Spacer(Modifier.height(8.dp))
            Keys({ Key(act, onAct, it) }, { Key(keep, onKeep, it, filled = true) })
        }
    }

/** How full something is. Upright normally, flat with large text. */
@Composable fun Gauge(name: String, value: String, level: Double?, modifier: Modifier = Modifier) {
    val c = colors; val flat = largeText()
    val shown by animateFloatAsState((level ?: 0.0).toFloat(), tween(if (remainStill()) 0 else 220), label = "level")
    val bar: @Composable () -> Unit = {
        Canvas(Modifier.fillMaxWidth().height(if (flat) 24.dp else 168.dp).clip8()) {
            val w = 1.dp.toPx()
            if (flat) { drawRect(c.level, size = Size(size.width * shown, size.height)); drawLine(c.ink, Offset(size.width * shown, 0f), Offset(size.width * shown, size.height), w) }
            else { val y = size.height * (1 - shown); drawRect(c.level, Offset(0f, y), Size(size.width, size.height - y)); if (level != null) drawLine(c.ink, Offset(0f, y), Offset(size.width, y), w) }
            drawRoundRect(c.ink, Offset(w / 2, w / 2), Size(size.width - w, size.height - w), CornerRadius(8.dp.toPx()), Stroke(w))
        }
    }
    Column(modifier.semantics(mergeDescendants = true) {}, Arrangement.spacedBy(4.dp)) {
        if (!flat) { bar(); Spacer(Modifier.height(2.dp)) }
        Words(name, Type.label); Words(value, Type.note, color = c.soft)
        if (flat) bar()
    }
}
private fun Modifier.clip8() = this.then(Modifier.graphicsLayer { shape = Curve; clip = true })
