package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

internal data class InstalledApp(
    val id: String, val label: String, val icon: ImageBitmap?, val source: String, val defaultSelected: Boolean,
)

// Retain only the current launcher snapshot. Limit the whole set of ARGB thumbnails
// to 16 MiB, even on high-density devices with hundreds of packages.
private const val ICON_BYTES = 16 * 1024 * 1024

@Suppress("DEPRECATION")
private fun Context.launchers(previous: List<InstalledApp>?): List<InstalledApp> {
    val pm = packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val entries = pm.queryIntentActivities(intent, 0)
        .sortedBy { it.activityInfo.packageName != GEMINI }
        .distinctBy { AppAliases.canonical(it.activityInfo.packageName) }
        .filter { it.activityInfo.packageName != packageName }
    val cached = previous.orEmpty().associateBy { it.id }
    val maxPixels = ICON_BYTES / 4 / entries.size.coerceAtLeast(1)
    val size = minOf((38 * resources.displayMetrics.density).toInt(), sqrt(maxPixels.toDouble()).toInt())
        .coerceAtLeast(1)
    return entries.map { entry ->
        val activity = entry.activityInfo
        val id = AppAliases.canonical(activity.packageName)
        val source = "${activity.applicationInfo.sourceDir}/${activity.name}"
        val old = cached[id]
        if (old != null && old.source == source && (old.icon?.width ?: 0) <= size) {
            return@map old
        }
        val label = if (id == GEMINI) "Gemini · Google (검색 포함)"
            else runCatching { entry.loadLabel(pm).toString() }.getOrDefault(id)
        val icon = runCatching {
            entry.loadIcon(pm).toBitmap(size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
        }.getOrNull()
        InstalledApp(id, label, icon, source, activity.packageName == GEMINI)
    }.sortedBy { it.label.lowercase() }
}

private fun Context.serviceEnabled(): Boolean {
    val manager = requireNotNull(getSystemService(AccessibilityManager::class.java))
    val target = ComponentName(this, KeeperService::class.java)
    return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        .any { ComponentName.unflattenFromString(it.id) == target }
}

private fun Context.deviceLimits(): DeviceLimits {
    val manager = getSystemService(android.app.ActivityManager::class.java)
    return DeviceLimits(
        restricted = Build.VERSION.SDK_INT >= 28 && runCatching {
            manager?.isBackgroundRestricted
        }.getOrNull() == true,
        optimized = runCatching {
            getSystemService(android.os.PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(packageName)?.not()
        }.getOrNull(),
        afterStop = Build.VERSION.SDK_INT >= 35 && runCatching {
            manager?.getHistoricalProcessStartReasons(1)?.firstOrNull()?.let {
                it.pid == android.os.Process.myPid() && it.wasForceStopped()
            }
        }.getOrNull() == true,
    )
}

class MainActivity : ComponentActivity() {
    private var refresh by mutableIntStateOf(0)
    private val updater by viewModels<Updater>()
    private val sources = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        updater.settingsReturned()
    }

    private fun allowUpdates() {
        if (updater.state.phase != Phase.PERMISSION) return
        updater.openingSettings()
        try {
            sources.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        } catch (_: RuntimeException) {
            updater.settingsReturned()
        }
    }

    override fun onStart() {
        super.onStart()
        updater.visible()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // The update notification may arrive over this already visible screen.
        updater.visible()
    }

    override fun onStop() {
        if (!isChangingConfigurations) updater.hidden()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(InstallReceiver.result, snapshotFlow { updater.state.session }) { result, session ->
                    result?.takeIf { it.id == session }
                }.collect { status ->
                    if (status == null || !InstallReceiver.result.compareAndSet(status, null)) return@collect
                    val intent = status.confirm
                    if (intent == null) {
                        updater.finish(status.id, status.error)
                    } else {
                        try {
                            startActivity(intent)
                        } catch (_: RuntimeException) {
                            updater.finish(status.id, UpdateProblem.INSTALL)
                        }
                    }
                }
            }
        }
        setContent {
            val colors = if (isSystemInDarkTheme()) {
                darkColorScheme(
                    primary = Color(0xFFA9C7FF), onPrimary = Color(0xFF002F65),
                    primaryContainer = Color(0xFF173B69), onPrimaryContainer = Color(0xFFD7E6FF),
                    background = Color(0xFF10141B), surface = Color(0xFF191F29),
                    onSurfaceVariant = Color(0xFFBCC7D9), outlineVariant = Color(0xFF394352),
                )
            } else {
                lightColorScheme(
                    primary = Color(0xFF175CD3), onPrimary = Color.White,
                    primaryContainer = Color(0xFFE1EDFF), onPrimaryContainer = Color(0xFF123568),
                    background = Color(0xFFF6F8FC), surface = Color.White,
                    onSurfaceVariant = Color(0xFF4F5F75), outlineVariant = Color(0xFFDAE1EB),
                )
            }
            MaterialTheme(colorScheme = colors) { KeeperScreen(refresh) }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh++
    }

    @Composable
    private fun keyboardStatus(refreshId: Int): KeyboardStatus {
        var generation by remember { mutableIntStateOf(0) }
        var status by remember { mutableStateOf(KeyboardStatus(false, "확인 중")) }
        DisposableEffect(Unit) {
            val manager = getSystemService(InputManager::class.java)
            val listener = object : InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(deviceId: Int) { generation++ }
                override fun onInputDeviceChanged(deviceId: Int) { generation++ }
                override fun onInputDeviceRemoved(deviceId: Int) { generation++ }
            }
            runCatching { manager?.registerInputDeviceListener(listener, Handler(Looper.getMainLooper())) }
            onDispose { runCatching { manager?.unregisterInputDeviceListener(listener) } }
        }
        LaunchedEffect(refreshId, generation) {
            status = withContext(Dispatchers.IO) {
                runCatching { detectKeyboard() }.getOrDefault(KeyboardStatus(false, "확인 실패"))
            }
        }
        return status
    }

    @Composable
    private fun KeeperScreen(refreshId: Int) {
        var info by rememberSaveable { mutableStateOf(false) }
        var search by rememberSaveable { mutableStateOf("") }
        var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
        val listState = rememberLazyListState()
        val keyboard = keyboardStatus(refreshId)
        var enabled by remember { mutableStateOf(Diagnostics.connected) }
        LaunchedEffect(refreshId) {
            val previous = apps
            enabled = withContext(Dispatchers.IO) { runCatching { serviceEnabled() }.getOrDefault(false) }
            Diagnostics.limits = withContext(Dispatchers.IO) { deviceLimits() }
            apps = withContext(Dispatchers.IO) {
                runCatching { launchers(previous) }.getOrDefault(previous.orEmpty())
            }
        }
        BackHandler(enabled = info) { info = false }

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                Row(
                    Modifier.fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (info) {
                        TextButton(onClick = { info = false }) { Text("← 뒤로") }
                    } else {
                        Icon(
                            painterResource(R.drawable.keeper_mark), null, Modifier.size(42.dp),
                            tint = Color.Unspecified,
                        )
                    }
                    Text(
                        if (info) "정보" else "포커스 키퍼", Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    if (!info) TextButton(onClick = { info = true }) { Text("정보") }
                }
            },
        ) { padding ->
            Box(
                Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Box(Modifier.widthIn(max = 680.dp).fillMaxWidth()) {
                    if (info) {
                        val selected = settings.selected(apps?.any { it.defaultSelected } == true)
                        InfoScreen(lifecycle, keyboard, apps?.count { it.id in selected } ?: selected.size, updater, ::allowUpdates)
                    } else SettingsScreen(enabled || Diagnostics.connected, keyboard, apps, listState, search, updater, ::allowUpdates, refreshId) { search = it }
                }
            }
        }
    }
}
