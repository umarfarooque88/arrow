package app.arrow.ui

import android.Manifest
import android.content.pm.PackageManager
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.arrow.*
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors

@Composable fun ScanPage(model: AppModel) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var sending by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    Page("Computers", model::back, keys = {
        Key("Send the setup file to a computer", { sending = true }, Modifier.fillMaxWidth())
        Key("Type an address instead", { model.go(Route.Address()) }, Modifier.fillMaxWidth())
    }) {
        Box(Modifier.padding(20.dp, 4.dp).fillMaxWidth().height(300.dp).clip(Curve).background(Color(0xFF0A0A0B)).border(1.dp, colors.edge, Curve), Alignment.Center) {
            if (allowed) Camera { text ->
                try { model.scanned(parsePairingCode(text)); true } catch (e: PairingCodeError) { model.problem = e.message; false }
            } else Key("Open the camera", { ask.launch(Manifest.permission.CAMERA) }, Modifier.background(colors.ground, Curve))
            Line("M2 34V10a8 8 0 0 1 8-8h24M166 2h24a8 8 0 0 1 8 8v24M198 166v24a8 8 0 0 1-8 8h-24M34 198H10a8 8 0 0 1-8-8v-24", Size(200f, 200f), 220.dp, 2.5.dp, Color(0xFFECEDF0))
        }
        Problem(model)
        Head("Point at the code on the other computer")
        Column(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(10.dp)) {
            Words("No code there yet?", Type.title)
            Words("Send the setup file from here to the computer’s Downloads folder and run it there once. It turns on what Arrow needs, and shows the code.", Type.body, color = colors.soft)
            Command("Mac or Linux", "bash ~/Downloads/setup.sh"); Command("Windows", "powershell -ExecutionPolicy Bypass -File \"\$HOME\\Downloads\\setup.ps1\"")
            Rule()
            Words("On a Mac you can also do without it: turn on Remote Login in System Settings, General, Sharing. Then type its address here.", Type.body, color = colors.soft)
        }
    }
    if (sending) Ask("Which computer is it for?", "Send it with Tailscale, Quick Share, a cable or anything else that reaches the computer.", "Mac or Linux", "Windows",
        { sending = false; context.shareSetup("setup.sh") }, { sending = false; context.shareSetup("setup.ps1") }, onClose = { sending = false })
}
private fun android.content.Context.shareSetup(name: String) {
    val file = java.io.File(cacheDir, "shared").apply { mkdirs() }.resolve(name)
    // With this phone's public key in it, a Windows computer needs no password to pair.
    file.writeText(assets.open(name).use { it.readBytes().decodeToString() }.let { if (name.endsWith(".ps1")) withPhoneKey(it, authorizedKeyLine(DeviceKey.pair().public, KEY_LABEL)) else it })
    val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", file)
    startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).setType("application/octet-stream")
        .putExtra(android.content.Intent.EXTRA_STREAM, uri).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
}
@Composable private fun Command(name: String, text: String) { Rule(); Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { Words(name, Type.label, Modifier.width(112.dp)); Words(text, Type.data) } }

@Composable fun Problem(model: AppModel) { model.problem?.let { Row(Modifier.padding(20.dp, 8.dp), Arrangement.spacedBy(6.dp)) { Icon("alert", 16.dp); Words(it, Type.note) } } }

/** Reads codes on the phone itself. [onCode] returns true when the code was used, and scanning stops. */
@Composable private fun Camera(onCode: (String) -> Boolean) {
    val owner = LocalLifecycleOwner.current; val context = LocalContext.current; val latest by rememberUpdatedState(onCode)
    val view = remember { PreviewView(context) }
    val thread = remember { Executors.newSingleThreadExecutor() }
    var provider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    LaunchedEffect(Unit) {
        val camera = ProcessCameraProvider.awaitInstance(context); provider = camera
        val preview = androidx.camera.core.Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
        val reader = QRCodeReader(); val hints = mapOf(DecodeHintType.TRY_HARDER to true); var used = false; var last: String? = null
        val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        analysis.setAnalyzer(thread) { image ->
            image.use {
                val plane = it.planes[0]; val bytes = ByteArray(plane.buffer.remaining()); plane.buffer.get(bytes)
                // The last row can be shorter than the stride.
                val rows = minOf(it.height, bytes.size / plane.rowStride)
                val source = PlanarYUVLuminanceSource(bytes, plane.rowStride, rows, 0, 0, minOf(it.width, plane.rowStride), rows, false)
                val text = try { reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text } catch (_: ReaderException) { null } finally { reader.reset() }
                if (text != null) view.post { if (!used && text != last) { last = text; used = latest(text) } }
            }
        }
        camera.unbindAll(); camera.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
    }
    DisposableEffect(Unit) { onDispose { provider?.unbindAll(); thread.shutdown() } }
    AndroidView({ view }, Modifier.fillMaxSize())
}

private val PLAIN = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next)

@Composable fun AddressPage(model: AppModel, route: Route.Address) {
    var address by remember { mutableStateOf(route.address) }; var user by remember { mutableStateOf(route.user) }; var port by remember { mutableStateOf(route.port) }
    val ready = isAddress(address.trim()) && isPrintable(user.trim()) && parsePort(port.trim()) != null && model.busy == null
    val next = { if (ready) model.readFingerprint(address.trim(), user.trim(), parsePort(port.trim())!!) }
    Page("Add a computer", model::back, keys = { model.busy?.let { Waiting(it) }; Key("Continue", next, Modifier.fillMaxWidth(), filled = true, enabled = ready) }) {
        Head("Type an address", "You find the name in Tailscale on that computer.")
        Column(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(20.dp)) {
            Field("Tailscale name or address", address, { address = it }, mono = true, options = PLAIN)
            Field("Your user name there", user, { user = it }, mono = true, options = PLAIN)
            Field("SSH port", port, { port = it }, "Leave 22 unless you changed it.", mono = true, options = PLAIN.copy(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done), onDone = next)
        }
        Problem(model)
    }
}

@Composable fun FingerprintPage(model: AppModel, computer: Computer) = Page("Type an address", model::back, keys = {
    Key("They match", { model.go(Route.Password(computer, detect = true)) }, Modifier.fillMaxWidth(), filled = true)
    Key("They are different", { model.home() }, Modifier.fillMaxWidth())
}) {
    Head("Do these match?", "The setup script shows a fingerprint on ${computer.name}. One of those must be the same as this one, letter for letter.")
    Column(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(12.dp)) {
        Box(Modifier.fillMaxWidth().border(1.dp, colors.edge, Curve).padding(20.dp)) {
            Words("SHA256:\n" + computer.pins.first().removePrefix("SHA256:").chunked(4).chunked(4).joinToString("\n") { it.joinToString(" ") }, Type.data)
        }
        Words("If they differ, another computer may be answering. Stop here.", Type.note, color = colors.soft)
    }
}

@Composable fun PasswordPage(model: AppModel, route: Route.Password) {
    val computer = route.computer
    var password by remember { mutableStateOf("") }
    val window = LocalActivity.current?.window
    DisposableEffect(window) { window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE); onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) } }
    val ready = password.isNotEmpty() && model.busy == null
    val add = { if (ready) { val once = password.toCharArray(); password = ""; model.pair(route, once) } }
    Page("Add a computer", model::back, keys = { model.busy?.let { Waiting(it) }; Key(if (model.problem == null) "Add ${computer.name}" else "Try again", add, Modifier.fillMaxWidth(), filled = true, enabled = ready) }) {
        Head(if (model.problem == null) "Log in once" else "That didn’t work", "Use the password you log in with on that computer. On Windows, that is the account password, not the PIN.")
        Column(Modifier.padding(horizontal = 20.dp)) {
            Rule()
            Row(Modifier.heightIn(min = 60.dp).padding(vertical = 8.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                Drawing(computer.drawing, 48.dp)
                Column { Words(computer.name, Type.title); Words((if (route.detect) "" else computer.platform.label + ", ") + "${computer.user}@${computer.address}", Type.note, color = colors.soft) }
            }
            Spacer(Modifier.height(20.dp))
            Field("Password for ${computer.user}", password, { password = it }, "Arrow uses it once to add its own key, then forgets it.", model.problem, password = true,
                options = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done), onDone = add)
        }
    }
}

@Composable fun DonePage(model: AppModel, computer: Computer) = Page(null, {}, keys = {
    Key("Open ${computer.name}", { model.home(); model.open(computer) }, Modifier.fillMaxWidth(), filled = true); Key("Back to computers", model::home, Modifier.fillMaxWidth())
}) {
    Box(Modifier.padding(start = 20.dp, top = 40.dp, bottom = 12.dp)) { Drawing(computer.drawing, 168.dp) }
    Head("${computer.name} is ready", large = true)
    Column(Modifier.padding(horizontal = 20.dp)) {
        Item("Connected with this phone’s own key", "The password is forgotten", trailing = "check")
        Item("Its identity is saved", "Arrow stops if it ever changes", trailing = "check")
    }
}
