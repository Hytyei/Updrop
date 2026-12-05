package app.updrop

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.updrop.ui.AddSheet
import app.updrop.ui.C
import app.updrop.ui.DetailScreen
import app.updrop.install.Installer
import app.updrop.install.Source
import app.updrop.ui.HomeScreen
import app.updrop.ui.InstallScreen
import app.updrop.ui.Motion
import app.updrop.ui.SearchScreen
import app.updrop.ui.MainViewModel
import app.updrop.ui.SettingsSheet
import app.updrop.ui.UpdropTheme
import app.updrop.work.Notifier

class UpdropApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannel(this)
        Installer.cleanup(this)
    }
}

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private var sharedText by mutableStateOf<String?>(null)
    private var showAdd by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {}.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (savedInstanceState == null) handle(intent)
        // re-read installed versions whenever the user comes back (e.g. after installing an update)
        lifecycle.addObserver(LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) vm.onResume(this) })

        setContent {
            UpdropTheme {
                val open by vm.open.collectAsState()
                val searching by vm.searching.collectAsState()
                val install by Installer.state.collectAsState()
                val screen = open ?: if (searching) SEARCH else HOME
                val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) Installer.install(this@MainActivity, Source.Content(uri))
                }
                var showSettings by androidx.compose.runtime.remember { mutableStateOf(false) }
                BackHandler(screen != HOME) { if (open != null) vm.openApp(null) else vm.closeSearch() }
                Box(Modifier.fillMaxSize().background(C.Black)) {
                    AnimatedContent(
                        targetState = screen,
                        transitionSpec = {
                            // deeper screens slide in from the side; going back is quicker
                            val forward = depth(targetState) > depth(initialState)
                            val shift = if (forward) 1 else -1
                            (fadeIn(tween(240, easing = Motion.EaseOut)) + slideInHorizontally(tween(240, easing = Motion.EaseOut)) { shift * it / 12 })
                                .togetherWith(fadeOut(tween(Motion.EXIT, easing = Motion.EaseOut)) + slideOutHorizontally(tween(Motion.EXIT, easing = Motion.EaseOut)) { -shift * it / 20 })
                        },
                        label = "nav",
                    ) { target ->
                        when (target) {
                            HOME -> HomeScreen(vm, onAdd = { showAdd = true }, onSettings = { showSettings = true }, onFile = { picker.launch(arrayOf("*/*")) })
                            SEARCH -> SearchScreen(vm)
                            else -> DetailScreen(vm, target, onBack = { vm.openApp(null) })
                        }
                    }
                    if (showAdd) AddSheet(vm, sharedText) { showAdd = false; sharedText = null }
                    if (showSettings) SettingsSheet(vm) { showSettings = false }
                    // the installer covers everything; it rises like a drawer and leaves faster than it came
                    var shown by androidx.compose.runtime.remember { mutableStateOf(install) }
                    if (install != null) shown = install
                    AnimatedVisibility(
                        visible = install != null,
                        enter = slideInVertically(tween(Motion.SHEET, easing = Motion.Drawer)) { it / 6 } + fadeIn(tween(Motion.BASE, easing = Motion.EaseOut)),
                        exit = slideOutVertically(tween(Motion.EXIT, easing = Motion.EaseOut)) { it / 10 } + fadeOut(tween(Motion.EXIT)),
                    ) { shown?.let { InstallScreen(vm, it) } }
                }
            }
        }
    }

    override fun onStart() { super.onStart(); Installer.uiVisible = true }
    override fun onStop() { Installer.uiVisible = false; super.onStop() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        intent ?: return
        intent.getStringExtra(EXTRA_PAGE)?.let { vm.openApp(it) }
        // "Open with Updrop" on a package file
        if (intent.action == Intent.ACTION_VIEW) intent.data?.let { uri ->
            // content:// only, and never our own provider: another app must not point Updrop at Updrop's private files
            if (uri.scheme != "content" || uri.authority?.startsWith(packageName) == true) return@let
            if (!Installer.install(this, Source.Content(uri)))
                android.widget.Toast.makeText(this, "Finish the current install first, then open that file again", android.widget.Toast.LENGTH_LONG).show()
        }
        if (intent.action == Intent.ACTION_SEND) {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let { sharedText = it; showAdd = true }
        }
    }

    companion object {
        const val EXTRA_PAGE = "page"
        private const val HOME = "home"
        private const val SEARCH = "search"
        private fun depth(screen: String) = when (screen) { HOME -> 0; SEARCH -> 1; else -> 2 }
    }
}
