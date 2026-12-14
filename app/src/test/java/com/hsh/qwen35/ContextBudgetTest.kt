package com.hsh.qwen35

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 문맥 예산 — 2048 토큰을 넘기면 폰에서 모델이 오류를 내거나 메모리로 죽는다.
 * 오래된 마디부터 버리는 이 규칙이 그 방어선이다.
 *
 * (Robolectric 으로 도는 이유: 만든 JSON 을 `org.json` 으로 되읽어 확인하기 때문이다.
 *  컴퓨터 JVM 의 `org.json` 스텁은 put/get 이 비어 있다.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContextBudgetTest {

    private fun msg(id: Long, role: String, text: String) =
        ChatMessage(id = id, role = role, text = text, at = id)

    @Test
    fun koreanTextIsNotUnderestimated() {
        // 한국어는 대략 1.5자/토큰 — 15자면 10토큰쯤
        val t = ContextBudget.estTokens("안녕하세요 반갑습니다 오늘 날씨")
        assertTrue("너무 적게 잡았다: $t", t >= 8)
        assertTrue("글자 수보다 많을 수는 없다: $t", t <= 18)
    }

    @Test
    fun answerBudgetMatchesNative() {
        // Rust 쪽 `max_new = (ctx/2).clamp(64,768)` 과 같아야 계산이 어긋나지 않는다
        assertEquals(512, ContextBudget.answerTokens(1024))
        assertEquals(768, ContextBudget.answerTokens(2048))
        assertEquals(768, ContextBudget.answerTokens(4096))
    }

    @Test
    fun newestTurnsAreKeptWhenBudgetIsTight() {
        val history = (1..40).map { i ->
            msg(i.toLong(), if (i % 2 == 0) "assistant" else "user", "질문 $i 입니다 ".repeat(4))
        }
        val kept = ContextBudget.fit(history, 1024)
        assertTrue("아무것도 안 남았다", kept.isNotEmpty())
        assertTrue("최근 마디가 잘렸다", kept.last().id == 40L)
        assertTrue("가장 오래된 마디는 버려야 한다", kept.none { it.id == 1L })
        assertTrue("예산을 넘겼다: ${kept.size}마디", kept.size < history.size)
        assertTrue("남긴 것이 너무 적다: ${kept.size}", kept.size >= 5)
    }

    @Test
    fun everythingFitsWhenSmall() {
        val history = listOf(msg(1, "user", "짧은 질문"), msg(2, "assistant", "짧은 답"))
        assertEquals(2, ContextBudget.fit(history, 2048).size)
    }

    @Test
    fun errorMessagesAreNotSentToTheModel() {
        val history = listOf(
            msg(1, "user", "질문"),
            msg(2, "error", "모델을 올리지 못했습니다: OOM"),
            msg(3, "user", "다시"),
        )
        val kept = ContextBudget.fit(history, 2048)
        assertTrue("오류 문장이 모델로 갔다", kept.none { it.isError })
        assertEquals(listOf(1L, 3L), kept.map { it.id })
    }

    @Test
    fun lastTurnIsKeptEvenIfTooBig() {
        val history = listOf(msg(1, "user", "가".repeat(5000)))
        val kept = ContextBudget.fit(history, 1024)
        assertEquals("마지막 질문은 버리지 않는다(대신 길이를 자른다)", 1, kept.size)
        // 그리고 그 긴 입력은 들어가기 전에 잘린다
        assertTrue(ContextBudget.clipInput("가".repeat(5000)).length <= 2030)
    }

    @Test
    fun turnsJsonHasSystemPromptFirst() {
        val json = ContextBudget.turnsJson(
            listOf(msg(1, "user", "안녕"), msg(2, "assistant", "네")), 2048
        )
        val arr = org.json.JSONArray(json)
        assertEquals(3, arr.length())
        assertEquals("system", arr.getJSONObject(0).getString("role"))
        assertEquals("user", arr.getJSONObject(1).getString("role"))
        assertEquals("assistant", arr.getJSONObject(2).getString("role"))
        assertTrue(arr.getJSONObject(0).getString("text").isNotBlank())
        assertEquals("안녕", arr.getJSONObject(1).getString("text"))
    }

    @Test
    fun jsonEscapesQuotesAndNewlines() {
        // 사용자가 따옴표·줄바꿈을 넣어도 요청이 깨지지 않아야 한다
        val text = "그가 \"안녕\" 이라 했어\n다음 줄\t탭"
        val json = ContextBudget.turnsJson(listOf(msg(1, "user", text)), 2048)
        val arr = org.json.JSONArray(json)
        assertEquals(text, arr.getJSONObject(1).getString("text"))
        assertTrue("역슬래시가 살아 있어야 한다", ContextBudget.jsonString("a\\b").contains("\\\\"))
    }
}
