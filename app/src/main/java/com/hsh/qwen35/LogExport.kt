package com.hsh.qwen35

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * `[로그 내보내기]` — 앱이 죽은 까닭을 **한 파일로** 모아 폰 밖으로 꺼낸다.
 *
 * 세 가지를 한 `.txt` 로 합친다.
 *  1. 이번 실행 로그 — Rust(단계·메모리) + Kotlin(앱 사정)이 같은 파일에 시간 순으로
 *  2. 직전 실행 로그 — 앱이 강제 종료되기 **직전**의 기록(크래시 원인이 여기 있다)
 *  3. `logcat -d` — 안드로이드가 남긴 마지막 줄들(읽을 수 있는 범위에서)
 *
 * 만든 파일은 두 곳으로 간다.
 *  * 폰의 **`Download/`** 폴더 (MediaStore — 다른 앱·PC 에서 열 수 있다)
 *  * 안드로이드 **공유 시트**(`ACTION_SEND`) — 피클 채팅으로 바로 보낼 수 있다
 */
object LogExport {

    /** 내보내기 파일에 담을 스냅숏 — 화면 없이 시험할 수 있게 값만 받는다. */
    data class Snapshot(
        val appVersion: String,
        val device: String,
        val android: String,
        val modelLine: String,
        val statusLine: String,
        val ctx: Int,
        val edge: Int,
        val crashNote: String?,
        val runLog: String,
        val prevLog: String,
        val logcat: String,
        val now: Long = System.currentTimeMillis(),
    )

    /** `qwen35-log-20261215-034102.txt` */
    fun fileName(now: Long = System.currentTimeMillis()): String = "qwen35-log-${Format.stamp(now)}.txt"

    /** 합친 본문. 로그가 비어 있어도 왜 비었는지 적는다. */
    fun buildText(s: Snapshot): String {
        val sb = StringBuilder(1 shl 16)
        sb.appendLine("===== Qwen 3.5-4B 로그 내보내기 =====")
        sb.appendLine("보낸 때      : ${Format.clock(s.now)} (local ${Format.stamp(s.now)})")
        sb.appendLine("앱           : ${s.appVersion}")
        sb.appendLine("기기         : ${s.device} · ${s.android}")
        sb.appendLine("모델         : ${s.modelLine}")
        sb.appendLine("모델 상태    : ${s.statusLine}")
        sb.appendLine("설정         : MAX_CONTEXT ${s.ctx} · MAX_EDGE ${s.edge} · CPU")
        sb.appendLine("런타임       : ${if (NativeQwen.available) "libqwen35.so v${NativeQwen.versionOrZero()}" else "없음"}")
        s.crashNote?.let { sb.appendLine("직전 실행    : $it") }
        sb.appendLine()
        sb.appendLine("----- 1) 이번 실행 로그 (qwen35_run.log) -----")
        sb.appendLine(s.runLog.ifBlank { "(비어 있음 — 아직 모델을 올리지 않았을 수 있습니다)" })
        sb.appendLine()
        sb.appendLine("----- 2) 직전 실행 로그 (qwen35_run_prev.log) -----")
        sb.appendLine(s.prevLog.ifBlank { "(비어 있음 — 이번이 첫 실행입니다)" })
        sb.appendLine()
        sb.appendLine("----- 3) Android logcat (logcat -d, 앱이 읽을 수 있는 범위) -----")
        sb.appendLine(
            s.logcat.ifBlank {
                "(읽지 못했습니다 — Android 12 부터는 앱이 자기 로그만 볼 수 있습니다)"
            }
        )
        sb.appendLine()
        sb.appendLine("----- 4) 이 로그를 읽는 법 -----")
        sb.appendLine("· [RS] 는 Rust 런타임, [KT] 는 앱(Kotlin)이 남긴 줄입니다.")
        sb.appendLine("· 각 줄 끝의 +07.769 는 실행 시작으로부터 흐른 시간(초.밀리초)입니다.")
        sb.appendLine("· 마지막이 'step n/7 …' 인 채로 끝나면 그 단계에서 프로세스가 강제 종료된 것입니다.")
        sb.appendLine("  (step 6/7 builder 에서 끊기면 모델을 올리다 메모리가 모자란 경우가 가장 많습니다)")
        sb.appendLine("· 'MemAvailable' 이 줄어드는 속도가 그 단계가 먹은 메모리입니다.")
        return sb.toString()
    }

    /** 결과: 어디에 저장했는가(사람이 읽는 문장) + 공유할 파일. */
    data class Saved(val ok: Boolean, val where: String, val file: File)

    /**
     * `Download/` 에 저장하고, 공유 시트에 올릴 파일도 함께 만든다.
     * 저장에 실패해도 공유용 파일은 남긴다(보내는 것이 목적이므로).
     */
    fun save(ctx: Context, name: String, text: String): Saved {
        val cached = File(File(ctx.cacheDir, "exports").apply { mkdirs() }, name)
        val wroteCache = runCatching { cached.writeText(text) }.isSuccess
        val where = saveToDownloads(ctx, name, text)
        return Saved(where != null || wroteCache, where ?: (if (wroteCache) "앱 내부 저장소(${cached.absolutePath})" else "저장 실패"), cached)
    }

    /** 폰의 `Download/` 에 저장. 성공하면 사람이 읽는 위치 문장. */
    fun saveToDownloads(ctx: Context, name: String, text: String): String? {
        // Android 10+ — 권한 없이 MediaStore 로 내려보낸다(다른 앱도 볼 수 있다)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri: Uri? = runCatching {
                resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            }.getOrNull()
            if (uri != null) {
                val ok = runCatching {
                    resolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) } ?: error("stream null")
                }.isSuccess
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                runCatching { resolver.update(uri, values, null, null) }
                if (ok) return "Download/$name"
                runCatching { resolver.delete(uri, null, null) }
            }
            return null
        }
        // Android 8~9 — 공용 Download 폴더에 직접 쓴다(권한은 매니페스트에 있다)
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val f = File(dir, name)
        return if (runCatching { f.writeText(text) }.isSuccess) "Download/$name" else null
    }

    /** 공유 시트에 올릴 인텐트(고르는 화면까지 여기서 만든다). */
    fun shareIntent(ctx: Context, file: File): Intent? {
        if (!file.isFile) return null
        return runCatching {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Qwen 3.5-4B 로그")
                putExtra(Intent.EXTRA_TEXT, "Qwen 3.5-4B 앱 로그입니다.")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            Intent.createChooser(send, "로그 보내기")
        }.getOrNull()
    }

    /**
     * `logcat -d` — 앱이 볼 수 있는 범위. 오래 걸리면 [timeoutMs] 에서 끊는다
     * (내보내기 버튼이 로그를 기다리다 멈추면 안 된다).
     */
    fun logcat(maxLines: Int = 3000, timeoutMs: Long = 4000, capBytes: Int = 512 * 1024): String {
        var process: Process? = null
        return try {
            process = ProcessBuilder(
                "logcat", "-d", "-v", "time", "-t", maxLines.toString()
            ).redirectErrorStream(true).start()
            val out = StringBuilder()
            val reader = Thread {
                runCatching {
                    process!!.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            if (out.length > capBytes) break
                            out.appendLine(line)
                        }
                    }
                }
            }
            reader.isDaemon = true
            reader.start()
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            reader.join(500)
            runCatching { process.destroy() }
            out.toString()
        } catch (t: Throwable) {
            runCatching { process?.destroy() }
            ""
        }
    }

    /** 로그에 남길 한 줄 요약 — 내보내기 버튼을 눌렀다는 사실도 기록에 남긴다. */
    fun summary(s: Snapshot): String =
        "내보내기 · 이번 ${s.runLog.lines().count { it.isNotBlank() }}줄 · " +
            "직전 ${s.prevLog.lines().count { it.isNotBlank() }}줄 · " +
            "logcat ${s.logcat.lines().count { it.isNotBlank() }}줄 · " +
            if (s.crashNote != null) "직전 크래시" else "정상"
}
