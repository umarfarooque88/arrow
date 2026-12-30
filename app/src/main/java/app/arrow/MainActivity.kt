package app.arrow

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.*
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.arrow.ui.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()
    private val mayNotify = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {}

    override fun onStart() { super.onStart(); Notices.visible = true; model.lookForUpdate() }
    override fun onStop() { Notices.visible = false; super.onStop() }
    /** Once, and only when there is something to tell about. */
    private fun askToNotify() {
        val memory = Notices.memory(this); if (android.os.Build.VERSION.SDK_INT < 33 || memory.getBoolean("askedToNotify", false)) return
        memory.edit().putBoolean("askedToNotify", true).apply(); mayNotify.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge()
        model.activity = WeakReference(this)
        if (state == null && intent.getBooleanExtra("demo", false)) model.showDemo(true)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { model.start().join(); while (true) { delay(30_000); model.lookForUpdate(); if (!model.locked) model.refresh().join() } }
        }
        setContent {
            ArrowTheme {
                BackHandler(model.stack.size > 1) { val at = model.stack.last(); val up = (at as? Route.Files)?.let { model.find(it.id) }?.let { model.files(it) }?.takeIf { it.canGoUp }
                    if (up != null) up.goUp() else model.back() }
                val atHome = !model.locked && model.stack.last() == Route.Home
                LaunchedEffect(atHome, model.saved.computers.isEmpty()) { if (atHome && !model.demo && model.saved.computers.isNotEmpty()) askToNotify() }
                if (atHome && model.offers) model.release?.let { UpdateQuestion(model, it) }
                if (model.locked) UnlockPage(model) else {
                    val still = remainStill()
                    AnimatedContent(model.stack.last(), label = "open", transitionSpec = {
                        if (still) EnterTransition.None togetherWith ExitTransition.None
                        else (fadeIn(tween(220, easing = CubicBezierEasing(.2f, 0f, 0f, 1f))) togetherWith fadeOut(tween(90)))
                    }) { route ->
                        when (route) {
                            Route.Home -> HomePage(model)
                            Route.Scan -> ScanPage(model)
                            is Route.Address -> AddressPage(model, route)
                            is Route.Fingerprint -> FingerprintPage(model, route.computer)
                            is Route.Password -> PasswordPage(model, route)
                            is Route.Done -> model.find(route.id)?.let { DonePage(model, it) }
                            is Route.Detail -> model.find(route.id)?.let { ComputerPage(model, it) }
                            is Route.CantReach -> CantReachPage(model, route.computer)
                            is Route.Changed -> ChangedPage(model, route.computer)
                            is Route.Terminal -> model.find(route.id)?.let { CommandsRunPage(model, it) }
                            is Route.FullTerminal -> model.find(route.id)?.let { FullTerminalPage(model, it) }
                            is Route.Screen -> model.find(route.id)?.let { ScreenPage(model, it) }
                            is Route.Files -> model.find(route.id)?.let { FilesPage(model, it) }
                            is Route.Preview -> model.find(route.id)?.let { PreviewPage(model, it, route.file) }
                            is Route.Processes -> model.find(route.id)?.let { ProcessesPage(model, it) }
                            is Route.Power -> model.find(route.id)?.let { PowerPage(model, it) }
                            is Route.Commands -> model.find(route.id)?.let { CommandsPage(model, it) }
                            is Route.EditCommand -> model.find(route.id)?.let { EditCommandPage(model, it, route.command) }
                            is Route.Wake -> model.find(route.id)?.let { WakePage(model, it) }
                            is Route.Look -> model.find(route.id)?.let { LookPage(model, it) }
                            is Route.Edit -> model.find(route.id)?.let { EditComputerPage(model, it) }
                            Route.Licenses -> LicensesPage(model)
                            Route.Update -> UpdatePage(model)
                            is Route.License -> LicensePage(model, route)
                        }
                    }
                }
            }
        }
    }
}
