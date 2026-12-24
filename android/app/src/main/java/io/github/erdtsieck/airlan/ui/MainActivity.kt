package io.github.erdtsieck.airlan.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.erdtsieck.airlan.discovery.Discovery
import io.github.erdtsieck.airlan.R
import io.github.erdtsieck.airlan.timer.AlarmTimerScheduler
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge to edge: from Android 15 every app is drawn so. Before that the window is told
        // here, and the bars' colours come from the theme. Not enableEdgeToEdge(): it sets them
        // in code, with calls Android 15 deprecated, and Play flags every app that contains them.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            AirLanTheme {
                App(vm)
            }
        }
    }
}

@Composable
private fun App(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = androidx.compose.ui.platform.LocalContext.current

    // The local network permission (Android 17+) gates real units only; the app itself, and
    // the demo unit, work without it. The ViewModel knows whether it is granted (see
    // Discovery.localNetworkAllowed); this only asks for it and notices when it changes.
    var askedOnce by rememberSaveable { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        askedOnce = true
        vm.networkPermissionChanged()
    }
    LifecycleResumeEffect(Unit) {
        vm.networkPermissionChanged()
        onPauseOrDispose {}
    }
    val permission = NetworkPermission(
        denied = askedOnce,
        onAllow = { request.launch(Discovery.LOCAL_NETWORK_PERMISSION) },
        onSettings = {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
        },
    )

    LaunchedEffect(Unit) { vm.scanIfEmpty() }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                vm.refresh()
                delay(10_000)
            }
        }
    }

    // A timer or rule the user set, held while they are asked for the exact-alarm permission.
    var exactAlarmAsk by remember { mutableStateOf<(() -> Unit)?>(null) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    fun startTimer(set: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            // Only used to say so when a timer could not switch a unit.
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        set()
    }

    /** Every timer and schedule rule goes through here: ask for exact alarms first if they are not allowed. */
    fun requestTimer(set: () -> Unit) {
        if (AlarmTimerScheduler.canScheduleExact(context)) startTimer(set) else exactAlarmAsk = set
    }

    exactAlarmAsk?.let { set ->
        ExactAlarmDialog(
            onAllow = {
                exactAlarmAsk = null
                startTimer(set)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.startActivity(
                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.fromParts("package", context.packageName, null)),
                    )
                }
            },
            onSkip = {
                exactAlarmAsk = null
                startTimer(set)
            },
        )
    }

    // Read in composition rather than through the context, so they follow a change of language.
    val diagnosticsSubject = stringResource(R.string.diagnostics_subject)
    val shareDiagnostics = stringResource(R.string.share_diagnostics)
    when {
        state.screen == Screen.SCHEDULE && state.selected != null -> ScheduleScreen(
            state = state,
            unit = state.selected!!,
            onBack = { vm.showSchedule(false) },
            newRuleId = vm::newRuleId,
            onSave = { rule -> requestTimer { vm.saveRule(rule) } },
            onDelete = vm::deleteRule,
            onEnable = { id, enabled -> if (enabled) requestTimer { vm.enableRule(id, true) } else vm.enableRule(id, false) },
            onSkip = vm::skipNext,
            onUnskip = vm::unskip,
            onPause = vm::pauseSchedule,
            onDismissStatus = vm::dismissStatus,
        )
        state.screen == Screen.MANAGE || (state.loaded && state.units.isEmpty()) -> ManageScreen(
            state = state,
            permission = permission,
            onDone = { vm.showManage(false) },
            onScan = vm::scan,
            onAdd = vm::add,
            onDemo = vm::addDemo,
            onRename = vm::rename,
            onMove = vm::move,
            onForget = vm::forget,
            onShareDiagnostics = { id ->
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, diagnosticsSubject)
                    .putExtra(Intent.EXTRA_TEXT, vm.diagnostics(id))
                context.startActivity(Intent.createChooser(send, shareDiagnostics))
            },
            onDismissStatus = vm::dismissStatus,
        )
        else -> UnitScreen(
            state = state,
            permission = permission,
            onSelect = vm::select,
            onManage = { vm.showManage(true) },
            onPower = vm::setPower,
            onMode = vm::setMode,
            onFanSpeed = vm::setFanSpeed,
            onVane = vm::setVane,
            onVaneLR = vm::setVaneLR,
            onAuto3d = vm::setAuto3d,
            onSilent = vm::setSilent,
            onNudge = vm::nudgeTemp,
            onOffTimer = { minutes -> requestTimer { vm.setOffTimer(minutes) } },
            onCancelOffTimer = vm::cancelOffTimer,
            onSchedule = { vm.showSchedule(true) },
            onRename = vm::rename,
            onDismissStatus = vm::dismissStatus,
        )
    }
}
