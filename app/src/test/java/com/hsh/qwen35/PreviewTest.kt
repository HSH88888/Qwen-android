package com.hsh.qwen35

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * 가상 폰(Robolectric)에서 화면을 **실제로 그려** 사진으로 남긴다.
 *
 * 이 앱에서 확인해야 하는 것은 모델이 아니라 **상태가 잘못 보이지 않는 것**이다.
 * 특히 두 가지: ① 지난번에 강제 종료된 흔적이 상단에 뜨는가,
 * ② `[로그 내보내기]` 버튼이 첫 화면에서 바로 보이는가.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ko-rKR-w411dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PreviewTest {

    private val dir = System.getenv("QWEN_PREVIEW_DIR") ?: "/workspace/downloads/qwen-android-preview"

    private fun render(name: String, ui: UiState) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val view = ComposeView(activity)
        activity.setContentView(view)
        view.setContent {
            QwenTheme { QwenScreen(ui, Actions()) }
        }

        val dm = activity.resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        for (i in 0 until 10) {
            shadowOf(Looper.getMainLooper()).idle()
            view.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, w, h)
        }
        view.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        shadowOf(Looper.getMainLooper()).idle()

        val out = File("$dir/$name")
        out.parentFile?.mkdirs()
        FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("SHOT=$out SIZE=${w}x$h BYTES=${out.length()}")
        assertTrue("화면이 비어 있습니다: $out", out.length() > 5_000)
        controller.pause().stop().destroy()
    }

    private val modelLine = "Qwen3.5-4B-Q4_K_M.gguf 2.74GB + mmproj-F16.gguf 720.4MB"

    @Test
    fun emptyScreen() {
        render("qwen35-1-empty.png", UiState())
    }

    @Test
    fun readyWithChat() {
        val msgs = listOf(
            ChatMessage(1, "user", "지금 폰에서 4B 모델이 돌고 있어?", at = 1),
            ChatMessage(
                2, "assistant",
                "네. 이 앱은 폰 CPU 로만 돌아갑니다. 문맥은 2048 토큰이고 사진은 긴 변 768px 로 줄여서 봅니다.",
                ms = 8_400, at = 2,
            ),
            ChatMessage(3, "user", "메모리는 얼마나 써?", at = 3),
            ChatMessage(
                4, "assistant",
                "모델을 올리는 동안 3GB 안팎을 씁니다. 올리기 전에 MemAvailable 을 기록해 두니, 멈추면 어디서 멈췄는지 로그로 알 수 있습니다.",
                ms = 11_200, at = 4,
            ),
        )
        render(
            "qwen35-2-ready.png",
            UiState(
                modelReady = true, phase = "ready", modelOk = true, modelLine = modelLine,
                step = "7/7 ready — 총 28.7초", messages = msgs,
            ),
        )
    }

    @Test
    fun loadingAtBuilderStep() {
        render(
            "qwen35-3-loading.png",
            UiState(
                loading = true, phase = "loading", modelOk = true, modelLine = modelLine,
                step = "6/7 builder — mistral.rs 모델 올리기 시작(가장 오래 걸림)",
                memLine = "MemAvailable 2818MB / 11344MB · VmRSS 1842MB · 스레드 31",
            ),
        )
    }

    @Test
    fun crashDetectedBanner() {
        render(
            "qwen35-4-crash.png",
            UiState(
                modelOk = true, modelLine = modelLine,
                crashNote = "지난번 모델 올리기가 step 6/7 builder 에서 멈췄습니다 — 앱이 강제 종료되었습니다(메모리 부족 가능성).",
                messages = listOf(ChatMessage(1, "user", "4B 올려 봐", at = 1)),
            ),
        )
    }

    @Test
    fun failureShowsTheRealSentence() {
        render(
            "qwen35-5-error.png",
            UiState(
                modelOk = true, modelLine = modelLine, phase = "error",
                error = "모델을 올리지 못했습니다(19.4초): failed to allocate tensor … cannot allocate memory",
            ),
        )
    }

    @Test
    fun longChatKeepsLayout() {
        val msgs = (1..8).map { i ->
            ChatMessage(
                i.toLong(),
                if (i % 2 == 0) "assistant" else "user",
                if (i % 2 == 0) "질문 $i 에 대한 답입니다. 폰에서 도는 4B 모델은 이렇게 짧게 답하는 편이 쓸모 있습니다."
                else "질문 $i: 이 앱이 왜 그냥 꺼졌는지 로그로 알 수 있어?",
                at = i.toLong(),
            )
        }
        render(
            "qwen35-6-long.png",
            UiState(modelReady = true, modelOk = true, modelLine = modelLine, messages = msgs),
        )
    }
}
