package com.hsh.qwen35

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 화면이 부르는 동작 — 상태(AppState)와 화면을 갈라 두기 위한 것. */
data class Actions(
    val onExport: () -> Unit = {},
    val onPickFiles: () -> Unit = {},
    val onPickPhoto: () -> Unit = {},
    val onClearPhoto: () -> Unit = {},
    val onLoad: () -> Unit = {},
    val onStage: () -> Unit = {},
    val onCopyToApp: () -> Unit = {},
    val onSend: (String) -> Unit = {},
    val onSettings: (Int, Int) -> Unit = { _, _ -> },
    val onClearChat: () -> Unit = {},
    val onDismissCrash: () -> Unit = {},
    val onDismissHint: () -> Unit = {},
    val onDismissError: () -> Unit = {},
    val onRefreshTail: () -> Unit = {},
)

/**
 * 이 앱의 유일한 화면.
 *
 * 위: 모델 상태 배지 + `[로그 내보내기]` (사용자가 가장 먼저 찾는 두 가지)
 * 가운데: 대화
 * 아래: 모델 경로 상태 + 질문 입력
 */
@Composable
fun QwenScreen(ui: UiState, actions: Actions) {
    var settingsOpen by remember { mutableStateOf(false) }
    var modelOpen by remember { mutableStateOf(false) }
    var logsOpen by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    val list = rememberLazyListState()

    LaunchedEffect(ui.messages.size, ui.thinking) {
        if (ui.messages.isNotEmpty()) list.animateScrollToItem((ui.messages.size - 1).coerceAtLeast(0))
    }

    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Header(ui, actions, onSettings = { settingsOpen = true }, onLogs = { logsOpen = true }, onModel = { modelOpen = true })

            if (ui.crashNote != null) CrashBanner(ui.crashNote, actions)

            if (ui.error != null && !ui.loading) {
                ErrorCard(ui.error, onExport = actions.onExport, onDismiss = actions.onDismissError)
            }

            if (ui.hint != null) {
                HintLine(ui.hint) { actions.onDismissHint() }
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (ui.messages.isEmpty()) EmptyChat(ui, actions) else LazyColumn(
                    state = list,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(ui.messages, key = { it.id }) { m -> Bubble(m) }
                }
            }

            if (ui.loading) LoadingStrip(ui)

            Composer(
                ui = ui,
                input = input,
                onInput = { input = it },
                actions = actions,
                onSend = {
                    val t = input
                    input = ""
                    actions.onSend(t)
                },
            )
            Footer(ui)
        }
    }

    if (settingsOpen) SettingsDialog(ui, onClose = { settingsOpen = false }, onSave = actions.onSettings)
    if (modelOpen) ModelDialog(ui, actions, onClose = { modelOpen = false })
    if (logsOpen) LogDialog(ui, actions, onClose = { logsOpen = false })
}

/* ── 위 ──────────────────────────────────────────────────────────── */

@Composable
private fun Header(
    ui: UiState,
    actions: Actions,
    onSettings: () -> Unit,
    onLogs: () -> Unit,
    onModel: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 2.dp) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Qwen 3.5-4B",
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = actions.onExport,
                    enabled = !ui.exporting,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("로그 내보내기", fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Badge(ui.badge, ui.badgeTone)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        ui.modelLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    Text(
                        when {
                            !ui.nativeAvailable -> "런타임 없음"
                            ui.modelOk -> "파일 연결 확인됨"
                            ui.modelLine.startsWith("모델을 아직") -> "파일 두 개를 고르세요"
                            else -> "다시 검사해 주세요"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (ui.modelOk) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                TextButton(onClick = onLogs, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)) {
                    Text("진단", fontSize = 12.sp)
                }
                TextButton(onClick = onModel, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)) {
                    Text("모델", fontSize = 12.sp)
                }
                TextButton(onClick = onSettings, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)) {
                    Text("설정", fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun Badge(text: String, tone: String) {
    val (bg, fg) = when (tone) {
        "ok" -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        "busy" -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        "bad" -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.error
        "warn" -> Color(0xFFFFF0D2) to Color(0xFF7A4A00)
        else -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(color = bg, shape = RoundedCornerShape(50)) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            if (tone == "busy") {
                CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    strokeWidth = 1.5.dp,
                    color = fg,
                )
                Spacer(Modifier.width(4.dp))
            }
            Text(text, fontSize = 10.sp, color = fg, maxLines = 1)
        }
    }
}

@Composable
private fun CrashBanner(note: String, actions: Actions) {
    Surface(color = Color(0xFFFFF0D2), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(note, style = MaterialTheme.typography.bodySmall, color = Color(0xFF6A4100), modifier = Modifier.weight(1f))
            TextButton(onClick = actions.onExport) { Text("로그 보내기", fontSize = 12.sp) }
            TextButton(onClick = actions.onDismissCrash) { Text("닫기", fontSize = 12.sp) }
        }
    }
}

@Composable
private fun ErrorCard(text: String, onExport: () -> Unit, onDismiss: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Row {
                TextButton(onClick = onExport) { Text("로그 내보내기", fontSize = 12.sp) }
                TextButton(onClick = onDismiss) { Text("닫기", fontSize = 12.sp) }
            }
        }
    }
}

@Composable
private fun HintLine(text: String, onClose: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onClose) { Text("확인", fontSize = 12.sp) }
        }
    }
}

/* ── 가운데 ──────────────────────────────────────────────────────── */

@Composable
private fun EmptyChat(ui: UiState, actions: Actions) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            if (ui.modelReady) "무엇이든 물어보세요" else "모델을 올리면 폰 안에서 답합니다",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            if (ui.modelOk) "사진을 한 장 붙여 물어볼 수도 있습니다."
            else "① 모델 파일 두 개를 고르고 ② 모델을 올리세요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        if (!ui.modelReady) {
            if (ui.modelOk) {
                Button(onClick = actions.onLoad, enabled = !ui.loading) { Text("모델 올리기") }
            } else {
                Button(onClick = actions.onPickFiles) { Text("모델 파일 고르기") }
            }
        }
    }
}

@Composable
private fun Bubble(m: ChatMessage) {
    val isUser = m.isUser
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Column(horizontalAlignment = if (isUser) Alignment.End else Alignment.Start) {
            m.photoUri?.let { uri ->
                Thumb(Uri.parse(uri), size = 168.dp)
                Spacer(Modifier.height(4.dp))
            }
            Surface(
                color = when {
                    m.isError -> MaterialTheme.colorScheme.errorContainer
                    isUser -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.surface
                },
                shape = RoundedCornerShape(14.dp),
                shadowElevation = if (isUser || m.isError) 0.dp else 1.dp,
                modifier = Modifier.widthIn(max = 300.dp),
            ) {
                Text(
                    m.text,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (m.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
            if (!isUser && m.ms > 0) {
                Text(
                    Format.duration(m.ms),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LoadingStrip(ui: UiState) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(
                    ui.step.ifEmpty { "준비 중…" },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
            }
            if (ui.memLine.isNotEmpty()) {
                Text(
                    ui.memLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "이 단계에서 멈추면 앱이 강제 종료된 것입니다 — 다시 켜면 상단에 알려 드립니다.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/* ── 아래 ────────────────────────────────────────────────────────── */

@Composable
private fun Composer(
    ui: UiState,
    input: String,
    onInput: (String) -> Unit,
    actions: Actions,
    onSend: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 6.dp) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 10.dp, vertical = 8.dp)) {
            ui.pendingPhoto?.let { uri ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Thumb(Uri.parse(uri), size = 56.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("사진 1장 첨부됨", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = actions.onClearPhoto) { Text("빼기", fontSize = 12.sp) }
                }
            }
            Row(verticalAlignment = Alignment.Bottom) {
                OutlinedButton(
                    onClick = actions.onPickPhoto,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
                ) { Text("사진", fontSize = 13.sp) }
                Spacer(Modifier.width(6.dp))
                OutlinedTextField(
                    value = input,
                    onValueChange = onInput,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp, max = 132.dp),
                    placeholder = {
                        Text(
                            if (ui.modelReady) "질문을 적어 주세요" else "모델을 먼저 올려 주세요",
                            fontSize = 13.sp,
                        )
                    },
                    textStyle = MaterialTheme.typography.bodyMedium,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { onSend() }),
                    maxLines = 5,
                )
                Spacer(Modifier.width(6.dp))
                Button(
                    onClick = onSend,
                    enabled = ui.canAsk,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp),
                ) {
                    if (ui.thinking) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    else Text("보내기", fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun Footer(ui: UiState) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Text(
            "CPU 전용 · 문맥 ${ui.ctx} 토큰 · 사진 ${ui.edge}px · 기록 자동 보관",
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/* ── 사진 ────────────────────────────────────────────────────────── */

@Composable
private fun Thumb(uri: Uri, size: androidx.compose.ui.unit.Dp) {
    val ctx = LocalContext.current
    val bmp by produceState<ImageBitmap?>(initialValue = null, uri) {
        value = withContext(Dispatchers.IO) {
            PhotoLoader.thumbnail(ctx, uri)?.asImageBitmap()
        }
    }
    Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
        if (bmp != null) {
            Image(
                bitmap = bmp!!,
                contentDescription = "첨부한 사진",
                modifier = Modifier.size(size),
                contentScale = ContentScale.Crop,
            )
        } else {
            Box(Modifier.size(size), contentAlignment = Alignment.Center) {
                Text("사진", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/* ── 창 ──────────────────────────────────────────────────────────── */

@Composable
private fun SettingsDialog(ui: UiState, onClose: () -> Unit, onSave: (Int, Int) -> Unit) {
    var ctx by remember { mutableStateOf(ui.ctx) }
    var edge by remember { mutableStateOf(ui.edge) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("설정") },
        text = {
            Column {
                Text("문맥 길이(MAX_CONTEXT)", style = MaterialTheme.typography.titleMedium)
                Text(
                    "작을수록 메모리를 덜 씁니다. 대화가 길어지면 예전 마디부터 버립니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                listOf(1024, 2048).forEach { v ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 0.dp),
                    ) {
                        RadioButton(selected = ctx == v, onClick = { ctx = v })
                        Text(
                            "$v 토큰" + when (v) {
                                1024 -> " — 가장 안전(메모리 적게)"
                                2048 -> " — 권장"
                                else -> ""
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("사진 긴 변(MAX_EDGE)", style = MaterialTheme.typography.titleMedium)
                listOf(512, 768, 1024).forEach { v ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = edge == v, onClick = { edge = v })
                        Text("$v px" + if (v == 768) " — 권장" else "", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "바꾸면 다음에 모델을 올릴 때부터 적용됩니다.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(ctx, edge); onClose() }) { Text("저장") } },
        dismissButton = { TextButton(onClick = onClose) { Text("닫기") } },
    )
}

@Composable
private fun ModelDialog(ui: UiState, actions: Actions, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("모델 파일") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(ui.modelLine, style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (ui.modelOk) "연결 확인됨 — 앱 저장소에 복사하지 않고 바로 씁니다."
                    else "아직 두 파일이 연결되지 않았습니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ui.modelOk) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "이미 폰에 받아 둔 두 파일을 고르세요. 3.4GB 를 다시 받지 않고, " +
                        "앱 저장소로 복사하지도 않습니다(파일 서술자로 바로 읽습니다).",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(10.dp))
                Button(onClick = { actions.onPickFiles(); onClose() }, modifier = Modifier.fillMaxWidth()) {
                    Text("파일 두 개 고르기")
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = actions.onStage, modifier = Modifier.fillMaxWidth()) {
                    Text(if (ui.busyStaging) "검사하는 중…" else "다시 검사")
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = actions.onLoad, enabled = ui.modelOk && !ui.loading, modifier = Modifier.fillMaxWidth()) {
                    Text(if (ui.modelReady) "이미 준비됨" else if (ui.loading) "올리는 중…" else "모델 올리기")
                }
                Spacer(Modifier.height(14.dp))
                HorizontalDivider()
                Spacer(Modifier.height(10.dp))
                Text("잘 안 될 때", style = MaterialTheme.typography.titleMedium)
                Text(
                    "클라우드 문서(스트림)는 서술자로 읽을 수 없습니다. 그때만 앱 저장소로 " +
                        "한 번 복사해 쓰세요(두 파일 합쳐 약 3.4GB 의 빈 자리가 필요합니다).",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (ui.copyProgress != null) {
                    Text(ui.copyProgress, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = actions.onCopyToApp,
                    enabled = !ui.busyCopy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (ui.busyCopy) "복사하는 중…" else "앱 저장소로 복사") }
                Spacer(Modifier.height(10.dp))
                Text(
                    "모델: Qwen3.5-4B-Q4_K_M.gguf · mmproj: mmproj-F16.gguf " +
                        "(unsloth/Qwen3.5-4B-GGUF 공개 파일)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("닫기") } },
    )
}

/** 화면이 참고하는 값(파일 크기 안내) — 객체 접근을 composable 안에서만 하기 위한 것. */
@Composable
private fun LogDialog(ui: UiState, actions: Actions, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("진단") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "${ui.badge}${if (ui.step.isNotEmpty()) " · ${ui.step}" else ""}",
                    style = MaterialTheme.typography.titleMedium,
                )
                ui.crashNote?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF7A4A00))
                }
                Spacer(Modifier.height(8.dp))
                Text("최근 기록(앱 저장소 qwen35_run.log)", style = MaterialTheme.typography.labelSmall)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                ) {
                    Text(
                        ui.tail.ifBlank { "(기록 없음)" },
                        modifier = Modifier.padding(8.dp),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
                ui.lastExport?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { actions.onExport() }) { Text("로그 내보내기") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = actions.onRefreshTail) { Text("새로고침") }
                TextButton(onClick = onClose) { Text("닫기") }
            }
        },
    )
}
