package com.ggumtak.focuskeeper

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.edit

internal fun Context.open(intent: Intent, failure: String) {
    try {
        startActivity(intent)
    } catch (_: RuntimeException) {
        Toast.makeText(this, failure, Toast.LENGTH_LONG).show()
    }
}

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
internal fun Heading(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
}

@Composable
private fun ToggleRow(
    label: String, checked: Boolean, icon: ImageBitmap? = null, onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (icon != null) Image(icon, null, Modifier.size(38.dp))
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
private fun ServiceStatus(enabled: Boolean) {
    val context = LocalContext.current
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Heading(if (enabled) "접근성 서비스 켜짐" else "접근성 서비스 꺼짐")
            if (enabled) {
                Text("선택한 앱에서 입력란의 포커스를 복원할 수 있어요.")
            } else {
                Text("접근성 설정에서 포커스 키퍼를 선택하고 사용을 허용해 주세요.")
                Button(onClick = {
                    context.open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), "접근성 설정을 열 수 없어요.")
                }) { Text("접근성 설정 열기") }
                Text(
                    "APK로 설치해 설정이 막힌 경우, 설정 → 앱 → 포커스 키퍼 → ⋮ → 제한된 설정 허용을 선택해 주세요.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ShortcutPanel() {
    val prefs = LocalContext.current.settings
    var scroll by remember { mutableStateOf(prefs.getBoolean(SCROLL, true)) }
    var send by remember { mutableStateOf(prefs.getBoolean(SEND, true)) }
    var ctrl by remember { mutableStateOf(prefs.getBoolean(USE_CTRL, false)) }
    val modifier = if (ctrl) "Ctrl" else "Alt"
    Surface(shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Heading("단축키", Modifier.padding(horizontal = 18.dp))
            ToggleRow("키보드로 스크롤", scroll) {
                scroll = it
                prefs.edit { putBoolean(SCROLL, it) }
            }
            Row(
                Modifier.padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("스크롤 조합 키", Modifier.weight(1f))
                listOf("Alt", "Ctrl").forEach { label ->
                    FilterChip(
                        selected = label == modifier,
                        onClick = {
                            ctrl = label == "Ctrl"
                            prefs.edit { putBoolean(USE_CTRL, ctrl) }
                        },
                        label = { Text(label) },
                    )
                }
            }
            Text(
                "$modifier + ↑ / ↓   화면의 약 1/3 이동\n" +
                    "$modifier + Shift + ↑ / ↓   한 페이지 이동\n" +
                    "Page Up / Page Down   한 페이지 이동",
                Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            ToggleRow("Ctrl + Enter로 메시지 전송", send) {
                send = it
                prefs.edit { putBoolean(SEND, it) }
            }
        }
    }
}

@Composable
internal fun SettingsScreen(
    enabled: Boolean,
    apps: List<InstalledApp>?,
    listState: LazyListState,
    search: String,
    onSearch: (String) -> Unit,
) {
    val prefs = LocalContext.current.settings
    var master by remember { mutableStateOf(prefs.getBoolean(MASTER, true)) }
    var keyboard by remember { mutableStateOf(prefs.getBoolean(KEYBOARD, true)) }
    var chosen by remember { mutableStateOf(prefs.selected) }
    val filtered = remember(apps, chosen, search) {
        val query = search.trim()
        apps.orEmpty().filter {
            it.label.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)
        }.sortedByDescending { it.id in chosen }
    }
    LazyColumn(
        state = listState, contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { ServiceStatus(enabled) }
        item {
            Surface(shape = RoundedCornerShape(20.dp)) {
                Column {
                    ToggleRow("포커스 키퍼 사용", master) {
                        master = it
                        prefs.edit { putBoolean(MASTER, it) }
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 18.dp))
                    ToggleRow("블루투스/외부 키보드가 연결돼 있을 때만", keyboard) {
                        keyboard = it
                        prefs.edit { putBoolean(KEYBOARD, it) }
                    }
                }
            }
        }
        item { ShortcutPanel() }
        item {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Heading("사용할 앱", Modifier.weight(1f))
                Text(
                    "${apps.orEmpty().count { it.id in chosen }}개 선택",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            OutlinedTextField(
                value = search, onValueChange = onSearch, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                label = { Text("앱 이름 또는 패키지 검색") },
                trailingIcon = {
                    if (search.isNotEmpty()) TextButton(onClick = { onSearch("") }) { Text("지우기") }
                },
                shape = RoundedCornerShape(16.dp),
            )
        }
        if (filtered.isEmpty()) {
            item { Text(if (apps == null) "앱을 불러오는 중…" else "일치하는 앱이 없어요.") }
        }
        items(filtered, key = { it.id }) { app ->
            Surface(shape = RoundedCornerShape(16.dp)) {
                ToggleRow(app.label, app.id in chosen, app.icon) { checked ->
                    chosen = if (checked) chosen + app.id else chosen - app.id
                    prefs.edit { putStringSet(APPS, chosen) }
                }
            }
        }
    }
}
