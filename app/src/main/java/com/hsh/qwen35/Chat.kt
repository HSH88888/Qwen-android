package com.hsh.qwen35

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 대화 한 마디.
 *
 * `photoUri` 는 사진을 **보여 주기 위한** 주소다(앱이 읽을 수 있는 content:// 나 file://).
 * 모델에 넘기는 것은 이 주소가 아니라 [Photo] 가 만든 RGBA 픽셀이다.
 */
data class ChatMessage(
    val id: Long,
    /** `user` · `assistant` · `error` */
    val role: String,
    val text: String,
    val photoUri: String? = null,
    val ms: Long = 0,
    val at: Long = System.currentTimeMillis(),
) {
    val isUser: Boolean get() = role == "user"
    val isError: Boolean get() = role == "error"
}

/** 대화를 `chats.jsonl` 에 한 줄씩 남긴다(앱을 껐다 켜도 남아 있게). */
class ChatStore(private val ctx: Context) {

    private val file = File(ctx.filesDir, "chats.jsonl")

    fun load(): List<ChatMessage> {
        if (!file.isFile) return emptyList()
        val out = mutableListOf<ChatMessage>()
        runCatching {
            file.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                val o = JSONObject(line)
                out.add(
                    ChatMessage(
                        id = o.optLong("id"),
                        role = o.optString("role", "user"),
                        text = o.optString("text"),
                        photoUri = o.optString("photo").ifEmpty { null },
                        ms = o.optLong("ms"),
                        at = o.optLong("at"),
                    )
                )
            }
        }
        return out
    }

    fun append(m: ChatMessage) {
        runCatching {
            val o = JSONObject()
                .put("id", m.id)
                .put("role", m.role)
                .put("text", m.text)
                .put("photo", m.photoUri ?: "")
                .put("ms", m.ms)
                .put("at", m.at)
            file.appendText(o.toString() + "\n")
        }
    }

    fun clear() {
        runCatching { file.delete() }
    }

    /** 화면을 새로 그릴 때 필요한 짧은 목록(최근 200마디). */
    fun recent(limit: Int = 200): List<ChatMessage> = load().takeLast(limit)
}

/**
 * 문맥 예산 — 2048 토큰 안에 "지난 대화 + 지금 질문 + 답"을 밀어 넣는다.
 *
 * 폰에서 문맥을 넘기면 mistral.rs 가 오류를 내거나(운이 좋으면) KV 캐시를 더 잡아
 * 메모리로 죽는다. 그래서 **오래된 마디부터 버린다**. 버리는 기준은 글자 수로 어림한
 * 토큰이다(한국어는 대략 1.5자/토큰, 영어·숫자는 더 촘촘하므로 넉넉하게 잡는다).
 */
object ContextBudget {

    /** 모델에게 주는 기본 성격 — 짧고 정확하게, 폰에서 도는 모델에 맞춰. */
    const val SYSTEM_PROMPT =
        "너는 한국어로 대화하는 도우미다. 짧고 분명하게 답한다. 모르면 모른다고 말한다. " +
            "사진이 함께 오면 사진에서 보이는 것만 말한다."

    /** 한국어 위주 글의 토큰 어림값 — 1.5자당 1토큰(넉넉하게, 넘치지 않게). */
    fun estTokens(s: String): Int = (s.length / 1.5).toInt() + 1

    /** 답에 내줄 토큰 — Rust 쪽 `max_new = (ctx/2).clamp(64,768)` 과 같아야 한다. */
    fun answerTokens(ctx: Int): Int = (ctx / 2).coerceIn(64, 768)

    /**
     * 남길 마디를 고른다 — **최근 것부터** 예산에 들어가는 만큼.
     * 오류 마디는 모델에 보내지 않는다(그건 화면용이다).
     */
    fun fit(history: List<ChatMessage>, ctx: Int): List<ChatMessage> {
        val usable = history.filter { !it.isError && it.text.isNotBlank() }
        val reserve = answerTokens(ctx) + estTokens(SYSTEM_PROMPT) + 48
        var left = (ctx - reserve).coerceAtLeast(64)
        val kept = ArrayList<ChatMessage>()
        for (m in usable.asReversed()) {
            val cost = estTokens(m.text)
            if (kept.isNotEmpty() && cost > left) break
            kept.add(m)
            left -= cost
            if (left <= 0) break
        }
        kept.reverse()
        return kept
    }

    /** Rust `q35_chat` 에 넘길 JSON — `[{"role":…,"text":…}, …]`.
     *
     * `org.json` 을 쓰지 않고 직접 만든다. 이유: 이 함수는 시험(컴퓨터 JVM)에서 그대로
     * 돌아야 하는데 `org.json` 은 안드로이드에서만 동작한다. 문자열 이스케이프는
     * 아래 [jsonString] 이 맡는다(사용자 글이 따옴표·줄바꿈을 담아도 깨지지 않게).
     */
    fun turnsJson(history: List<ChatMessage>, ctx: Int): String {
        val sb = StringBuilder(256)
        sb.append('[')
        sb.append("{\"role\":\"system\",\"text\":").append(jsonString(SYSTEM_PROMPT)).append('}')
        for (m in fit(history, ctx)) {
            sb.append(',')
            sb.append("{\"role\":\"").append(if (m.isUser) "user" else "assistant").append("\",\"text\":")
            sb.append(jsonString(m.text)).append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    /** JSON 문자열 하나 — 따옴표·역슬래시·줄바꿈·제어문자를 이스켘이프한다. */
    fun jsonString(s: String): String {
        val sb = StringBuilder(s.length + 8)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** 사용자가 붙여넣은 긴 글 자르기 — 한 마디가 문맥을 다 먹지 않게. */
    fun clipInput(s: String, max: Int = 2000): String =
        if (s.length <= max) s else s.substring(0, max) + "\n…(길어서 잘랐습니다)"
}
