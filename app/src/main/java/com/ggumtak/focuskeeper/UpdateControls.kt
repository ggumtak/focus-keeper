package com.ggumtak.focuskeeper

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun UpdateBanner(updater: Updater, allowUpdates: () -> Unit) {
    when (updater.state.phase) {
        Phase.STARTING, Phase.IDLE, Phase.QUIET, Phase.CHECKING, Phase.CURRENT -> return
        else -> Unit
    }
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            UpdateControls(updater, allowUpdates, compact = true)
        }
    }
}

@Composable
internal fun UpdateControls(updater: Updater, allowUpdates: () -> Unit, compact: Boolean = false) {
    val state = updater.state
    val release = state.release
    when (state.phase) {
        Phase.STARTING, Phase.CHECKING -> Text("업데이트 확인 중…")
        Phase.IDLE, Phase.QUIET, Phase.CURRENT, Phase.SUCCESS -> {
            if (state.phase == Phase.CURRENT) Text("최신 버전을 사용하고 있어요.")
            if (state.phase == Phase.SUCCESS) Text("업데이트를 설치했어요.")
            if (!compact) Button(onClick = { updater.check() }) { Text("업데이트 확인") }
        }
        Phase.AVAILABLE -> {
            Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text((if (state.ready) "새 버전 준비 완료  " else "새 버전 있음  ") + release?.tag.orEmpty(), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium)
                Button(onClick = updater::start) { Text(if (state.ready) "지금 설치" else "업데이트") }
            }
            val notes = release?.notes.orEmpty().ifBlank { "릴리스 설명이 없어요." }
            Text("변경 사항 · $notes", style = MaterialTheme.typography.bodySmall,
                maxLines = if (compact) 2 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
            if (!compact) TextButton(onClick = { updater.check() }) { Text("업데이트 확인") }
        }
        Phase.DOWNLOADING, Phase.PAUSED -> {
            Text("${release?.tag.orEmpty()} 다운로드 중 · ${state.percent}%")
            LinearProgressIndicator(progress = { state.percent / 100f }, modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = { updater.cancel() }) { Text("취소") }
        }
        Phase.VERIFYING -> Text("설치 파일과 서명을 확인하고 있어요…")
        Phase.PERMISSION, Phase.SETTINGS -> {
            Text("포커스 키퍼를 업데이트하려면 ‘이 출처 허용’을 켜 주세요.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = allowUpdates, enabled = state.phase == Phase.PERMISSION) { Text("설정 열기") }
                if (state.phase == Phase.PERMISSION) TextButton(onClick = updater::postpone) { Text("나중에") }
            }
        }
        Phase.INSTALLING -> {
            Text(if (state.session == null) "설치를 준비하고 있어요…" else "Android에서 설치를 확인해 주세요.")
            state.session?.let { id ->
                OutlinedButton(onClick = { updater.finish(id, UpdateProblem.CANCELLED) }) { Text("설치 취소") }
            }
        }
        Phase.ERROR -> {
            Text(state.problem?.message ?: UpdateProblem.INSTALL.message)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = updater::start) { Text("다시 시도") }
                TextButton(onClick = updater::postpone) { Text("닫기") }
            }
        }
    }
}
