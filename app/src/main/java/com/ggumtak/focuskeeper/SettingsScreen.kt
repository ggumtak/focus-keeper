package com.ggumtak.focuskeeper

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import kotlin.math.roundToInt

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
    // Keep one accessible toggle and deliver its press/release interactions to the thumb.
    val interactions = remember { MutableInteractionSource() }
    Row(
        Modifier.fillMaxWidth().toggleable(
            value = checked, interactionSource = interactions, indication = null,
            role = Role.Switch, onValueChange = onChange,
        )
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (icon != null) Image(icon, null, Modifier.size(38.dp))
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked, onCheckedChange = null, interactionSource = interactions)
    }
}

@Composable
internal fun PreferenceToggle(
    label: String, setting: String, prefs: SharedPreferences = LocalContext.current.settings,
    changed: (Boolean) -> Unit = {},
) {
    var checked by remember(setting) { mutableStateOf(prefs.getBoolean(setting, true)) }
    ToggleRow(label, checked) { value ->
        checked = value
        prefs.edit { putBoolean(setting, value) }
        changed(value)
    }
}

@Composable
internal fun ToggleHelp(text: String) {
    Text(
        text, Modifier.padding(start = 18.dp, end = 18.dp, bottom = 14.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ServiceStatus(
    enabled: Boolean, keyboard: KeyboardStatus, master: Boolean, keyboardOnly: Boolean, count: Int?,
) {
    val context = LocalContext.current
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Heading(if (enabled) "접근성 서비스 켜짐" else "접근성 서비스 꺼짐")
            Text(
                "키보드 " + (if (keyboard.detected) "감지됨" else "미감지") + " · " + keyboard.reason,
                style = MaterialTheme.typography.bodyMedium,
            )
            val limits = Diagnostics.limits
            Text(
                ServicePolicy.status(enabled, Diagnostics.connected, master, count, keyboardOnly,
                    keyboard.detected, Diagnostics.accessIssue, Diagnostics.delivery, limits),
                minLines = 3,
            )
            Button(onClick = {
                context.open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), "접근성 설정을 열 수 없어요.")
            }) { Text("접근성 설정 열기") }
            if (limits.restricted) {
                Text("백그라운드 사용이 제한돼 있어요. 연결이 자주 끊기면 앱 설정에서 배터리 제한을 확인해 주세요.")
                TextButton(onClick = {
                    val uri = android.net.Uri.parse("package:${context.packageName}")
                    context.open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri), "앱 설정을 열 수 없어요.")
                }) { Text("앱 설정 열기") }
            }
            if (!enabled) {
                Text(
                    "APK로 설치해 설정이 막힌 경우, 설정 → 앱 → 포커스 키퍼 → ⋮ → 제한된 설정 허용을 선택해 주세요.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ScrollSize(prefs: SharedPreferences) {
    var size by remember { mutableIntStateOf(prefs.scrollSize()) }
    val range = ScrollPolicy.SIZES
    Column(Modifier.padding(horizontal = 18.dp)) {
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("스크롤 거리", Modifier.weight(1f))
            Text("$size%", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
        }
        Slider(
            value = size.toFloat(),
            onValueChange = { value ->
                val next = (value / 10).roundToInt() * 10
                if (next != size) {
                    size = next
                    prefs.edit { putInt(SCROLL_SIZE, next) }
                }
            },
            modifier = Modifier.semantics { contentDescription = "스크롤 거리" },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first) / 10 - 1,
        )
        Text(
            "조합 키 + ↑/↓에만 적용되고, 100%가 이전 버전과 같은 거리예요.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ShortcutPanel() {
    val prefs = LocalContext.current.settings
    var ctrl by remember { mutableStateOf(prefs.getBoolean(USE_CTRL, false)) }
    val modifier = if (ctrl) "Ctrl" else "Alt"
    var help by remember { mutableStateOf(false) }
    if (help) {
        androidx.compose.material3.ModalBottomSheet(onDismissRequest = { help = false }) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Heading("키보드 단축키")
                Text("선택한 앱에서 사용해요. 방향키를 길게 누르면 계속 이동해요.")
                Text("$modifier + ↑ / ↓  ·  설정한 거리만큼 이동")
                Text("$modifier + Shift + ↑ / ↓  ·  한 페이지 이동")
                Text("Page Up / Page Down  ·  한 페이지 이동")
                Text("Ctrl + Enter  ·  입력한 메시지 한 번 전송 (숫자 키패드 Enter도 가능)")
                TextButton(onClick = { help = false }) { Text("닫기") }
            }
        }
    }
    Surface(shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Heading("단축키", Modifier.weight(1f))
                TextButton(onClick = { help = true }) { Text("사용법") }
            }
            PreferenceToggle("키보드로 스크롤", SCROLL)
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
            ScrollSize(prefs)
            Text(
                "조합 키 + ↑ / ↓   설정한 거리만큼 이동\n" +
                    "조합 키 + Shift + ↑ / ↓   한 페이지 이동\n" +
                    "Page Up / Page Down   한 페이지 이동",
                Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            PreferenceToggle("Ctrl + Enter로 메시지 전송", SEND)
        }
    }
}

private class AppChoice(val app: InstalledApp, initial: Boolean) {
    var checked by mutableStateOf(initial)
}

// The set is a snapshot for the next search, not observable state for the list.
private class AppChoices(apps: List<InstalledApp>, private val prefs: SharedPreferences) {
    private var selected = prefs.selected(apps.any { it.defaultSelected })
    private val rows = apps.map { AppChoice(it, it.id in selected) }
    var count by mutableIntStateOf(rows.count { it.app.id in selected })
        private set

    fun visible(search: String): List<AppChoice> {
        val query = search.trim()
        val (enabled, others) = rows.filter {
            it.app.label.contains(query, ignoreCase = true) || AppAliases.matches(it.app.id, query) ||
                (it.app.id == GEMINI && ("제미나이".contains(query) || "구글".contains(query)))
        }.partition { it.app.id in selected }
        return enabled + others
    }

    fun set(row: AppChoice, value: Boolean) {
        if (row.checked == value) return
        row.checked = value
        count += if (value) 1 else -1
        selected = if (value) selected + row.app.id else selected - row.app.id
        prefs.edit { putStringSet(APPS, selected) }
    }
}

private val AppRowShape = RoundedCornerShape(16.dp)

@Composable
private fun AppRow(row: AppChoice, choices: AppChoices) {
    val change: (Boolean) -> Unit = remember(row, choices) { { value -> choices.set(row, value) } }
    Surface(shape = AppRowShape) {
        ToggleRow(row.app.label, row.checked, row.app.icon, change)
    }
}

@Composable
private fun SelectionCount(choices: AppChoices, modifier: Modifier) {
    Text(
        "${choices.count}개 선택", modifier, maxLines = 1, textAlign = TextAlign.End,
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelLarge,
    )
}

@Composable
internal fun SettingsScreen(
    enabled: Boolean,
    keyboard: KeyboardStatus,
    apps: List<InstalledApp>?,
    listState: LazyListState,
    search: String,
    updater: Updater,
    allowUpdates: () -> Unit,
    resumed: Int,
    onSearch: (String) -> Unit,
) {
    val context = LocalContext.current
    val prefs = context.settings
    var touchOnly by remember(prefs) { mutableStateOf(prefs.getBoolean(TOUCH_KEYBOARD, true)) }
    val androidShows = remember(resumed) { context.keyboardShownByAndroid() }
    var master by remember(prefs) { mutableStateOf(prefs.getBoolean(MASTER, true)) }
    var only by remember(prefs) { mutableStateOf(prefs.getBoolean(KEYBOARD, true)) }
    val choices = remember(apps, prefs) { AppChoices(apps.orEmpty(), prefs) }
    val filtered = remember(choices, search) { choices.visible(search) }
    LazyColumn(
        state = listState, contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = ":status") {
            UpdateBanner(updater, allowUpdates)
            ServiceStatus(enabled, keyboard, master, only, if (apps == null) null else choices.count)
        }
        item(key = ":controls") {
            Surface(shape = RoundedCornerShape(20.dp)) {
                Column {
                    PreferenceToggle("포커스 키퍼 사용", MASTER) { master = it }
                    HorizontalDivider(Modifier.padding(horizontal = 18.dp))
                    PreferenceToggle("블루투스/외부 키보드가 연결돼 있을 때만", KEYBOARD) { only = it }
                    if (touchKeyboardSupported) {
                        HorizontalDivider(Modifier.padding(horizontal = 18.dp))
                        PreferenceToggle("입력란을 터치할 때만 화면 키보드 열기", TOUCH_KEYBOARD) { touchOnly = it }
                        ToggleHelp("외부 키보드가 연결된 동안 선택한 앱에서 작동해요. 스크롤하거나 메시지를 보낼 때, 답장이 올 때는 화면 키보드가 올라오지 않아요.")
                        val turnOff = touchOnly && androidShows != false
                        if (turnOff || !touchOnly && androidShows == false) {
                            ToggleHelp(if (turnOff) "이 기능을 쓰려면 휴대폰의 물리 키보드 설정에서 \"화면 키보드 표시\"를 꺼 주세요. 그러면 외부 키보드가 연결된 동안 다른 앱에서도 화면 키보드가 올라오지 않아요."
                                else "지금은 물리 키보드가 연결된 동안 화면 키보드가 열리지 않아요. 화면 키보드를 쓰려면 휴대폰의 물리 키보드 설정에서 \"화면 키보드 표시\"를 다시 켜 주세요.")
                            TextButton(onClick = {
                                context.open(Intent(Settings.ACTION_HARD_KEYBOARD_SETTINGS), "물리 키보드 설정을 열 수 없어요. 휴대폰 설정에서 직접 열어 주세요.")
                            }, Modifier.padding(start = 6.dp, bottom = 8.dp)) { Text("물리 키보드 설정 열기") }
                        }
                        if (touchOnly && Diagnostics.keyboardRefused) {
                            ToggleHelp("마지막 터치 때 안드로이드가 화면 키보드 열기를 허용하지 않았어요. 다른 접근성 서비스가 화면 키보드를 제어하고 있을 수 있으니, 이런 일이 계속되면 접근성 설정에서 포커스 키퍼를 껐다가 다시 켜 보세요.")
                        }
                    }
                }
            }
        }
        item(key = ":shortcuts") { ShortcutPanel() }
        item(key = ":search") {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Heading("사용할 앱", Modifier.weight(1f))
                SelectionCount(choices, Modifier.weight(1f))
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
            item(key = ":empty") { Text(if (apps == null) "앱을 불러오는 중…" else "일치하는 앱이 없어요.") }
        }
        items(filtered, key = { it.app.id }, contentType = { "app" }) { row ->
            AppRow(row, choices)
        }
    }
}
