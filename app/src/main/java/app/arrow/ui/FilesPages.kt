package app.arrow.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import app.arrow.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable fun SearchField(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val c = colors
    BasicTextField(value, onChange, modifier.fillMaxWidth().semantics { contentDescription = label }, singleLine = true, textStyle = Type.label.copy(color = c.ink), cursorBrush = SolidColor(c.ink),
        decorationBox = { field -> Box(Modifier.heightIn(min = 44.dp).border(1.dp, c.edge, Curve).padding(14.dp, 12.dp), Alignment.CenterStart) { if (value.isEmpty()) Words(label, Type.label, color = c.soft); field() } })
}
@Composable fun TextKey(text: String, onClick: () -> Unit) = Box(Modifier.heightIn(min = 44.dp).tap(onClick = onClick).padding(horizontal = 4.dp), Alignment.Center) { Words(text, Type.label) }
@Composable fun Panel(onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) = Dialog(onClose) {
    Column(Modifier.widthIn(max = 420.dp).fillMaxWidth().background(colors.ground, Curve).border(1.dp, colors.ink, Curve).verticalScroll(rememberScrollState()).padding(20.dp), Arrangement.spacedBy(8.dp), content = content)
}

private fun sizeOf(file: RemoteFile) = if (file.size < 0 || file.kind != RemoteFile.Kind.FILE) "" else size(file.size, 1000)

@Composable fun FilesPage(model: AppModel, computer: Computer) {
    val files = model.files(computer); val c = colors; val context = LocalContext.current; val scope = rememberCoroutineScope()
    LaunchedEffect(files) { if (files.folder == null) files.show() }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files.upload(it) }
    var menu by remember { mutableStateOf<RemoteFile?>(null) }; var renaming by remember { mutableStateOf<RemoteFile?>(null) }
    var deleting by remember { mutableStateOf<RemoteFile?>(null) }; var newFolder by remember { mutableStateOf(false) }
    val folder = files.folder
    fun open(file: RemoteFile) { when (file.kind) {
        RemoteFile.Kind.FOLDER -> files.show(file.path); RemoteFile.Kind.LINK -> files.follow(file) { model.go(Route.Preview(computer.id, file)) }; else -> model.go(Route.Preview(computer.id, file)) } }
    Page(computer.name, model::back, action = { Key("Upload", { pick.launch(arrayOf("*/*")) }, filled = true, enabled = folder != null, height = 40.dp) }, scroll = false) {
        if (folder != null) Crumbs(folder, files::show)
        SearchField("Find in ${folder?.substringAfterLast('/')?.ifEmpty { null } ?: "this folder"}", files.search, { files.search = it; files.found = null }, Modifier.padding(20.dp, 6.dp))
        files.problem?.let { Row(Modifier.padding(20.dp, 8.dp), Arrangement.spacedBy(6.dp)) { Icon("alert", 16.dp); Words(it, Type.note, Modifier.weight(1f)); TextKey("Try again") { files.show() } } }
        if (files.loading) Waiting(if (files.search.isNotBlank()) "Looking in every folder" else "Opening the folder", Modifier.padding(20.dp, 8.dp))
        val shown = files.shown
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(20.dp, 4.dp)) {
            items(shown, key = { it.path }) { file ->
                Rule()
                Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).heightIn(min = 60.dp).tap("Open") { open(file) }, Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                        Box(Modifier.size(40.dp).then(if (file.kind == RemoteFile.Kind.FILE) Modifier.border(1.dp, c.edge, RoundedCorner4) else Modifier), Alignment.Center) {
                            when (file.kind) { RemoteFile.Kind.FOLDER -> Icon("folder", 22.dp); RemoteFile.Kind.LINK -> Icon("link", 22.dp)
                                else -> { val end = file.name.substringAfterLast('.', "").uppercase(); if (end.length in 1..4) Words(end, Type.note.copy(fontWeight = FontWeight.Medium)) else Icon("file") } }
                        }
                        Column(Modifier.weight(1f)) {
                            Words(shownName(file.name), Type.label, maxLines = 2)
                            val under = if (files.found != null) parentOf(file.path) else sizeOf(file); if (under.isNotEmpty()) Words(under, Type.note, color = c.soft, maxLines = 1)
                        }
                    }
                    Box(Modifier.size(44.dp).tap { menu = file }, Alignment.Center) { Icon("more", label = "More for ${shownName(file.name)}") }
                }
            }
            if (!files.loading && folder != null) item {
                Rule()
                if (shown.isEmpty()) Column(Modifier.padding(vertical = 20.dp), Arrangement.spacedBy(8.dp)) {
                    if (files.search.isBlank()) { Words("${folder.substringAfterLast('/').ifEmpty { "This folder" }} is empty", Type.nameL); Words("Upload photos, videos or files from this phone, or make a folder.", Type.body, color = c.soft) }
                    else { Words("No file called “${files.search.trim()}”", Type.nameL); Words(if (files.found == null) "Arrow looked in this folder only." else "Arrow looked in every folder in here.", Type.body, color = c.soft) }
                }
                if (files.search.isNotBlank() && files.found == null) Key("Look in all folders in here", files::findEverywhere, Modifier.fillMaxWidth())
                val folders = shown.count { it.kind == RemoteFile.Kind.FOLDER }
                FlowRow(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Arrangement.Center) {
                    Box(Modifier.heightIn(min = 44.dp), Alignment.Center) { Words("$folders folder${if (folders == 1) "" else "s"}, ${shown.size - folders} file${if (shown.size - folders == 1) "" else "s"}", Type.note, color = c.soft) }
                    TextKey(if (files.hidden) "Leave out hidden" else "Show hidden") { files.hidden = !files.hidden }; TextKey("New folder") { newFolder = true }
                }
            }
        }
        Transfers(files)
    }
    menu?.let { file ->
        Panel({ menu = null }) {
            Words(shownName(file.name), Type.title)
            fun act(block: () -> Unit) = { menu = null; block() }
            Item("Open", icon = "eye", onClick = act { open(file) })
            if (file.kind != RemoteFile.Kind.FOLDER) { Item("Save to phone", icon = "download", onClick = act { files.save(file) }); Item("Share", icon = "share", onClick = act { files.share(file, context::shareFile) }) }
            Item("Rename", icon = "pencil", onClick = act { renaming = file })
            Item("Copy path", icon = "copy", onClick = act { (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Path", file.path)) })
            Item("Delete", icon = "trash", onClick = act { deleting = file })
        }
    }
    renaming?.let { file -> NameDialog("Rename ${if (file.kind == RemoteFile.Kind.FOLDER) "folder" else "file"}", "It stays in the same folder on ${computer.name}.", "Rename", file.name, computer.platform, { renaming = null }) { name ->
        files.change { rename(file.path, inside(file.folder, name)!!) } } }
    if (newFolder && folder != null) NameDialog("New folder", "It goes in ${folder.substringAfterLast('/').ifEmpty { "/" }} on ${computer.name}.", "Make it", "", computer.platform, { newFolder = false }) { name -> files.change { makeFolder(inside(folder, name)!!) } }
    deleting?.let { file -> Ask("Delete ${shownName(file.name)}?", "It is deleted from ${computer.name} for good. It does not go to the ${if (computer.platform == Platform.WINDOWS) "Recycle Bin" else "Trash"}.", "Delete", "Keep",
        { deleting = null; scope.launch { files.change { delete(file) }?.let { files.problem = it } } }, { deleting = null }) }
    files.question?.let { ClashDialog(it) }
}
private val RoundedCorner4 = androidx.compose.foundation.shape.RoundedCornerShape(4.dp)

fun Context.shareFile(uri: Uri) = startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(contentResolver.getType(uri) ?: "application/octet-stream")
    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

@Composable private fun Crumbs(folder: String, onShow: (String) -> Unit) {
    val scroll = rememberScrollState(); LaunchedEffect(folder) { withFrameNanos {}; scroll.scrollTo(scroll.maxValue) }
    val parts = folder.split('/').filter { it.isNotEmpty() }
    Row(Modifier.horizontalScroll(scroll).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        for (i in 0..parts.size) {
            val last = i == parts.size; val path = "/" + parts.take(i).joinToString("/")
            if (i > 1) Words("/", Type.label, color = colors.soft)
            Box(Modifier.heightIn(min = 44.dp).then(if (last) Modifier else Modifier.tap { onShow(path) }).padding(horizontal = 5.dp), Alignment.Center) {
                Words(if (i == 0) "/" else shownName(parts[i - 1]), if (last) Type.title else Type.label, color = if (last) colors.ink else colors.soft)
            }
        }
    }
}

@Composable private fun NameDialog(title: String, body: String, act: String, start: String, platform: Platform, onClose: () -> Unit, onName: suspend (String) -> String?) {
    var name by remember { mutableStateOf(start) }; var problem by remember { mutableStateOf<String?>(null) }; var busy by remember { mutableStateOf(false) }; val scope = rememberCoroutineScope()
    val go = { problem = nameProblem(name, platform); if (problem == null && !busy) { busy = true; scope.launch { problem = onName(name); busy = false; if (problem == null) onClose() } } }
    Panel(onClose) {
        Words(title, Type.nameL, Modifier.semantics { heading() }); Words(body, Type.body, color = colors.soft)
        Field("New name", name, { name = it; problem = null }, error = problem, options = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Text), onDone = go)
        Spacer(Modifier.height(4.dp)); Keys({ Key("Cancel", onClose, it) }, { Key(act, go, it, filled = true, enabled = name.isNotEmpty() && name != start && !busy) })
    }
}

@Composable private fun ClashDialog(question: ClashQuestion) {
    var all by remember(question) { mutableStateOf(false) }
    fun answer(clash: Clash) { question.answer.complete(clash to all) }
    Panel({ answer(Clash.SKIP) }) {
        Words("${shownName(question.name)} is already there", Type.nameL, Modifier.semantics { heading() }); Words("What should happen?", Type.body, color = colors.soft)
        if (question.others > 0) Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).toggleRow(all) { all = it }, Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Words("Do this for the other ${question.others} file${if (question.others == 1) "" else "s"}", Type.label, Modifier.weight(1f)); Box(Modifier.size(24.dp).border(1.dp, colors.ink, RoundedCorner4), Alignment.Center) { if (all) Icon("check", 16.dp) }
        }
        Key("Keep both", { answer(Clash.KEEP_BOTH) }, Modifier.fillMaxWidth(), filled = true)
        if (question.canReplace) Key("Replace", { answer(Clash.REPLACE) }, Modifier.fillMaxWidth())
        Key("Skip", { answer(Clash.SKIP) }, Modifier.fillMaxWidth())
    }
}
@Composable fun Modifier.toggleRow(on: Boolean, onChange: (Boolean) -> Unit) = tap(role = Role.Checkbox) { onChange(!on) }.semantics { toggleableState = androidx.compose.ui.state.ToggleableState(on) }

@Composable private fun Transfers(files: FilesModel) {
    val list = files.transfers; if (list.isEmpty()) return
    val busy = list.any { it.result == null }; val c = colors
    LaunchedEffect(busy) { if (!busy && list.all { it.result == "Done" || it.result == "Skipped" }) { delay(4_000); list.clear() } }
    Column(Modifier.padding(20.dp, 8.dp).fillMaxWidth().border(1.dp, c.ink, Curve).padding(14.dp), Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Words((if (list.first().up) "Uploading" else "Saving") + if (list.size == 1) " 1 file" else " ${list.size} files", Type.title)
            TextKey(if (busy) "Stop" else "Close") { if (busy) files.stop() else list.clear() }
        }
        Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
            list.forEach { t ->
                Row(Modifier.padding(vertical = 4.dp), Arrangement.spacedBy(12.dp)) {
                    Words(t.name, Type.note, Modifier.weight(1f)); Words(t.result ?: if (t.total > 0) "${(100 * t.done / t.total).coerceIn(0, 100)}%" else size(t.done, 1000), Type.note, Modifier.widthIn(max = 200.dp), c.soft)
                }
                if (t.result == null && t.total > 0) Canvas(Modifier.fillMaxWidth().height(4.dp)) { drawRect(c.line); drawRect(c.ink, size = size.copy(width = size.width * (t.done.toFloat() / t.total).coerceIn(0f, 1f))) }
            }
        }
        if (!list.first().up) Words("They go to Downloads on this phone.", Type.note, color = c.soft)
    }
}

private sealed interface Shown { class Picture(val image: Bitmap) : Shown; class Text(val text: String, val cut: Boolean) : Shown; class Table(val rows: List<List<String>>) : Shown; class Media(val file: File) : Shown; class Pdf(val file: File) : Shown; class None(val why: String) : Shown }

@Composable fun PreviewPage(model: AppModel, computer: Computer, file: RemoteFile) {
    val files = model.files(computer); val context = LocalContext.current; val c = colors
    var shown by remember { mutableStateOf<Shown?>(null) }; var done by remember { mutableLongStateOf(0L) }
    LaunchedEffect(file) {
        shown = try {
            when (typeOf(file.name)) {
                FileType.IMAGE -> files.copy(file, "preview") { done = it }.let { copy -> withContext(Dispatchers.IO) { try { Shown.Picture(decode(copy)) } finally { copy.delete() } } }
                FileType.MEDIA -> Shown.Media(files.copy(file, "preview") { done = it })
                FileType.PDF -> Shown.Pdf(files.copy(file, "preview") { done = it })
                FileType.OTHER -> Shown.None("Arrow can’t show this kind of file. Save or share it to open it in another app.")
                else -> { val bytes = files.read(file, LIMIT); val text = bytes.decodeToString()
                    if (bytes.any { it == 0.toByte() }) Shown.None("Arrow can’t show this kind of file. Save or share it to open it in another app.")
                    else if (typeOf(file.name) == FileType.TABLE) Shown.Table(parseTable(text, if (file.name.endsWith("tsv", true)) '\t' else ',')) else Shown.Text(text, bytes.size == LIMIT) }
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { Shown.None(if (e is FileProblem) e.message!! else if (e is ImageDecoder.DecodeException) "The picture can’t be read." else explain(e, computer.name)) }
    }
    DisposableEffect(file) { onDispose { File(context.cacheDir, "preview").deleteRecursively() } }
    Page(parentOf(file.path).substringAfterLast('/').ifEmpty { computer.name }, model::back, scroll = false, keys = {
        Column { Words(shownName(file.name), Type.title); Words(sizeOf(file), Type.note, color = c.soft) }
        Keys({ Key("Save to phone", { files.save(file); model.back() }, it, filled = true) }, { Key("Share", { files.share(file, context::shareFile) }, it) })
    }) {
        Box(Modifier.fillMaxSize(), Alignment.Center) {
            when (val s = shown) {
                null -> Waiting(if (done > 0 && file.size > 0) "Loading, ${100 * done / file.size}%" else "Loading", Modifier.padding(20.dp))
                is Shown.None -> Words(s.why, Type.body, Modifier.padding(20.dp), c.soft)
                is Shown.Picture -> Zoom { Image(s.image.asImageBitmap(), shownName(file.name), Modifier.fillMaxSize()) }
                is Shown.Text -> SelectionContainer { val lines = remember(s) { s.text.lines() }
                    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp)) { items(lines.size) { Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { Words("${it + 1}", Type.data, Modifier.width(36.dp), c.edge); Words(lines[it], Type.data) } }
                        if (s.cut) item { Words("Only the start is shown.", Type.note, Modifier.padding(vertical = 12.dp), c.soft) } } }
                is Shown.Table -> LazyColumn(Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp)) { items(s.rows.size) { y -> Row(Modifier.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) { s.rows[y].forEach { Words(it, if (y == 0) Type.label else Type.note, Modifier.width(140.dp).padding(end = 12.dp), maxLines = 2) } } } }
                is Shown.Media -> Player(s.file)
                is Shown.Pdf -> Pdf(s.file)
            }
        }
    }
}
private const val LIMIT = 256 shl 10
/** Big photos are made smaller while reading, so they don't fill the memory. */
private fun decode(file: File) = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE; var by = 1; while (maxOf(info.size.width, info.size.height) / by > 4096) by *= 2; decoder.setTargetSampleSize(by)
}
@Composable private fun Zoom(content: @Composable () -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }; var move by remember { mutableStateOf(Offset.Zero) }
    Box(Modifier.fillMaxSize().clipToBounds().pointerInput(Unit) { detectTransformGestures { _, pan, zoom, _ -> scale = (scale * zoom).coerceIn(1f, 8f)
        val x = size.width * (scale - 1) / 2; val y = size.height * (scale - 1) / 2; move = Offset((move.x + pan.x).coerceIn(-x, x), (move.y + pan.y).coerceIn(-y, y)) } }
        .graphicsLayer { scaleX = scale; scaleY = scale; translationX = move.x; translationY = move.y }) { content() }
}
@Composable private fun Player(file: File) {
    val context = LocalContext.current; var playing by remember { mutableStateOf(false) }; var at by remember { mutableIntStateOf(0) }; var length by remember { mutableIntStateOf(0) }; var broken by remember { mutableStateOf(false) }
    val view = remember { VideoView(context).apply { setOnPreparedListener { length = it.duration; seekTo(1) }; setOnCompletionListener { playing = false }; setOnErrorListener { _, _, _ -> broken = true; true }; setVideoPath(file.path) } }
    LaunchedEffect(playing) { while (playing) { at = view.currentPosition; delay(250) } }
    DisposableEffect(Unit) { onDispose { view.stopPlayback() } }
    fun time(ms: Int) = "%d:%02d".format(java.util.Locale.US, ms / 60000, ms / 1000 % 60)
    if (broken) return Words("The phone can’t play this file.", Type.body, Modifier.padding(20.dp), colors.soft)
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp), Arrangement.spacedBy(12.dp)) {
        AndroidView({ view }, Modifier.weight(1f).fillMaxWidth())
        val c = colors; Canvas(Modifier.fillMaxWidth().height(4.dp)) { drawRect(c.line); if (length > 0) drawRect(c.ink, size = size.copy(width = size.width * at / length)) }
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Words(time(at), Type.note, color = c.soft); Words(time(length), Type.note, color = c.soft) }
        fun jump(by: Int) { at = (view.currentPosition + by).coerceIn(0, maxOf(0, length)); view.seekTo(at) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Key("10 s back", { jump(-10_000) }, Modifier.weight(1f)); Key(if (playing) "Pause" else "Play", { if (playing) view.pause() else view.start(); playing = !playing }, Modifier.weight(1f)); Key("10 s on", { jump(10_000) }, Modifier.weight(1f))
        }
    }
}
@Composable private fun Pdf(file: File) {
    val renderer = remember { runCatching { PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) }.getOrNull() } ?: return Words("The document can’t be read.", Type.body, Modifier.padding(20.dp), colors.soft)
    DisposableEffect(Unit) { onDispose { synchronized(renderer) { renderer.close() } } }
    val width = 1080
    Zoom { LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) { items(renderer.pageCount) { index ->
        val page by produceState<Bitmap?>(null, index) { value = withContext(Dispatchers.IO) { synchronized(renderer) { runCatching { renderer.openPage(index).use { p ->
            Bitmap.createBitmap(width, (width.toLong() * p.height / p.width).toInt().coerceIn(1, 4096), Bitmap.Config.ARGB_8888).also { it.eraseColor(-1); p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) } } }.getOrNull() } } }
        val shown = page; if (shown == null) Box(Modifier.fillMaxWidth().aspectRatio(0.7f)) else Image(shown.asImageBitmap(), "Page ${index + 1}", Modifier.fillMaxWidth().aspectRatio(shown.width.toFloat() / shown.height))
    } } }
}
