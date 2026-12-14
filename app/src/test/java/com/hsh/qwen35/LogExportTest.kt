package com.hsh.qwen35

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 로그 내보내기 파일의 뼈대 — 사용자가 이 파일 하나를 피클 채팅에 올리면 원인을 알 수 있어야 한다. */
class LogExportTest {

    private fun snap(
        runLog: String = "[RS] 03:41:02.200 +00.200 begin load — ctx 2048\n[RS] 03:41:04.000 +02.000 step 6/7 builder",
        prevLog: String = "",
        crash: String? = null,
    ) = LogExport.Snapshot(
        appVersion = "1.0.0 (code 1) (com.hsh.qwen35)",
        device = "samsung SM-S918N",
        android = "Android 14 (sdk 34)",
        modelLine = "Qwen3.5-4B-Q4_K_M.gguf 2.74GB + mmproj-F16.gguf 720.4MB",
        statusLine = "실패 · 6/7 builder",
        ctx = 2048,
        edge = 768,
        crashNote = crash,
        runLog = runLog,
        prevLog = prevLog,
        logcat = "12-15 03:41:02.113 1234 1234 I qwen35: hello",
        now = 1_797_252_062_113L,
    )

    @Test
    fun fileNameCarriesLocalTime() {
        val name = LogExport.fileName(1_797_252_062_113L)
        assertTrue(name, name.startsWith("qwen35-log-"))
        assertTrue(name, name.endsWith(".txt"))
        assertEquals(30, name.length) // qwen35-log- + 20261215-034102 + .txt
    }

    @Test
    fun bodyHasAllFourSections() {
        val text = LogExport.buildText(snap(prevLog = "[RS] 03:20:00.000 +00.000 begin load"))
        assertTrue(text.contains("Qwen 3.5-4B 로그 내보내기"))
        assertTrue(text.contains("1) 이번 실행 로그"))
        assertTrue(text.contains("2) 직전 실행 로그"))
        assertTrue(text.contains("3) Android logcat"))
        assertTrue(text.contains("4) 이 로그를 읽는 법"))
        assertTrue("기기 정보가 없다", text.contains("SM-S918N"))
        assertTrue("설정이 없다", text.contains("MAX_CONTEXT 2048"))
        assertTrue("이번 로그가 안 들어갔다", text.contains("step 6/7 builder"))
        assertTrue("직전 로그가 안 들어갔다", text.contains("03:20:00.000"))
    }

    @Test
    fun emptyLogsSayWhyTheyAreEmpty() {
        val text = LogExport.buildText(snap(runLog = "", prevLog = ""))
        assertTrue(text.contains("아직 모델을 올리지 않았을 수 있습니다"))
        assertTrue(text.contains("이번이 첫 실행입니다"))
    }

    @Test
    fun crashNoteIsIncludedWhenPresent() {
        val text = LogExport.buildText(snap(crash = "지난번 모델 올리기가 step 6/7 builder 에서 멈췄습니다"))
        assertTrue(text.contains("직전 실행"))
        assertTrue(text.contains("step 6/7 builder 에서 멈췄습니다"))
    }

    @Test
    fun readingGuideExplainsTheStepMarker() {
        val text = LogExport.buildText(snap())
        assertTrue(text.contains("[RS]"))
        assertTrue(text.contains("step 6/7 builder"))
        assertTrue(text.contains("MemAvailable"))
    }

    @Test
    fun summaryCountsLines() {
        val s = LogExport.summary(snap())
        assertTrue(s, s.contains("이번 2줄"))
        assertTrue(s, s.contains("직전 0줄"))
        assertTrue(s, s.contains("정상"))
    }}
