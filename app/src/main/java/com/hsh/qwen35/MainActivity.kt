package com.hsh.qwen35

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat

/**
 * 앱의 유일한 화면(Activity).
 *
 * 여기서 하는 일은 **안드로이드가 대신 열어 주는 창**을 잇는 것뿐이다.
 *  * 파일 고르기(SAF, 여러 개) → [AppState.onFilesPicked]
 *  * 사진 고르기(포토 피커) → [AppState.attachPhoto]
 *  * 로그 공유 시트 → [AppState.exportLog] 가 돌려준 인텐트
 */
class MainActivity : ComponentActivity() {

    private lateinit var state: AppState

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) state.onFilesPicked(uris)
    }

    private val photoPicker = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        uri?.let { state.attachPhoto(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        state = AppState(applicationContext)
        state.init()

        setContent {
            QwenTheme {
                var shareIntent by mutableStateOf<Intent?>(null)
                val ui = state.ui
                QwenScreen(
                    ui = ui,
                    actions = Actions(
                        onExport = {
                            state.exportLog { intent -> shareIntent = intent }
                        },
                        onPickFiles = {
                            // GGUF 는 MIME 이 제대로 붙지 않는 경우가 많아 전부 보여 준다
                            runCatching { filePicker.launch(arrayOf("*/*")) }
                                .onFailure { state.hint("파일 고르기를 열지 못했습니다") }
                        },
                        onPickPhoto = {
                            photoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onClearPhoto = { state.clearPhoto() },
                        onLoad = { state.loadModel() },
                        onStage = { state.stage() },
                        onCopyToApp = { state.copyToAppStorage() },
                        onSend = { text -> state.send(text) },
                        onSettings = { c, e -> state.setSettings(c, e) },
                        onClearChat = { state.clearChat() },
                        onDismissCrash = { state.dismissCrash() },
                        onDismissHint = { state.hint(null) },
                        onDismissError = { state.hint(null); state.dismissError() },
                        onRefreshTail = { state.refreshTail() },
                    )
                )
                shareIntent?.let { intent ->
                    // 공유 시트는 한 번만 띄운다(재구성 때마다 다시 뜨면 못 쓴다)
                    shareIntent = null
                    runCatching { startActivity(intent) }
                        .onFailure { state.hint("공유 시트를 열지 못했습니다 — Download 폴더를 확인해 주세요") }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        RunLog.line(applicationContext, "화면 정지(onStop) · 상태 ${state.ui.badge}")
    }

    override fun onDestroy() {
        super.onDestroy()
        state.onDestroy()
    }
}
