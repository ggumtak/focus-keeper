package com.ggumtak.focuskeeper

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class InstalledApp(val id: String, val label: String, val icon: ImageBitmap?)

@Suppress("DEPRECATION")
private fun Context.launchers(): List<InstalledApp> {
    val pm = packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val size = (40 * resources.displayMetrics.density).toInt()
    return pm.queryIntentActivities(intent, 0)
        .distinctBy { it.activityInfo.packageName }
        .filter { it.activityInfo.packageName != packageName }
        .map { entry ->
            val id = entry.activityInfo.packageName
            val label = runCatching { entry.loadLabel(pm).toString() }.getOrDefault(id)
            val icon = runCatching { entry.loadIcon(pm).toBitmap(size, size).asImageBitmap() }.getOrNull()
            InstalledApp(id, label, icon)
        }.sortedBy { it.label.lowercase() }
}

private fun Context.serviceEnabled(): Boolean {
    val manager = requireNotNull(getSystemService(AccessibilityManager::class.java))
    val target = ComponentName(this, KeeperService::class.java)
    return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        .any { ComponentName.unflattenFromString(it.id) == target }
}

class MainActivity : ComponentActivity() {
    private var refresh by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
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
    private fun KeeperScreen(refreshId: Int) {
        var info by rememberSaveable { mutableStateOf(false) }
        var search by rememberSaveable { mutableStateOf("") }
        var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
        val listState = rememberLazyListState()
        val enabled = remember(refreshId) { serviceEnabled() }
        LaunchedEffect(refreshId) {
            apps = withContext(Dispatchers.IO) { launchers() }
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
                    if (info) InfoScreen()
                    else SettingsScreen(enabled, apps, listState, search) { search = it }
                }
            }
        }
    }
}
