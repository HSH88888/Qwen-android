package com.hsh.qwen35

import android.content.Context
import java.io.File
import java.io.FileOutputStream

/**
 * 앱 쪽 기록 — **강제 종료되어도 살아남는 로그**의 Kotlin 절반.
 *
 * Rust 쪽(`qwen35-core::trace`)이 단계를 적고, Kotlin 쪽은 그 사이사이의 앱 사정
 * (파일 고르기, 버튼, JNI 호출, 하트비트)을 **같은 파일**에 `[KT]` 로 적는다.
 * 한 줄마다 `flush` + `fd.sync()` 로 디스크까지 내린다 — 안드로이드가 메모리 때문에
 * 프로세스를 `SIGKILL` 하면 메모리에 있던 것은 함께 사라지기 때문이다.
 *
 * 파일 두 개를 쓴다.
 *  * `qwen35_run.log` — 이번 실행
 *  * `qwen35_run_prev.log` — **직전 실행**(앱이 뜰 때 옮겨 둔다)
 *
 * 직전 실행이 도중에 끊겼는지는 `begin load` 가 있는데 `end load` 가 없는지로 판정한다.
 * "앱이 정상 종료했는가"로 판정하지 않는 이유: 사용자가 홈으로 보내면(백그라운드)
 * 프로세스는 `onDestroy` 없이 정리될 수 있어서, 그때마다 거짓으로 "크래시"가 뜬다.
 */
object RunLog {

    const val FILE = "qwen35_run.log"
    const val PREV = "qwen35_run_prev.log"

    /** 이번 실행이 시작된 시각(epoch ms) — `+00.123` 표기의 기준. */
    @Volatile
    var startMs: Long = System.currentTimeMillis()
        private set

    fun file(ctx: Context): File = File(ctx.filesDir, FILE)
    fun prevFile(ctx: Context): File = File(ctx.filesDir, PREV)

    /**
     * 새 실행을 연다 — 직전 로그를 `_prev` 로 옮기고 새 파일에 머리말을 쓴다.
     * (직전 로그는 **절대 지우지 않는다** — 크래시 원인이 거기 있다)
     */
    fun startRun(ctx: Context, device: String, appVersion: String): File {
        startMs = System.currentTimeMillis()
        val cur = file(ctx)
        val prev = prevFile(ctx)
        try {
            if (cur.isFile && cur.length() > 0) {
                if (prev.exists()) prev.delete()
                if (!cur.renameTo(prev)) {
                    // 이름을 못 바꾸면 복사라도 해 둔다(크래시 기록을 잃는 것보다 낫다)
                    cur.copyTo(prev, overwrite = true)
                }
            }
        } catch (t: Throwable) {
            // 회전에 실패해도 앱은 간다 — 로그가 목적이고 앱이 죽으면 안 된다
        }
        val fresh = file(ctx)
        try {
            FileOutputStream(fresh, false).use { out ->
                out.write("=== qwen35 app start ${Format.clock(startMs)} (epoch ${startMs / 1000}) ===\n".toByteArray())
                out.write(lineText("앱 시작 · $appVersion · $device").toByteArray())
                out.flush()
                out.fd.sync()
            }
        } catch (t: Throwable) {
        }
        return fresh
    }

    /** `[KT] 03:41:02.113Z +00.288 앱 시작` — Rust 와 같은 형식. */
    private fun lineText(msg: String): String {
        val now = System.currentTimeMillis()
        return "[KT] ${Format.clock(now)} ${Format.elapsed(startMs, now)} ${msg.replace("\n", " ⏎ ")}\n"
    }

    /** 한 줄 추가(디스크까지). 실패해도 아무 일도 일어나지 않는다. */
    fun line(ctx: Context, msg: String) {
        try {
            FileOutputStream(file(ctx), true).use { out ->
                out.write(lineText(msg).toByteArray())
                out.flush()
                out.fd.sync()
            }
        } catch (t: Throwable) {
        }
    }

    fun read(ctx: Context): String = readFile(file(ctx))
    fun readPrev(ctx: Context): String = readFile(prevFile(ctx))

    fun readFile(f: File): String = try {
        if (f.isFile) f.readText() else ""
    } catch (t: Throwable) {
        ""
    }

    /** 직전 실행의 흔적. 앱이 뜰 때 한 번 읽어 상단 배지에 쓴다. */
    fun lastCrash(ctx: Context): RunTrace = parse(readPrev(ctx), exists = prevFile(ctx).isFile)

    /**
     * 로그 본문을 해석한다 — 화면 없이 시험한다.
     *
     * `begin X` 가 있는데 그 뒤에 `end X` 가 없으면, X 는 도중에 죽은 것이다.
     */
    fun parse(text: String, exists: Boolean = text.isNotBlank()): RunTrace {
        val lines = text.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.toList()
        var open: String? = null
        var lastStep: String? = null
        var sawReady = false
        for (raw in lines) {
            val msg = body(raw)
            when {
                msg.startsWith("begin ") -> {
                    open = msg.removePrefix("begin ").substringBefore(" — ").trim()
                    lastStep = null
                }
                msg.startsWith("end ") -> {
                    val op = msg.removePrefix("end ").substringBefore(" ").substringBefore(" · ").trim()
                    if (open == op) open = null
                    if (msg.startsWith("end load ok")) sawReady = true
                }
                msg.startsWith("step ") -> {
                    lastStep = msg.substringBefore(" — ").trim()
                    if (msg.startsWith("step 7/")) sawReady = true
                }
            }
        }
        return RunTrace(
            exists = exists,
            lines = lines,
            openOp = open,
            crashStep = if (open != null) lastStep else null,
            lastLine = lines.lastOrNull(),
            sawReady = sawReady,
        )
    }

    /** `[RS] 03:41:02.113Z +07.769 step 3/7 env — …` → `step 3/7 env — …` */
    private fun body(line: String): String {
        val m = PREFIX.find(line) ?: return line
        return line.substring(m.range.last + 1)
    }

    /**
     * `[RS] 03:41:02.113Z +07.769 ` — 앞머리. 초 단위 Z 는 있어도 없어도 떼어 낸다
     * (손으로 붙여 넣은 로그·다른 도구가 만든 줄까지 같은 규칙으로 읽기 위해).
     */
    private val PREFIX = Regex("^\\[[A-Z]{2}] \\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z? \\+\\d{2}\\.\\d{3} ")
}

/**
 * 한 실행의 로그를 해석한 결과.
 *
 * @property openOp 끝나지 않은 일(`load`/`ask`/`stage`) — null 이면 정상
 * @property crashStep 그 일이 마지막으로 남긴 단계(`step 6/7 builder`)
 */
data class RunTrace(
    val exists: Boolean,
    val lines: List<String>,
    val openOp: String?,
    val crashStep: String?,
    val lastLine: String?,
    val sawReady: Boolean,
) {
    val crashed: Boolean get() = exists && openOp != null

    /** 화면에 띄울 한 줄. 끊긴 흔적이 없으면 null. */
    fun note(): String? {
        if (!crashed) return null
        val what = when (openOp) {
            "load" -> "모델 올리기"
            "ask" -> "질문"
            "stage" -> "모델 파일 연결"
            else -> "작업"
        }
        val where = crashStep ?: "시작 직후"
        return "지난번 $what 이(가) $where 에서 멈췄습니다 — 앱이 강제 종료되었습니다(메모리 부족 가능성)."
    }

    /** 내보내기 파일에 넣을 마지막 몇 줄. */
    fun tail(n: Int = 12): String = lines.takeLast(n).joinToString("\n")

    companion object {
        val NONE = RunTrace(false, emptyList(), null, null, null, false)
    }
}
