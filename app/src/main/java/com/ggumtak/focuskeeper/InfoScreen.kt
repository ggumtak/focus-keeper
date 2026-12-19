package com.ggumtak.focuskeeper

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun InfoScreen(
    lifecycle: Lifecycle, keyboard: KeyboardStatus, selected: Int,
    updater: Updater, allowUpdates: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf("") }
    fun snapshot() = Diagnostics.report(context.settings.getBoolean(MASTER, true), keyboard, selected, BuildConfig.VERSION_NAME)
    var report by remember { mutableStateOf(snapshot()) }
    LaunchedEffect(lifecycle, keyboard, selected) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                report = snapshot()
                delay(1_000)
            }
        }
    }
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Panel {
            Heading("포커스 키퍼")
            Text(
                "버전 ${BuildConfig.VERSION_NAME}  ·  빌드 ${BuildConfig.VERSION_CODE}",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            UpdateControls(updater, allowUpdates)
        }
        Panel {
            Heading("진단")
            OutlinedButton(onClick = {
                copied = runCatching {
                    val clipboard = requireNotNull(context.getSystemService(ClipboardManager::class.java))
                    val summary = Diagnostics.report(context.settings.getBoolean(MASTER, true), keyboard, selected, BuildConfig.VERSION_NAME, compact = true)
                    clipboard.setPrimaryClip(ClipData.newPlainText("포커스 키퍼 진단", summary))
                    "공유용 진단 요약을 복사했어요."
                }.getOrDefault("클립보드에 복사할 수 없어요.")
            }) { Text("진단 복사") }
            if (copied.isNotEmpty()) Text(copied)
            Text(report, style = MaterialTheme.typography.bodySmall)
            Text("진단 복사는 최근 전송 실패를 포함한 요약이에요. 오류 로그 복사는 전체 진단과 오류 기록을 포함해요.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                scope.launch {
                    val summary = snapshot()
                    val log = withContext(Dispatchers.IO) { Errors.read() }
                    val content = if (log.isBlank()) summary else "$summary\n\n$log"
                    copied = runCatching {
                        val clipboard = requireNotNull(context.getSystemService(ClipboardManager::class.java))
                        clipboard.setPrimaryClip(ClipData.newPlainText("포커스 키퍼 진단 및 오류 로그", content))
                        "진단 정보와 오류 로그를 복사했어요."
                    }.getOrDefault("클립보드에 복사할 수 없어요.")
                }
            }) { Text("오류 로그 복사") }
        }
        Panel {
            Heading("개인정보 보호")
            Text("선택한 앱에서 창과 입력란의 위치, 식별자, 포커스 상태를 확인해요. 단축키를 켜면 Android가 다른 앱의 키 입력도 서비스에 전달할 수 있어요. 선택한 앱에서 지정한 단축키만 처리하고 나머지 키는 그대로 통과시켜요. 일반 키의 종류나 입력한 글자는 기록하지 않아요. 마지막 키 수신 시각과 조합 키를 누른 상태의 Enter·위아래 화살표·Page Up/Down, 조합 키 상태, 앱 패키지명, 처리 결과를 진단용으로 메모리에만 보관해요. 선택한 앱별 최근 12건과 그 외 최근 1건을 보관하고, 전송 실패는 최근 4건을 따로 보여 줘요.")
            Text("일부 기기에서는 Google 앱이 Gemini 화면을 열어요. Gemini와 Google은 스위치 하나로 함께 켜지며 Google 검색 화면에서도 동작해요.")
            Text("전송할 때만 입력란이 비었는지 확인하고, 전송 버튼을 찾기 위해 입력란 근처의 버튼 이름과 설명을 읽어요. 전송·제출 표시가 없으면 입력란 오른쪽 또는 Gemini 입력 영역 오른쪽 아래의 버튼을 위치로 선택할 수 있어요. 클릭이 실패하고 내용이 남아 있을 때만 같은 버튼을 한 번 탭해요.")
            Text("진단에는 대상 앱, 시각, 키보드 상태, 동작 결과와 횟수, 입력란 후보 수와 선택한 입력란의 클래스·위치를 잠시 보관해요. 차단 시 다른 앱을 포함한 창의 패키지명, 종류, 포커스·활성 상태와 차단 창의 층도 표시해요. 전송 실패 시에는 주변 버튼 최대 12개의 종류, 리소스 ID 이름, 위치, 활성 상태와 설명 유무도 표시해요. 설명 전체가 미리 정한 버튼 이름과 일치할 때만 최대 12자를 표시해요. 창 제목과 메시지 등 다른 화면 문구는 기록하지 않아요. 오류 기록은 시각, 오류 유형, 코드 위치, 전송을 건너뛴 이유만 기기에 저장해요.")
            Text("사용 통계를 수집하지 않아요. 앱 선택과 설정은 기기에만 저장해요. 업데이트 확인과 설치 파일·검증 파일 다운로드에만 GitHub에 접속해요. 앱을 열 때 자동 확인은 하루에 한 번까지만 하며, 직접 확인할 수도 있어요. 파일은 업데이트를 누르면 받아요.")
        }
    }
}
