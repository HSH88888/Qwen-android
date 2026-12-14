package com.hsh.qwen35

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.content.edit
import java.io.File

/**
 * 모델 파일 두 개를 **다시 받지 않고** 쓰는 길.
 *
 * 사용자는 이미 폰에 `Qwen3.5-4B-Q4_K_M.gguf`(2.74GB)와 `mmproj-F16.gguf`(720MB)를
 * 받아 두었다. 그것을 앱 저장소로 **복사하지 않고** 쓰는 것이 이 클래스의 목적이다.
 *
 * 순서:
 *  1. SAF(`ACTION_OPEN_DOCUMENT`, 여러 개 선택)로 두 파일을 고른다 → `content://` URI
 *  2. `takePersistableUriPermission` 으로 앱을 다시 켜도 그 URI 를 쓸 수 있게 한다
 *  3. 모델을 올릴 때 `openFileDescriptor` 로 **파일 서술자**를 열고, 그 경로
 *     `/proc/self/fd/N` 을 Rust 에 넘긴다(커널이 알아서 진짜 파일을 연다)
 *  4. Rust 는 앱 저장소의 얇은 폴더에 그 경로로 **심볼릭 링크**만 건다 — 3.4GB 복사 없음
 *
 * 서술자는 앱이 살아 있는 동안 **닫지 않고 들고 있어야** 한다(닫으면 링크가 끊긴다).
 * 그래서 [held] 에 붙들어 둔다. 정말 안 되는 경우(클라우드 스트림 등)를 위해
 * [copyIntoAppStorage] 로 한 번 복사하는 길도 함께 둔다.
 */
object ModelSource {

    private const val PREFS = "qwen35_model"
    private const val KEY_A = "uri_a"
    private const val KEY_B = "uri_b"
    private const val KEY_CTX = "ctx"
    private const val KEY_EDGE = "edge"

    /** 열어 둔 서술자 — 앱이 끝날 때까지 닫지 않는다. */
    private var held: List<ParcelFileDescriptor> = emptyList()

    data class Picked(
        val uri: Uri,
        val name: String,
        val size: Long,
        val fromAppStorage: Boolean = false,
    ) {
        val sizeText: String get() = Format.bytes(size)
    }

    /**
     * 고른 두 파일. **사용자가 마지막으로 고른 것(SAF)** 이 먼저다.
     *
     * 앱 저장소 사본은 그 다음이다 — 사본을 만들면 [copyIntoAppStorage] 가 SAF 기억을
     * 지우므로(스트림이라 다시 시도해도 안 되기 때문) 그때부터 사본이 잡힌다.
     */
    fun picked(ctx: Context): List<Picked> {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saf = listOfNotNull(
            prefs.getString(KEY_A, null)?.let { describe(ctx, Uri.parse(it)) },
            prefs.getString(KEY_B, null)?.let { describe(ctx, Uri.parse(it)) },
        )
        if (saf.size == 2) return saf
        return appStoragePicked(ctx)
    }

    /** SAF 로 고른 URI 두 개를 기억한다(앱을 다시 켜도 유지). */
    fun remember(ctx: Context, uris: List<Uri>, takePermission: Boolean = true) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (takePermission) {
            for (u in uris) {
                runCatching {
                    ctx.contentResolver.takePersistableUriPermission(
                        u, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
        }
        prefs.edit {
            putString(KEY_A, uris.getOrNull(0)?.toString())
            putString(KEY_B, uris.getOrNull(1)?.toString())
        }
    }

    fun forget(ctx: Context) {
        closeHeld()
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            remove(KEY_A)
            remove(KEY_B)
        }
    }

    fun ctxLength(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_CTX, 2048)

    fun maxEdge(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_EDGE, 768)

    fun saveSettings(ctx: Context, ctxLen: Int, edge: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putInt(KEY_CTX, ctxLen)
            putInt(KEY_EDGE, edge)
        }
    }

    /** 파일 이름·크기 읽기(문서 제공자가 안 알려 주면 URI 끝에서 이름을 만든다). */
    fun describe(ctx: Context, uri: Uri): Picked? {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: return null)
            return Picked(uri, f.name, if (f.isFile) f.length() else 0L)
        }
        var name = uri.lastPathSegment ?: "model"
        var size = 0L
        var cursor: Cursor? = null
        try {
            cursor = ctx.contentResolver.query(uri, null, null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                val ni = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) name = cursor.getString(ni) ?: name
                if (si >= 0 && !cursor.isNull(si)) size = cursor.getLong(si)
            }
        } catch (t: Throwable) {
        } finally {
            cursor?.close()
        }
        return Picked(uri, name, size)
    }

    /**
     * Rust 에 넘길 경로 두 개. SAF 파일은 `/proc/self/fd/N`(열어 둔 서술자)이고,
     * 앱 저장소 사본은 그냥 파일 경로다. 둘 중 하나라도 못 열면 null.
     */
    fun pathsForNative(ctx: Context): List<String>? {
        val items = picked(ctx)
        if (items.size != 2) return null
        closeHeld()
        val open = mutableListOf<ParcelFileDescriptor>()
        val paths = mutableListOf<String>()
        for (p in items) {
            if (p.fromAppStorage || p.uri.scheme == "file") {
                paths.add(p.uri.path ?: return null)
            } else {
                val pfd = try {
                    ctx.contentResolver.openFileDescriptor(p.uri, "r")
                } catch (t: Throwable) {
                    null
                }
                if (pfd == null) {
                    for (o in open) runCatching { o.close() }
                    return null
                }
                open.add(pfd)
                paths.add("/proc/self/fd/${pfd.fd}")
            }
        }
        held = open
        return paths
    }

    fun closeHeld() {
        for (p in held) runCatching { p.close() }
        held = emptyList()
    }

    /** 앱 저장소 사본(`files/models/`)이 둘 다 있으면 그것을 쓴다. */
    fun appStoragePicked(ctx: Context): List<Picked> {
        val dir = modelDir(ctx)
        val out = mutableListOf<Picked>()
        for (n in listOf("Qwen3.5-4B-Q4_K_M.gguf", "mmproj-F16.gguf")) {
            val f = File(dir, n)
            if (f.isFile) out.add(Picked(Uri.fromFile(f), n, f.length(), fromAppStorage = true))
        }
        return out
    }

    fun modelDir(ctx: Context): File = File(ctx.filesDir, "models").apply { mkdirs() }

    /** 앱 저장소에 남은 여유(바이트). */
    fun freeBytes(ctx: Context): Long = try {
        modelDir(ctx).usableSpace
    } catch (t: Throwable) {
        0L
    }

    /**
     * 정말 필요할 때만 — 고른 파일을 앱 저장소로 **한 번 복사**한다.
     *
     * 클라우드 문서 제공자(스트림)처럼 서술자로 바로 못 읽는 경우의 마지막 길이다.
     * 3.4GB 를 복사하므로 여유 공간을 먼저 확인하고, 진행률을 돌려준다.
     */
    fun copyIntoAppStorage(
        ctx: Context,
        onProgress: (name: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): Result<List<Picked>> {
        val items = picked(ctx)
        if (items.size != 2) return Result.failure(IllegalStateException("고른 파일이 두 개가 아닙니다"))
        val need = items.sumOf { it.size }
        if (need > 0 && freeBytes(ctx) < need + 200L * 1024 * 1024) {
            return Result.failure(
                IllegalStateException(
                    "앱 저장소에 ${Format.bytes(need)} 를 복사할 자리가 없습니다 " +
                        "(남은 ${Format.bytes(freeBytes(ctx))})"
                )
            )
        }
        val dir = modelDir(ctx)
        val out = mutableListOf<Picked>()
        for (p in items) {
            // 이름은 런타임이 기대하는 이름으로 맞춘다(mistral.rs 는 이름으로 찾는다)
            val target = File(dir, if (p.name.contains("mmproj", true)) "mmproj-F16.gguf" else "Qwen3.5-4B-Q4_K_M.gguf")
            try {
                ctx.contentResolver.openInputStream(p.uri)?.use { input ->
                    target.outputStream().use { output ->
                        val buf = ByteArray(1 shl 20)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            done += n
                            onProgress(target.name, done, p.size)
                        }
                        output.flush()
                    }
                } ?: return Result.failure(IllegalStateException("${p.name} 을 읽지 못했습니다"))
            } catch (t: Throwable) {
                return Result.failure(t)
            }
            out.add(Picked(Uri.fromFile(target), target.name, target.length(), fromAppStorage = true))
        }
        // 사본을 만들었으니 SAF 기억은 지운다 — 스트림이라 다시 시도해도 안 되고,
        // 지우지 않으면 다음에 고른 파일과 사본이 뒤섞인다.
        forget(ctx)
        return Result.success(out)
    }
}
