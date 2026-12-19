package com.ggumtak.focuskeeper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
internal fun InfoScreen(lifecycle: Lifecycle, keyboard: KeyboardStatus, selected: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<UpdateResult?>(null) }
    var copied by remember { mutableStateOf("") }
    fun snapshot() = Diagnostics.report(context.settings.getBoolean(MASTER, true), keyboard, selected)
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
            Button(
                enabled = !checking,
                onClick = {
                    checking = true
                    result = null
                    scope.launch {
                        try {
                            result = withContext(Dispatchers.IO) { checkUpdate() }
                        } finally {
                            checking = false
                        }
                    }
                },
            ) { Text(if (checking) "확인 중…" else "업데이트 확인") }
            result?.let { update ->
                Text(update.message)
                update.download?.let { url ->
                    OutlinedButton(onClick = {
                        context.open(
                            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE),
                            "다운로드 링크를 열 수 없어요.",
                        )
                    }) { Text("브라우저에서 APK 다운로드") }
                }
            }
        }
        Panel {
            Heading("진단")
            Text(report, style = MaterialTheme.typography.bodySmall)
            Text("오류 로그를 복사하면 위 진단 정보와 오류 기록이 함께 복사돼요.",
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
            if (copied.isNotEmpty()) Text(copied)
        }
        Panel {
            Heading("개인정보 보호")
            Text("선택한 앱에서 창과 입력란의 위치, 식별자, 포커스 상태를 확인해요. 단축키를 켜면 Android가 다른 앱의 키 입력도 서비스에 전달할 수 있어요. 선택한 앱에서 지정한 단축키만 처리하고 나머지 키는 그대로 통과시켜요. 키 입력은 기록하지 않아요.")
            Text("일부 기기에서는 Google 앱이 Gemini 화면을 열어요. Gemini와 Google은 스위치 하나로 함께 켜지며 Google 검색 화면에서도 동작해요.")
            Text("전송할 때만 입력란이 비었는지 확인하고, 전송 버튼을 찾기 위해 입력란 근처의 버튼 이름과 설명을 읽어요. 메시지나 버튼 문구는 저장하거나 로그에 남기지 않아요.")
            Text("진단에는 대상 앱, 시각, 키보드 상태, 동작 결과와 횟수, 입력란 후보 수와 선택한 입력란의 클래스·위치를 잠시 보관해요. 차단 시 다른 앱을 포함한 창의 패키지명, 종류, 포커스·활성 상태와 차단 창의 층도 표시해요. 창 제목과 화면 문구는 기록하지 않아요. 오류 기록은 시각, 오류 유형, 코드 위치, 전송을 건너뛴 이유만 기기에 저장해요.")
            Text("사용 통계를 수집하지 않아요. 앱 선택과 설정은 기기에만 저장해요. 업데이트 확인을 누를 때만 GitHub에 접속하며, 설치 파일은 브라우저에서 받아요.")
        }
    }
}
