package com.hsh.qwen35

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * 앱의 실제 배선(파일·로그·내보내기)을 가상 폰에서 그대로 돌린다.
 *
 * 이 시험이 지키려는 것: **`.so` 가 없는 빌드에서도 앱이 떠야 한다.** 런타임을 못
 * 불러왔을 때 화면이 조용히 아무 일도 안 하면 사용자는 원인을 알 수 없다.
 * "런타임 없음"이라고 말해 주는지, 그리고 그 상태에서도 로그는 쌓이고 내보낼 수 있는지.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppStateTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private fun until(timeoutMs: Long = 8000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return
            Thread.sleep(20)
        }
        throw AssertionError("조건이 시간 안에 만족되지 않았습니다")
    }

    @Test
    fun startsWithoutRuntimeAndSaysWhy() {
        val state = AppState(ctx)
        state.init()
        assertFalse("이 시험 환경에는 arm64 .so 가 없습니다", state.ui.nativeAvailable)
        assertTrue("런타임이 없다는 것을 화면에 알려야 합니다", state.ui.error?.contains("런타임") == true)
        assertTrue("로그 파일이 만들어져야 합니다", RunLog.file(ctx).isFile)
        val text = RunLog.read(ctx)
        assertTrue(text, text.contains("=== qwen35 app start"))
        assertTrue(text, text.contains("앱 시작"))
    }

    @Test
    fun secondRunMovesTheFirstLogAside() {
        RunLog.startRun(ctx, "기기", "1.0.0 (code 1)")
        RunLog.line(ctx, "첫 실행의 표식")
        RunLog.startRun(ctx, "기기", "1.0.0 (code 1)")
        RunLog.line(ctx, "두 번째 실행의 표식")

        val prev = RunLog.readPrev(ctx)
        assertTrue("직전 로그에 첫 실행이 남아야 합니다: $prev", prev.contains("첫 실행의 표식"))
        val cur = RunLog.read(ctx)
        assertTrue("이번 로그에는 두 번째만: $cur", cur.contains("두 번째 실행의 표식"))
        assertFalse("이번 로그에 지난 실행이 섞이면 안 됩니다", cur.contains("첫 실행의 표식"))
    }

    @Test
    fun crashedRunIsRecognizedFromThePreviousLog() {
        // 지난 실행이 step 6/7 에서 끊긴 것처럼 파일을 만들어 둔다 (강제 종료와 같은 모양)
        val prev = RunLog.prevFile(ctx)
        prev.writeText(
            """
            === qwen35 app start 03:41:02.100Z (epoch 1797252062) ===
            [KT] 03:41:02.100 +00.000 앱 시작 · 1.0.0 (code 1)
            [RS] 03:41:02.200 +00.100 begin load — /data/stage · ctx 2048 · maxEdge 768 · cpu
            [RS] 03:41:02.310 +00.210 step 1/7 config — ctx 2048 · maxEdge 768 · cpu
            [RS] 03:41:04.000 +01.900 step 6/7 builder — mistral.rs 모델 올리기 시작(가장 오래 걸림)
            [RS] 03:41:04.100 +02.000 mem at step 6 · MemAvailable 640MB / 11344MB · VmRSS 2903MB
            """.trimIndent()
        )
        val crash = RunLog.lastCrash(ctx)
        assertTrue("끊긴 실행으로 읽혀야 합니다", crash.crashed)
        assertEquals("load", crash.openOp)
        assertEquals("step 6/7 builder", crash.crashStep)
        assertTrue(crash.note()!!.contains("step 6/7 builder"))

        // 앱을 켜면 그 문장이 화면 상태에 실린다
        val state = AppState(ctx)
        state.init()
        assertTrue("상단에 직전 크래시가 떠야 합니다: ${state.ui.crashNote}", state.ui.crashNote != null)
        // 이 시험 환경에는 .so 가 없어 「실패」가 먼저 뜨지만, 그 경우에도 색은 경고/실패 계열이다
        assertTrue(state.ui.badgeTone == "warn" || state.ui.badgeTone == "bad")
        // 런타임이 정상인 폰에서는 이렇게 보인다(배지 규칙 자체를 확인)
        assertEquals("직전 크래시 감지됨", UiState(crashNote = "지난번 …").badge)
        assertEquals("warn", UiState(crashNote = "지난번 …").badgeTone)
    }

    @Test
    fun exportBuildsAFileWithBothLogs() {
        // 지난 실행 하나를 만들어 두고 → 앱을 켜면 그것이 직전 로그로 밀린다(실제 회전 그대로)
        RunLog.startRun(ctx, "기기", "1.0.0 (code 1)")
        RunLog.line(ctx, "이전 실행의 표식")

        val state = AppState(ctx)
        state.init()
        RunLog.line(ctx, "이번 실행의 표식")

        var intentSeen = false
        state.exportLog { intent -> if (intent != null) intentSeen = true }
        until { state.ui.lastExport != null }

        val saved = state.ui.lastExport!!
        assertTrue("저장 결과가 화면에 남아야 합니다: $saved", saved.contains("저장"))
        // 공유용 파일은 반드시 남는다(저장이 막혀도 보낼 수 있어야 한다)
        val exports = File(ctx.cacheDir, "exports")
        val files = exports.listFiles().orEmpty()
        assertTrue("공유용 파일이 없습니다: ${exports.absolutePath}", files.isNotEmpty())
        val text = files.maxByOrNull { it.lastModified() }!!.readText()
        assertTrue("이번 실행 로그가 없다", text.contains("이번 실행의 표식"))
        assertTrue("직전 실행 로그가 없다", text.contains("이전 실행의 표식"))
        assertTrue("읽는 법이 없다", text.contains("이 로그를 읽는 법"))
        assertTrue("공유 인텐트를 못 만들었습니다", intentSeen)
    }

    @Test
    fun chatHistorySurvivesRestart() {
        val store = ChatStore(ctx)
        store.clear()
        store.append(ChatMessage(1, "user", "질문", at = 1))
        store.append(ChatMessage(2, "assistant", "답", ms = 1200, at = 2))
        val again = ChatStore(ctx).load()
        assertEquals(2, again.size)
        assertEquals("답", again[1].text)
        assertEquals(1200, again[1].ms)
        assertTrue(again[1].role == "assistant")
        // 앱 상태로도 읽힌다
        val state = AppState(ctx)
        state.init()
        assertEquals(2, state.ui.messages.size)
        store.clear()
    }
}
