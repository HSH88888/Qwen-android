package com.hsh.qwen35

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 앱의 일 — 화면은 [ui] 만 보고, 여기서 네이티브·파일·로그를 다룬다.
 *
 * 원칙:
 *  * 오래 걸리는 일(모델 올리기·질문·내보내기)은 **전부 IO 스레드**에서 한다.
 *    메인 스레드가 멈추면 안드로이드가 앱을 죽인다(ANR) — 그러면 크래시 로그도 못 남긴다.
 *  * 모델 올리기는 네이티브가 **비동기**로 시작하고, 여기서 700ms 마다 상태를 물어
 *    화면과 로그를 갱신한다. 이 하트비트가 곧 "어디까지 살아 있었는가"의 증거다.
 *  * 실패는 전부 문장으로 바꿔 화면과 로그에 남긴다("코드 -1" 만 보여 주지 않는다).
 */
class AppState(private val app: Context) {

    var ui by mutableStateOf(UiState())
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val chats = ChatStore(app)
    private var pollJob: Job? = null
    private var nextId = System.currentTimeMillis()

    private val stageDir: String get() = File(app.filesDir, "stage").absolutePath

    /* ── 시작 ─────────────────────────────────────────────────────── */

    fun init() {
        val version = appVersion()
        RunLog.startRun(app, deviceName(), version)
        val prev = RunLog.lastCrash(app)
        RunLog.line(
            app,
            "앱 시작 · 런타임 ${if (NativeQwen.available) "있음 v${NativeQwen.versionOrZero()}" else "없음"} · " +
                "직전 ${if (prev.crashed) "끊김(${prev.crashStep})" else "정상"}",
        )

        // Rust 도 같은 파일에 쓰게 한다 — 두 쪽 줄이 시간 순으로 겹친다
        NativeQwen.setLog(RunLog.file(app).absolutePath)
        val tls = NativeQwen.prepareTls(app)
        RunLog.line(app, "TLS 초기화 ${if (tls) "ok" else "실패/생략"}")

        val ctxLen = ModelSource.ctxLength(app)
        val edge = ModelSource.maxEdge(app)
        val picked = ModelSource.picked(app)
        ui = ui.copy(
            nativeAvailable = NativeQwen.available,
            ctx = ctxLen,
            edge = edge,
            messages = chats.recent(),
            crashNote = prev.note(),
            crashDetail = prev.tail(6).ifBlank { null },
            modelLine = modelLineOf(picked),
        )
        statusStep() // 런타임이 이미 준비돼 있으면(프로세스가 살아 있는 경우) 바로 반영
        if (picked.size == 2) stage(quiet = true)
    }

    /* ── 파일 고르기 ───────────────────────────────────────────────── */

    /** SAF 로 두 파일을 골랐다. 기억해 두고 바로 검사한다. */
    fun onFilesPicked(uris: List<Uri>) {
        if (uris.size < 2) {
            ui = ui.copy(hint = "모델 파일과 mmproj 파일 두 개를 골라 주세요")
            return
        }
        ModelSource.forget(app)
        ModelSource.remember(app, uris.take(2))
        val picked = ModelSource.picked(app)
        ui = ui.copy(modelLine = modelLineOf(picked), modelOk = false, error = null)
        RunLog.line(app, "파일 선택 · ${picked.joinToString(" · ") { "${it.name} ${it.sizeText}" }}")
        stage()
    }

    /** 앱 저장소 사본을 쓰는 길(스트림 문서 제공자일 때). */
    fun copyToAppStorage() {
        if (ui.busyCopy) return
        ui = ui.copy(busyCopy = true, copyProgress = "복사 준비 중…")
        RunLog.line(app, "앱 저장소로 복사 시작 · 남은 ${Format.bytes(ModelSource.freeBytes(app))}")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                ModelSource.copyIntoAppStorage(app) { name, done, total ->
                    val pct = if (total > 0) done * 100 / total else 0
                    ui = ui.copy(copyProgress = "$name · ${Format.bytes(done)} / ${Format.bytes(total)} ($pct%)")
                }
            }
            ui = ui.copy(busyCopy = false, copyProgress = null)
            result.fold(
                onSuccess = { copied ->
                    RunLog.line(app, "복사 완료 · ${copied.joinToString(" · ") { "${it.name} ${it.sizeText}" }}")
                    ui = ui.copy(modelLine = modelLineOf(copied), modelOk = false, hint = "앱 저장소로 복사했습니다")
                    stage()
                },
                onFailure = { e ->
                    RunLog.line(app, "복사 실패 · ${e.message}")
                    ui = ui.copy(error = "복사 실패: ${e.message}")
                },
            )
        }
    }

    /** 고른 두 파일을 링크 폴더에 걸고 검사한다(3.4GB 복사 없음). */
    fun stage(quiet: Boolean = false) {
        if (ui.busyStaging) return
        ui = ui.copy(busyStaging = true)
        scope.launch {
            val out = withContext(Dispatchers.IO) {
                val paths = ModelSource.pathsForNative(app)
                    ?: return@withContext null
                RunLog.line(app, "stage · ${paths.joinToString(" · ")}")
                NativeQwen.stage(paths[0], paths[1], stageDir)
            }
            ui = ui.copy(busyStaging = false)
            if (out == null) {
                if (!quiet) ui = ui.copy(error = "고른 파일을 열지 못했습니다 — 다시 골라 주세요")
                RunLog.line(app, "stage 중단 · 서술자를 열지 못함")
                return@launch
            }
            if (out.ok) {
                val model = out.byRole("model")
                val mm = out.byRole("mmproj")
                val line = buildString {
                    if (model != null) append("${model.name} ${model.sizeText}")
                    if (mm != null) {
                        if (isNotEmpty()) append(" + ")
                        append("${mm.name} ${mm.sizeText}")
                    }
                }
                ui = ui.copy(modelOk = true, modelLine = line, error = null)
                RunLog.line(app, "stage ok · $line · ${out.byRole("model")?.head}")
            } else {
                ui = ui.copy(modelOk = false, error = out.err)
                RunLog.line(app, "stage 실패 · ${out.err}")
            }
        }
    }

    /* ── 모델 올리기 ───────────────────────────────────────────────── */

    fun loadModel() {
        if (ui.loading) return
        if (!ui.modelOk) {
            ui = ui.copy(hint = "먼저 모델 파일을 골라 주세요")
            return
        }
        ui = ui.copy(loading = true, error = null, phase = "loading", step = "0/7 준비")
        RunLog.line(app, "모델 올리기 요청 · ctx ${ui.ctx} · maxEdge ${ui.edge}")
        scope.launch {
            val started = withContext(Dispatchers.IO) {
                NativeQwen.prepareTls(app)
                NativeQwen.load(stageDir, ui.ctx, ui.edge)
            }
            RunLog.line(app, "load 반환 $started (0=시작 · 1=이미 준비 · -2=진행 중)")
            poll()
        }
    }

    /** 700ms 마다 상태를 묻고, 5초마다 메모리를 로그에 남긴다(살아 있다는 증거). */
    private fun poll() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var ticks = 0
            while (true) {
                val st = withContext(Dispatchers.IO) { NativeQwen.status() }
                ui = ui.copy(
                    step = st.step,
                    phase = st.phase,
                    modelReady = st.ready,
                    loading = st.loading,
                    memLine = if (ticks % 7 == 0) NativeQwen.memLine() else ui.memLine,
                    error = if (st.failed) st.err.ifBlank { "모델을 올리지 못했습니다" } else ui.error,
                )
                if (ticks % 7 == 0) {
                    RunLog.line(app, "heartbeat · ${st.step} · ${NativeQwen.memLine()}")
                    ui = ui.copy(tail = RunLog.read(app).lines().takeLast(8).joinToString("\n"))
                }
                if (st.ready) {
                    RunLog.line(app, "모델 준비됨 · ${Format.duration(st.ms)}")
                    ui = ui.copy(loading = false, modelReady = true, phase = "ready", hint = "모델이 준비되었습니다")
                    return@launch
                }
                if (st.failed) {
                    RunLog.line(app, "모델 올리기 실패 · ${st.err}")
                    addMessage(ChatMessage(nextId++, "error", "모델을 올리지 못했습니다:\n${st.err}"))
                    ui = ui.copy(loading = false, phase = "error", error = st.err)
                    return@launch
                }
                ticks++
                delay(700)
            }
        }
    }

    /** 화면이 처음 그려질 때 — 이미 올라와 있으면 반영. */
    private fun statusStep() {
        if (!NativeQwen.available) {
            ui = ui.copy(error = "런타임(libqwen35.so)이 없습니다 — 이 빌드는 모델을 올릴 수 없습니다")
            return
        }
        val st = NativeQwen.status()
        ui = ui.copy(
            step = st.step,
            phase = st.phase,
            modelReady = st.ready,
            loading = st.loading,
            ctx = if (st.ctx > 0) st.ctx else ui.ctx,
            edge = if (st.edge > 0) st.edge else ui.edge,
        )
        if (st.loading) poll()
    }

    /* ── 묻기 ─────────────────────────────────────────────────────── */

    fun attachPhoto(uri: Uri) {
        ui = ui.copy(pendingPhoto = uri.toString())
        RunLog.line(app, "사진 첨부 · $uri")
    }

    fun clearPhoto() {
        ui = ui.copy(pendingPhoto = null)
    }

    fun send(text: String) {
        val question = ContextBudget.clipInput(text.trim())
        val photo = ui.pendingPhoto
        if (question.isEmpty() && photo == null) return
        if (!ui.canAsk) {
            ui = ui.copy(hint = if (ui.thinking) "답을 기다리는 중입니다" else "먼저 모델을 올려 주세요")
            return
        }
        val user = ChatMessage(
            id = nextId++, role = "user",
            text = question.ifEmpty { "(사진)" },
            photoUri = photo,
        )
        addMessage(user)
        ui = ui.copy(pendingPhoto = null, thinking = true)
        RunLog.line(app, "질문 · ${question.length}자 · 사진 ${if (photo != null) "있음" else "없음"}")

        scope.launch {
            val history = ui.messages.filter { !it.isError }
            val turns = ContextBudget.turnsJson(history, ui.ctx)
            val t0 = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                val shot = photo?.let { PhotoLoader.load(app, Uri.parse(it), ui.edge) }
                if (photo != null && shot == null) {
                    return@withContext ChatResult(false, "", "사진을 읽지 못했습니다")
                }
                NativeQwen.chat(shot?.rgba, shot?.w ?: 0, shot?.h ?: 0, turns)
            }
            val ms = System.currentTimeMillis() - t0
            if (result.ok) {
                addMessage(ChatMessage(nextId++, "assistant", result.text.trim(), ms = ms))
                RunLog.line(app, "답 · ${result.text.length}자 · ${Format.duration(ms)}")
            } else {
                addMessage(ChatMessage(nextId++, "error", result.err, ms = ms))
                RunLog.line(app, "답 실패 · ${result.err}")
            }
            ui = ui.copy(thinking = false)
        }
    }

    private fun addMessage(m: ChatMessage) {
        chats.append(m)
        ui = ui.copy(messages = ui.messages + m)
    }

    fun clearChat() {
        chats.clear()
        ui = ui.copy(messages = emptyList())
        RunLog.line(app, "대화 지움")
    }

    /* ── 설정 ─────────────────────────────────────────────────────── */

    fun setSettings(ctxLen: Int, edge: Int) {
        ModelSource.saveSettings(app, ctxLen, edge)
        ui = ui.copy(ctx = ctxLen, edge = edge, hint = "설정을 저장했습니다(다음 올리기부터 적용)")
        RunLog.line(app, "설정 · ctx $ctxLen · maxEdge $edge")
    }

    /* ── 로그 내보내기 ─────────────────────────────────────────────── */


    fun snapshot(): LogExport.Snapshot = LogExport.Snapshot(
        appVersion = "${appVersion()} (${app.packageName})",
        device = deviceName(),
        android = "Android ${android.os.Build.VERSION.RELEASE} (sdk ${android.os.Build.VERSION.SDK_INT})",
        modelLine = ui.modelLine,
        statusLine = "${ui.badge}${if (ui.step.isNotEmpty()) " · ${ui.step}" else ""}" +
            (ui.error?.let { " · $it" } ?: ""),
        ctx = ui.ctx,
        edge = ui.edge,
        crashNote = ui.crashNote,
        runLog = RunLog.read(app),
        prevLog = RunLog.readPrev(app),
        logcat = "",
    )

    /** 내보내기 — 파일을 만들고 공유 인텐트를 돌려준다(화면이 띄운다). */
    fun exportLog(onReady: (Intent?) -> Unit) {
        if (ui.exporting) return
        ui = ui.copy(exporting = true)
        scope.launch {
            val out = withContext(Dispatchers.IO) {
                val snap = snapshot().copy(logcat = LogExport.logcat())
                val name = LogExport.fileName()
                val text = LogExport.buildText(snap)
                Triple(name, snap, LogExport.save(app, name, text))
            }
            val snap = out.second
            val saved = out.third
            RunLog.line(app, "내보내기 · ${LogExport.summary(snap)} · ${saved.where}")
            val intent = LogExport.shareIntent(app, saved.file)
            ui = ui.copy(
                exporting = false,
                lastExport = if (saved.ok) "저장: ${saved.where}" else "저장 실패 — 공유로 보내 주세요",
                hint = null,
                tail = RunLog.read(app).lines().takeLast(8).joinToString("\n"),
            )
            onReady(intent)
        }
    }

    fun refreshTail() {
        ui = ui.copy(tail = RunLog.read(app).lines().takeLast(20).joinToString("\n"))
    }

    fun hint(msg: String?) {
        ui = ui.copy(hint = msg)
    }

    fun dismissError() {
        ui = ui.copy(error = null)
    }

    fun dismissCrash() {
        ui = ui.copy(crashNote = null, crashDetail = null)
    }

    fun onDestroy() {
        RunLog.line(app, "앱 정지 요청 · 상태 ${ui.badge}")
        pollJob?.cancel()
        ModelSource.closeHeld()
    }

    /* ── 작은 도구 ─────────────────────────────────────────────────── */

    private fun modelLineOf(picked: List<ModelSource.Picked>): String =
        if (picked.isEmpty()) "모델을 아직 고르지 않았습니다"
        else picked.joinToString(" + ") { "${it.name} ${it.sizeText}" }

    private fun appVersion(): String = try {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        "${info.versionName} (code ${info.longVersionCode})"
    } catch (t: Throwable) {
        "?"
    }

    private fun deviceName(): String =
        "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
}
