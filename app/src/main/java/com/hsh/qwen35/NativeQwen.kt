package com.hsh.qwen35

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * `libqwen35.so` 와의 얇은 다리.
 *
 * 이 객체의 함수는 **절대 예외를 던지지 않는다**. .so 가 없거나(다른 ABI·빌드 실패)
 * 함수가 아직 없는 옛 빌드여도 앱은 떠야 하고, 화면에는 "런타임 없음"이라고 정직하게
 * 적혀야 한다. 실패는 전부 `Result`/`null` 로 돌아온다.
 */
object NativeQwen {

    val available: Boolean = try {
        System.loadLibrary("qwen35")
        true
    } catch (t: Throwable) {
        false
    }

    /** 마지막으로 실패한 이유(.so 가 없으면 그 이유). */
    var loadFailure: String = if (available) "" else "libqwen35.so 를 불러오지 못했습니다"

    private external fun version(): Int
    private external fun initContext(context: Context): Int
    private external fun setLogNative(path: String): Int
    private external fun stageNative(a: String, b: String, dir: String): String
    private external fun loadNative(dir: String, ctx: Int, edge: Int): Int
    private external fun statusNative(): String
    private external fun chatNative(rgba: ByteArray?, w: Int, h: Int, turns: String): String
    private external fun memNative(): String
    private external fun lastErrorNative(): String

    fun versionOrZero(): Int = try {
        if (available) version() else 0
    } catch (t: Throwable) {
        0
    }

    /**
     * 안드로이드 인증서 검증(rustls-platform-verifier)을 켠다. 0 = 성공.
     *
     * 4B 를 올리면 mistral.rs 가 GGUF 머리말로 원본 모델 이름을 찾아 Hugging Face 에
     * `config.json` 같은 곁파일을 물어본다. 그 HTTP(hf-hub → reqwest 0.13)는 인증서
     * 검증을 rustls-platform-verifier 에 맡기는데, 그 크레이트는 Context 를 먼저 받아
     * 두지 않으면 검증하는 순간 panic 한다. 그래서 **모델을 올리기 전에** 부른다(멱등).
     */
    fun prepareTls(context: Context): Boolean = try {
        available && initContext(context) == 0
    } catch (t: Throwable) {
        false
    }

    /** Rust 가 앱과 **같은 파일**에 로그를 남기게 한다. */
    fun setLog(path: String): Boolean = try {
        available && setLogNative(path) == 0
    } catch (t: Throwable) {
        false
    }

    /**
     * 두 파일(순서 무관)을 앱 저장소의 링크 폴더에 걸고 검사한다.
     * 3.4GB 를 복사하지 않는다 — 이름만 맞춘 심볼릭 링크다.
     */
    fun stage(a: String, b: String, stageDir: String): StageResult {
        if (!available) return StageResult(false, stageDir, emptyList(), loadFailure)
        val raw = try {
            stageNative(a, b, stageDir)
        } catch (t: Throwable) {
            return StageResult(false, stageDir, emptyList(), "네이티브 호출 실패: ${t.message}")
        }
        return StageResult.parse(raw, stageDir)
    }

    /** 모델 올리기를 **비동기로** 시작한다. 0 = 시작됨, 1 = 이미 올라옴, -2 = 올리는 중. */
    fun load(dir: String, ctx: Int, edge: Int): Int = try {
        if (available) loadNative(dir, ctx, edge) else -1
    } catch (t: Throwable) {
        -1
    }

    fun status(): NativeStatus {
        if (!available) return NativeStatus("idle", 0, "", loadFailure, 2048, 768, 0, 7)
        val raw = try {
            statusNative()
        } catch (t: Throwable) {
            return NativeStatus("idle", 0, "", "상태를 읽지 못했습니다: ${t.message}", 2048, 768, 0, 7)
        }
        return NativeStatus.parse(raw)
    }

    /** 사진 + 대화 → 답. `rgba` 가 null 이면 글만 묻는다. */
    fun chat(rgba: ByteArray?, w: Int, h: Int, turnsJson: String): ChatResult {
        if (!available) return ChatResult(false, "", loadFailure)
        val raw = try {
            chatNative(rgba, w, h, turnsJson)
        } catch (t: Throwable) {
            return ChatResult(false, "", "네이티브 호출 실패: ${t.message}")
        }
        return ChatResult.parse(raw)
    }

    /** 메모리 한 줄(`MemAvailable … · VmRSS …`) — 하트비트에 쓴다. */
    fun memLine(): String = try {
        if (available) memNative() else ""
    } catch (t: Throwable) {
        ""
    }

    fun lastError(): String = try {
        if (available) lastErrorNative() else loadFailure
    } catch (t: Throwable) {
        ""
    }
}

/** 파일 걸기 결과. */
data class StageResult(
    val ok: Boolean,
    val dir: String,
    val files: List<StagedFile>,
    val err: String,
) {
    val totalBytes: Long get() = files.sumOf { it.size }
    fun byRole(role: String): StagedFile? = files.firstOrNull { it.role == role }

    companion object {
        fun parse(raw: String, dir: String): StageResult {
            val o = runCatching { JSONObject(raw) }.getOrNull()
                ?: return StageResult(false, dir, emptyList(), "결과를 읽지 못했습니다: ${raw.take(200)}")
            val files = mutableListOf<StagedFile>()
            val arr: JSONArray = o.optJSONArray("files") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                files.add(
                    StagedFile(
                        role = f.optString("role"),
                        name = f.optString("name"),
                        size = f.optLong("size"),
                        sizeText = f.optString("sizeText"),
                        target = f.optString("target"),
                        head = f.optString("head"),
                    )
                )
            }
            return StageResult(o.optBoolean("ok", false), o.optString("dir", dir), files, o.optString("err"))
        }
    }
}

data class StagedFile(
    val role: String,
    val name: String,
    val size: Long,
    val sizeText: String,
    /** 링크가 가리키는 진짜 파일(`/storage/…` 또는 `pipe:[…]`) — 진단용 */
    val target: String,
    /** `GGUF v3 · 텐서 1234 · 메타 40` */
    val head: String,
)

/** 런타임 상태. */
data class NativeStatus(
    val phase: String,
    val phaseCode: Int,
    val step: String,
    val err: String,
    val ctx: Int,
    val edge: Int,
    val ms: Long,
    val steps: Int,
) {
    val ready: Boolean get() = phaseCode == 2
    val loading: Boolean get() = phaseCode == 1
    val failed: Boolean get() = phaseCode == 3

    companion object {
        fun parse(raw: String): NativeStatus {
            val o = runCatching { JSONObject(raw) }.getOrNull()
                ?: return NativeStatus("idle", 0, "", "상태를 읽지 못했습니다", 2048, 768, 0, 7)
            return NativeStatus(
                phase = o.optString("phase", "idle"),
                phaseCode = o.optInt("phaseCode", 0),
                step = o.optString("step"),
                err = o.optString("err"),
                ctx = o.optInt("ctx", 2048),
                edge = o.optInt("edge", 768),
                ms = o.optLong("ms"),
                steps = o.optInt("steps", 7),
            )
        }
    }
}

data class ChatResult(val ok: Boolean, val text: String, val err: String) {
    companion object {
        fun parse(raw: String): ChatResult {
            val o = runCatching { JSONObject(raw) }.getOrNull()
                ?: return ChatResult(false, "", "답을 읽지 못했습니다: ${raw.take(200)}")
            return ChatResult(o.optBoolean("ok", false), o.optString("text"), o.optString("err"))
        }
    }
}
