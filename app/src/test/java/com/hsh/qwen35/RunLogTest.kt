package com.hsh.qwen35

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 크래시 판정 — 이 앱의 존재 이유 절반.
 *
 * 앱이 메모리 때문에 강제 종료되면 Kotlin 에는 아무 예외도 오지 않는다. 남는 것은
 * 디스크에 적힌 로그뿐이고, 그 로그에서 "끝나지 않은 일"을 찾아내는 것이 여기다.
 */
class RunLogTest {

    private val header = "=== qwen35 app start 03:41:02.100Z (epoch 1797252062) ==="

    private fun line(side: String, t: String, msg: String) = "[$side] 03:41:$t +00.100 $msg"

    @Test
    fun finishedLoadIsNotACrash() {
        val text = listOf(
            header,
            line("KT", "02.100", "앱 시작 · 1.0.0 (code 1)"),
            line("RS", "02.200", "begin load — ctx 2048 · maxEdge 768"),
            line("RS", "02.300", "step 1/7 config — ctx 2048"),
            line("RS", "03.000", "step 6/7 builder — mistral.rs 모델 올리기 시작"),
            line("RS", "31.000", "step 7/7 ready — 총 28.7초"),
            line("RS", "31.100", "end load ok · 28.7초"),
        ).joinToString("\n")
        val t = RunLog.parse(text)
        assertFalse("끝났는데 크래시로 읽었다", t.crashed)
        assertNull(t.note())
        assertTrue("준비됨을 못 봤다", t.sawReady)
        assertNull("끝난 일에는 단계도 없다", t.crashStep)
    }

    @Test
    fun loadCutAtBuilderIsACrash() {
        // 실제로 사용자가 겪은 모양 — step 6/7 에서 로그가 끊긴다
        val text = listOf(
            header,
            line("KT", "02.100", "모델 올리기 요청 · ctx 2048 · maxEdge 768"),
            line("RS", "02.200", "begin load — ctx 2048 · maxEdge 768"),
            line("RS", "02.300", "step 1/7 config — ctx 2048"),
            line("RS", "04.000", "step 6/7 builder — mistral.rs 모델 올리기 시작(가장 오래 걸림)"),
            line("RS", "04.001", "mem at step 6 · MemAvailable 812MB / 11344MB · VmRSS 2103MB"),
        ).joinToString("\n")
        val t = RunLog.parse(text)
        assertTrue("끊긴 것을 못 봤다", t.crashed)
        assertEquals("load", t.openOp)
        assertEquals("step 6/7 builder", t.crashStep)
        val note = t.note()
        assertTrue(note!!, note.contains("모델 올리기"))
        assertTrue(note, note.contains("step 6/7 builder"))
        assertTrue(note, note.contains("강제 종료"))
    }

    @Test
    fun askCutIsACrashToo() {
        val text = listOf(
            line("RS", "10.000", "begin ask — 4마디 · 사진 없음 · maxNew 768"),
            line("RS", "10.100", "end load ok · 20초"),
        ).joinToString("\n")
        val t = RunLog.parse(text)
        assertEquals("ask", t.openOp)
        assertNull("단계 줄이 없으면 시작 직후로 본다", t.crashStep)
        assertTrue(t.note()!!.contains("질문"))
    }

    @Test
    fun stageFailureIsNotACrash() {
        val text = listOf(
            line("RS", "01.000", "begin stage — a=/proc/self/fd/42"),
            line("RS", "01.100", "end stage FAIL · mmproj: 이 파일은 스트림입니다"),
        ).joinToString("\n")
        val t = RunLog.parse(text)
        assertFalse("stage 는 스스로 실패하고 끝났다 — 크래시가 아니다", t.crashed)
    }

    @Test
    fun kotlinOnlyLogIsNotACrash() {
        val text = listOf(
            header,
            line("KT", "02.100", "앱 시작 · 1.0.0 (code 1)"),
            line("KT", "02.200", "파일 선택 · Qwen3.5-4B-Q4_K_M.gguf 2.74GB"),
        ).joinToString("\n")
        assertFalse(RunLog.parse(text).crashed)
    }

    @Test
    fun emptyAndMissingLogsAreSafe() {
        assertFalse(RunLog.parse("").crashed)
        assertFalse(RunLog.parse("", exists = false).crashed)
        assertNull(RunLog.parse("").note())
        assertFalse(RunLog.parse("garbage line\nanother").crashed)
    }

    @Test
    fun tailKeepsLastLines() {
        val text = (1..30).joinToString("\n") { line("RS", "02.${100 + it}", "step $it/7 x") }
        val t = RunLog.parse(text)
        assertEquals(12, t.tail().lines().size)
        assertTrue(t.tail().contains("step 30/7"))
    }

    @Test
    fun prefixedLinesAreUnderstood() {
        // 앞머리([RS] 시각 +경과)를 떼어 내야 begin/end/step 을 알아본다
        val t = RunLog.parse(
            "[RS] 03:41:04.000 +07.769 begin load — ctx 2048\n" +
                "[RS] 03:41:05.000 +07.769 step 6/7 builder"
        )
        assertEquals("load", t.openOp)
        assertEquals("step 6/7 builder", t.crashStep)
    }
}
