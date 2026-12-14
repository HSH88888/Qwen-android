//! Qwen 3.5-4B — 폰에서 도는 채팅 런타임 (mistral.rs · CPU) + **크래시까지 남기는 기록**.
//!
//! 이 크레이트는 앱의 유일한 `.so`(`libqwen35.so`)이고, 하는 일은 네 가지다.
//!
//! 1. **stage** — 사용자가 SAF 로 고른 두 파일(모델 2.74GB · mmproj 720MB)을
//!    앱 저장소의 얇은 폴더에 **이름만 맞춰 걸어** 둔다(심볼릭 링크). 3.4GB 를 복사하지
//!    않으므로 저장 공간도, 복사 시간도 들지 않는다. 링크 대상은 SAF 파일 서술자
//!    (`/proc/self/fd/N`)일 수도, 폰 안의 진짜 경로일 수도 있다.
//! 2. **load** — mistral.rs 로 모델을 올린다. 단계마다(1/7 … 7/7) 디스크에 먼저 적는다.
//! 3. **chat** — 사진 1장 + 대화 몇 마디 → 답. 문맥 길이는 2048 토큰으로 묶는다.
//! 4. **기록** — `qwen35-core` 의 추적 로그로 단계·메모리(`MemAvailable`·`VmRSS`)를 남긴다.
//!    안드로이드가 메모리 때문에 프로세스를 죽여도 어디까지 갔는지 다음 실행에 읽힌다.
//!
//! ── 계약(앱 ↔ 런타임) ─────────────────────────────────────────────────────
//!
//! | C ABI | 앱(Kotlin) | 하는 일 |
//! |---|---|---|
//! | `q35_version()` | `NativeQwen.version()` | 10000 = 1.0.0 |
//! | `q35_init_android(env,ctx)` | `initContext()` | 안드로이드 TLS 인증서 검증 켜기 |
//! | `q35_set_log(path)` | `setLog()` | 추적 로그 파일 자리(앱과 같은 파일) |
//! | `q35_stage(m,p,dir)` | `stage()` | 링크 폴더 만들고 두 파일 검사 → JSON |
//! | `q35_load(dir,ctx,edge)` | `load()` | **비동기**로 올리기 시작(0 = 시작됨) |
//! | `q35_status()` | `status()` | 지금 어느 단계인가 → JSON |
//! | `q35_chat(rgba,w,h,turns)` | `chat()` | 사진+대화 → 답 → JSON |
//! | `q35_mem()` | `memLine()` | 메모리 한 줄(하트비트용) |
//! | `q35_last_error()` | `lastError()` | 마지막 실패 문장 |
//! | `q35_free(ptr,len)` | — | Rust 가 넘긴 문자열 해제(다리에서 처리) |
//!
//! ── 왜 단계마다 파일에 적는가 ──────────────────────────────────────────────
//!
//! 폰에서 3.4GB 모델을 올리다 앱이 사라지는 일은 대개 **OS 의 OOM Killer**(`lmkd`)가
//! 프로세스를 `SIGKILL` 하는 것이다. 그때는 Kotlin 콜백도, `onDestroy` 도, logcat 의
//! 마지막 줄도 남지 않는다. 디스크에 `flush` + `sync_all` 로 내려 둔 줄만 남는다.
//! 그래서 이 파일은 한 줄마다 `sync_all` 을 부른다(느리지만, 남는 것이 목적이다).

use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, Once, OnceLock};
use std::time::Instant;

use qwen35_core::{bytes_human, gguf, mem, trace::Tracer};
use serde_json::{json, Value};

use mistralrs::{GgufModelBuilder, RequestBuilder, TextMessageRole, TokenSource};

/// 런타임 버전(1.0.0). 빌드 스크립트가 `.so` 안에서 이 문자열을 확인한다.
pub const RUNTIME_TAG: &str = "runtime v1.0.0";
pub const VERSION_I32: i32 = 10000;

/// 앱이 고른 파일 이름과 무관하게, 런타임이 기대하는 이름.
/// (mistral.rs 는 `폴더/이름` 으로 찾으므로 링크 이름을 여기에 맞춘다)
pub const MODEL_FILE: &str = "Qwen3.5-4B-Q4_K_M.gguf";
pub const MMPROJ_FILE: &str = "mmproj-F16.gguf";

/// 사진 긴 변 상한 — 비전 타워가 보는 픽셀 수를 줄여 폰 메모리에 맞춘다.
pub const MAX_EDGE_DEFAULT: u32 = 768;
/// 문맥(시퀀스) 길이 기본값. KV 캐시 예약을 2K 로 묶는다(4K 면 두 배).
pub const CTX_DEFAULT: usize = 2048;
/// 앱 설정에서 고를 수 있는 범위(1024/2048 을 권장).
pub const CTX_MIN: usize = 512;
pub const CTX_MAX: usize = 4096;

/// 모델을 올리고 묻는 일은 **전용 스레드**에서 한다. 안드로이드 기본 스택은 1MB 라
/// mistral.rs 가 깊게 들어가면 스택 넘침(SIGSEGV)으로 프로세스가 죽는다.
pub const STACK_BYTES: usize = 8 * 1024 * 1024;

/// 올리기 단계 수 — 화면의 진행 표시와 로그가 같은 번호를 쓴다.
pub const LOAD_STEPS: u32 = 7;
/// 파일 걸기(stage) 단계 수.
pub const STAGE_STEPS: u32 = 4;

/// panic 을 잡았을 때 앱에 돌려주는 코드(앱은 "네이티브 패닉" 으로 읽는다).
pub const RC_PANIC: i32 = -4;

const ERROR_CAP: usize = 4000;

/* ── 작은 도구들 ───────────────────────────────────────────────────── */

fn lock_or_recover<T>(m: &'static Mutex<T>) -> MutexGuard<'static, T> {
    match m.lock() {
        Ok(g) => g,
        // 다른 스레드가 panic 으로 잠금을 오염시켰어도 내용은 그대로 쓴다
        Err(p) => p.into_inner(),
    }
}

fn clip(mut s: String, cap: usize) -> String {
    if s.len() <= cap {
        return s;
    }
    let mut end = cap;
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    s.truncate(end);
    s.push('…');
    s
}

/* ── 추적 로그 ─────────────────────────────────────────────────────── */

static TRACER: OnceLock<Mutex<Option<Arc<Tracer>>>> = OnceLock::new();

fn tracer_slot() -> &'static Mutex<Option<Arc<Tracer>>> {
    TRACER.get_or_init(|| Mutex::new(None))
}

/// 앱이 부른다 — 앱이 쓰는 로그 파일과 **같은 파일**에 Rust 도 줄을 남긴다.
pub fn set_log_path(path: &str) -> i32 {
    if path.is_empty() {
        return -1;
    }
    match Tracer::create(path) {
        Ok(t) => {
            *lock_or_recover(tracer_slot()) = Some(Arc::new(t));
            0
        }
        Err(e) => {
            // 로그를 못 열어도 앱은 계속 간다(화면에만 알린다)
            eprintln!("qwen35: 추적 로그를 열지 못했습니다({path}): {e}");
            -1
        }
    }
}

fn tracer() -> Option<Arc<Tracer>> {
    lock_or_recover(tracer_slot()).clone()
}

/// 로그 한 줄. 로그가 없으면 조용히 넘어간다(로그 때문에 앱이 죽으면 안 된다).
fn log(msg: &str) {
    if let Some(t) = tracer() {
        t.rs(msg);
    }
}

/// 메모리 형편을 곁들여 남긴다 — OOM 으로 죽었는지 나중에 가릴 수 있게.
fn log_mem(tag: &str) {
    log(&mem::snapshot(tag));
}

/* ── 상태 ─────────────────────────────────────────────────────────── */

/// 0 = 미로드, 1 = 올리는 중, 2 = 준비됨, 3 = 실패
static PHASE: AtomicI32 = AtomicI32::new(0);
static LOADING: AtomicBool = AtomicBool::new(false);
static LAST_MS: OnceLock<Mutex<u64>> = OnceLock::new();

struct Slot {
    step: String,
    err: String,
    ctx: usize,
    edge: u32,
    started: Option<Instant>,
}

fn slot() -> &'static Mutex<Slot> {
    static S: OnceLock<Mutex<Slot>> = OnceLock::new();
    S.get_or_init(|| {
        Mutex::new(Slot {
            step: String::new(),
            err: String::new(),
            ctx: CTX_DEFAULT,
            edge: MAX_EDGE_DEFAULT,
            started: None,
        })
    })
}

fn phase_name(p: i32) -> &'static str {
    match p {
        1 => "loading",
        2 => "ready",
        3 => "error",
        _ => "idle",
    }
}

fn set_phase(p: i32) {
    PHASE.store(p, Ordering::SeqCst);
    if p == 2 {
        *lock_or_recover(LAST_MS.get_or_init(|| Mutex::new(0))) = qwen35_core::trace::now_ms();
    }
}

fn set_error(msg: String) {
    let msg = clip(msg, ERROR_CAP);
    lock_or_recover(slot()).err = msg.clone();
    set_phase(3);
}

fn fail(msg: &str) {
    set_error(msg.to_string());
    log(&format!("end load FAIL · {msg}"));
    log_mem("mem at failure");
}

/// 단계 표시 + 로그를 한 번에.
fn set_step(n: u32, name: &str, detail: &str) {
    {
        let mut s = lock_or_recover(slot());
        s.step = if detail.is_empty() {
            format!("{n}/{LOAD_STEPS} {name}")
        } else {
            format!("{n}/{LOAD_STEPS} {name} — {detail}")
        };
    }
    if let Some(t) = tracer() {
        t.step(n, LOAD_STEPS, name, detail);
    }
    log_mem(&format!("mem at step {n}"));
}

/* ── panic hook ───────────────────────────────────────────────────── */

static HOOK: Once = Once::new();

fn payload_text(p: &(dyn std::any::Any + Send)) -> String {
    if let Some(s) = p.downcast_ref::<&str>() {
        (*s).to_string()
    } else if let Some(s) = p.downcast_ref::<String>() {
        s.clone()
    } else {
        "알 수 없는 panic".to_string()
    }
}

/// panic 이 나면 **문장과 위치**를 로그·`lastError` 에 남기고, 원래 hook(logcat)도 부른다.
fn install_panic_hook() {
    HOOK.call_once(|| {
        let prev = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |info| {
            let msg = payload_text(info.payload());
            let loc = info
                .location()
                .map(|l| format!("{}:{}", l.file(), l.line()))
                .unwrap_or_else(|| "위치 미상".to_string());
            set_error(format!("네이티브 패닉: {msg} ({loc})"));
            log(&format!("panic: {msg} ({loc})"));
            prev(info);
        }));
    });
}

/* ── 안드로이드 TLS 초기화 ─────────────────────────────────────────
 * reqwest 0.13(hf-hub 경유)은 인증서 검증을 rustls-platform-verifier 에 맡긴다.
 * 그 크레이트는 안드로이드에서 JVM·Context 를 먼저 받아 두지 않으면 검증하는 순간
 * `Expect rustls-platform-verifier to be initialized` 로 panic 한다.
 * 0 = 아직, 1 = 성공, -1 = 실패(다시 시도하지 않는다)
 */
static TLS_INIT: AtomicI32 = AtomicI32::new(0);

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "C" fn q35_init_android(
    env: *mut std::ffi::c_void,
    context: *mut std::ffi::c_void,
) -> i32 {
    install_panic_hook();
    let prev = TLS_INIT.load(Ordering::SeqCst);
    if prev != 0 {
        return if prev > 0 { 0 } else { -1 };
    }
    let rc = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        init_android_tls(env, context)
    }))
    .unwrap_or(-1);
    TLS_INIT.store(if rc == 0 { 1 } else { -1 }, Ordering::SeqCst);
    rc
}

#[cfg(target_os = "android")]
fn init_android_tls(env: *mut std::ffi::c_void, context: *mut std::ffi::c_void) -> i32 {
    if env.is_null() || context.is_null() {
        set_error("TLS 초기화: JNIEnv 또는 Context 가 비어 있습니다".to_string());
        return -1;
    }
    let mut unowned = unsafe { jni::EnvUnowned::from_raw(env as *mut jni::sys::JNIEnv) };
    let raw = context as jni::sys::jobject;
    let outcome = unowned
        .with_env(|e| {
            let ctx = unsafe { jni::objects::JObject::from_raw(e, raw) };
            rustls_platform_verifier::android::init_with_env(e, ctx)
        })
        .into_outcome();
    match outcome {
        jni::Outcome::Ok(()) => 0,
        jni::Outcome::Err(err) => {
            set_error(format!("TLS 초기화 실패: {err}"));
            -1
        }
        jni::Outcome::Panic(_) => {
            set_error("TLS 초기화 중 네이티브 패닉".to_string());
            -1
        }
    }
}

#[cfg(not(target_os = "android"))]
#[no_mangle]
pub extern "C" fn q35_init_android(
    _env: *mut std::ffi::c_void,
    _context: *mut std::ffi::c_void,
) -> i32 {
    0
}

fn tls_state_text() -> &'static str {
    match TLS_INIT.load(Ordering::SeqCst) {
        1 => "ok",
        -1 => "실패 — 네트워크 인증서 검증이 panic 할 수 있습니다",
        _ => "없음 — 앱이 initContext 를 부르지 않았습니다(네트워크 인증서 검증 시 panic)",
    }
}

/* ── 모델 파일 걸기(stage) ──────────────────────────────────────────
 * 사용자는 SAF 로 고른 파일을 `content://…` URI 로만 들고 있다. mistral.rs 는
 * `폴더/이름` 으로 파일을 찾으므로, 앱 저장소의 얇은 폴더에 **이름을 맞춘 링크**를
 * 걸어 준다. 링크 대상이 `/proc/self/fd/N`(SAF 서술자)이어도 커널이 그대로 풀어 준다.
 * 3.4GB 를 복사하지 않는 이유가 여기 있다.
 */

/// 링크 하나를 걸고, 링크를 통해 **다시 열어** 크기·머리말을 확인한다.
fn link_and_check(src: &str, stage: &Path, name: &str) -> Result<Value, String> {
    let src_path = Path::new(src);
    // 링크의 진짜 대상(진단용): `/proc/self/fd/42` → `/storage/emulated/0/Download/….gguf`
    let target = std::fs::read_link(src_path)
        .map(|p| p.to_string_lossy().to_string())
        .unwrap_or_else(|_| src.to_string());
    if target.starts_with("pipe:") || target.starts_with("socket:") {
        return Err(format!(
            "{name}: 이 파일은 스트림({target})입니다 — 클라우드/스트리밍 문서 제공자는 \
             모델로 쓸 수 없습니다. 앱의 「앱 저장소로 복사」로 한 번 복사한 뒤 그 파일을 고르세요"
        ));
    }
    let meta = std::fs::metadata(src_path)
        .map_err(|e| format!("{name}: 원본 파일을 볼 수 없습니다({src}): {e}"))?;
    let size = meta.len();
    if size < gguf::HEAD_LEN as u64 {
        return Err(format!(
            "{name}: 파일이 너무 작습니다({}바이트) — 아직 다 받지 못한 파일일 수 있습니다",
            size
        ));
    }
    let head = gguf::read_head(src_path).map_err(|e| format!("{name}: {e}"))?;

    // ── 링크 걸기(같은 이름이 남아 있으면 지우고 새로) ──
    let dest = stage.join(name);
    let _ = std::fs::remove_file(&dest);
    std::os::unix::fs::symlink(src_path, &dest)
        .map_err(|e| format!("{name}: 링크를 만들지 못했습니다({}): {e}", dest.display()))?;

    // ── 링크를 통해 **다시** 확인 — 이 검사가 통과해야 mistral.rs 도 읽는다 ──
    let via = std::fs::metadata(&dest).map_err(|e| {
        format!("{name}: 링크를 따라가지 못했습니다: {e} — 앱 저장소로 복사가 필요합니다")
    })?;
    if via.len() != size {
        return Err(format!(
            "{name}: 링크를 통한 크기가 다릅니다({} vs {size}) — 앱 저장소로 복사가 필요합니다",
            via.len()
        ));
    }
    let head2 = gguf::read_head(&dest).map_err(|e| format!("{name}: 링크로 읽기 실패: {e}"))?;

    Ok(json!({
        "role": if gguf::is_mmproj(name) { "mmproj" } else { "model" },
        "name": name,
        "size": size,
        "sizeText": bytes_human(size),
        "target": target,
        "head": head2.summary(),
    }))
}

/// 사용자가 고른 파일의 **이름**을 알아낸다 — 서술자 경로(`/proc/self/fd/N`)면
/// 링크의 진짜 대상을 따라가 파일 이름만 뽑는다. 이름은 본체/mmproj 를 가르는 1차 기준이다.
fn display_name(src: &str) -> String {
    let direct = Path::new(src)
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_default();
    // /proc/self/fd/42 같은 이름은 파일 이름이 아니다 — 실제 대상의 이름을 본다
    if src.starts_with("/proc/") || direct.chars().all(|c| c.is_ascii_digit()) {
        if let Ok(target) = std::fs::read_link(src) {
            if let Some(n) = target.file_name() {
                return n.to_string_lossy().to_string();
            }
        }
    }
    direct
}

/// 두 파일(순서 무관)을 링크 폴더에 걸고 검사한다. 결과는 JSON(앱이 그대로 화면에 쓴다).
pub fn stage(src_a: &str, src_b: &str, stage_dir: &str) -> String {
    install_panic_hook();
    if let Some(t) = tracer() {
        t.begin("stage", &format!("a={src_a} · b={src_b} · dir={stage_dir}"));
    }
    let stage = PathBuf::from(stage_dir);
    let mut result = json!({ "ok": false, "dir": stage_dir, "files": [], "err": "" });

    if let Err(e) = std::fs::create_dir_all(&stage) {
        let msg = format!(
            "앱 저장소 폴더를 만들지 못했습니다({}): {e}",
            stage.display()
        );
        log(&format!("end stage FAIL · {msg}"));
        result["err"] = json!(msg);
        return result.to_string();
    }
    if let Some(t) = tracer() {
        t.step(1, STAGE_STEPS, "prepare_dir", stage_dir);
        // 이전 실행의 링크는 지운다(대상이 사라졌을 수 있다)
        for name in [MODEL_FILE, MMPROJ_FILE] {
            let _ = std::fs::remove_file(stage.join(name));
        }
        t.step(2, STAGE_STEPS, "inspect", "이름·크기·GGUF 머리말 확인");
    }

    // 이름과 크기로 본체/비전 타워를 가른다(순서를 앱이 맞출 필요가 없다)
    let mut named: Vec<(String, u64)> = Vec::new();
    for src in [src_a, src_b] {
        let name = display_name(src);
        let size = std::fs::metadata(src).map(|m| m.len()).unwrap_or(0);
        log(&format!(
            "stage source · {name} · {} · {src}",
            bytes_human(size)
        ));
        named.push((name, size));
    }
    let paired = match gguf::pair_files(named.clone()) {
        Ok(p) => p,
        Err(e) => {
            log(&format!("end stage FAIL · {e}"));
            result["err"] = json!(format!(
                "{e} ({:?})",
                named.iter().map(|(n, _)| n).collect::<Vec<_>>()
            ));
            return result.to_string();
        }
    };
    // pair_files 는 (이름, 크기) 만 돌려준다 — 그 이름으로 원본 경로를 다시 찾는다
    let src_of = |name: &str| -> String {
        for src in [src_a, src_b] {
            if display_name(src) == name {
                return src.to_string();
            }
        }
        src_a.to_string()
    };
    let ((model_name, _), (mmproj_name, _)) = paired;
    let model_src = src_of(&model_name);
    let mmproj_src = src_of(&mmproj_name);
    log(&format!(
        "stage pair · model={model_name} · mmproj={mmproj_name}"
    ));

    let model = link_and_check(&model_src, &stage, MODEL_FILE);
    let mmproj = link_and_check(&mmproj_src, &stage, MMPROJ_FILE);
    let mut files = Vec::new();
    let mut err = String::new();
    match model {
        Ok(v) => {
            log(&format!(
                "stage model ok · {} · {} · {}",
                v["sizeText"].as_str().unwrap_or("?"),
                v["head"].as_str().unwrap_or("?"),
                v["target"].as_str().unwrap_or("?")
            ));
            files.push(v);
        }
        Err(e) => err = e,
    }
    match mmproj {
        Ok(v) => {
            log(&format!(
                "stage mmproj ok · {} · {} · {}",
                v["sizeText"].as_str().unwrap_or("?"),
                v["head"].as_str().unwrap_or("?"),
                v["target"].as_str().unwrap_or("?")
            ));
            files.push(v);
        }
        Err(e) => {
            err = if err.is_empty() {
                e
            } else {
                format!("{err} / {e}")
            }
        }
    }
    result["files"] = json!(files);

    if err.is_empty() {
        if let Some(t) = tracer() {
            t.step(3, STAGE_STEPS, "link", "두 파일 이름을 맞춰 링크");
            t.step(4, STAGE_STEPS, "verify", "링크로 다시 열어 확인");
            t.end("stage", true, "두 파일 확인됨");
        }
        result["ok"] = json!(true);
    } else {
        log(&format!("end stage FAIL · {err}"));
        result["err"] = json!(err);
    }
    result.to_string()
}

/* ── 모델 올리기 ─────────────────────────────────────────────────── */

struct Runtime {
    model: mistralrs::Model,
    rt: tokio::runtime::Runtime,
}

static RUNTIME: OnceLock<Mutex<Option<Runtime>>> = OnceLock::new();

fn runtime_slot() -> &'static Mutex<Option<Runtime>> {
    RUNTIME.get_or_init(|| Mutex::new(None))
}

fn panic_error() -> String {
    let msg = lock_or_recover(slot()).err.clone();
    if msg.is_empty() {
        "네이티브 패닉 — 런타임이 오류 문장을 남기지 않았습니다".to_string()
    } else {
        msg
    }
}

/// 로그에 남길 단계 이름 — 앱 화면과 로그가 같은 말을 쓴다.
pub fn step_names() -> [&'static str; 7] {
    [
        "config", "files", "env", "tls", "runtime", "builder", "ready",
    ]
}

/// 모델을 **비동기로** 올리기 시작한다.
///
/// * `0` = 시작했다(진행은 `status()` 로 본다)
/// * `1` = 이미 올라와 있다
/// * `-2` = 이미 올리는 중
/// * `-1` = 요청이 잘못됐다(경로·값)
pub fn load(dir: &str, ctx: usize, edge: u32) -> i32 {
    install_panic_hook();
    let ctx = ctx.clamp(CTX_MIN, CTX_MAX);
    let edge = edge.clamp(256, 1280);
    {
        let mut s = lock_or_recover(slot());
        s.err.clear();
        s.ctx = ctx;
        s.edge = edge;
        s.started = Some(Instant::now());
        s.step = format!("0/{LOAD_STEPS} 준비");
    }

    if PHASE.load(Ordering::SeqCst) == 2 {
        log("load: 이미 올라와 있음 — 그대로 씁니다");
        return 1;
    }
    if LOADING.swap(true, Ordering::SeqCst) {
        log("load: 이미 올리는 중 — 겹쳐 부르지 않습니다");
        return -2;
    }
    if dir.is_empty() || !Path::new(dir).is_dir() {
        LOADING.store(false, Ordering::SeqCst);
        set_error(format!("모델 폴더가 없습니다: {dir}"));
        return -1;
    }

    set_phase(1);
    if let Some(t) = tracer() {
        t.begin(
            "load",
            &format!("{dir} · ctx {ctx} · maxEdge {edge} · cpu · {RUNTIME_TAG}"),
        );
    }
    log_mem("mem at load start");

    let dir_owned = dir.to_string();
    let spawned = std::thread::Builder::new()
        .name("q35-load".to_string())
        .stack_size(STACK_BYTES)
        .spawn(move || {
            let out = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                load_inner(&dir_owned, ctx, edge)
            }));
            match out {
                Ok(Ok(())) => {}
                Ok(Err(e)) => fail(&e),
                // 차단막 안에서 panic — hook 이 남긴 문장을 그대로 쓴다
                Err(_) => fail(&panic_error()),
            }
            LOADING.store(false, Ordering::SeqCst);
        });
    if let Err(e) = spawned {
        LOADING.store(false, Ordering::SeqCst);
        fail(&format!("로드 스레드를 만들지 못했습니다: {e}"));
        return -1;
    }
    0
}

fn load_inner(dir: &str, ctx: usize, edge: u32) -> Result<(), String> {
    let t0 = Instant::now();

    // 1/7 — 요청 값. 여기서부터 모든 값이 로그에 남는다(나중에 같은 조건을 재현할 수 있게).
    set_step(
        1,
        "config",
        &format!("ctx {ctx} · maxEdge {edge} · cpu · {RUNTIME_TAG}"),
    );
    if let Some(t) = tracer() {
        t.rs(&format!(
            "threads: {:?}",
            std::thread::available_parallelism().map(|n| n.get())
        ));
    }

    // 2/7 — 파일. 링크 폴더에 두 파일이 실제로 있고, GGUF 머리말이 맞는지 **다시** 본다.
    let model = Path::new(dir).join(MODEL_FILE);
    let mmproj = Path::new(dir).join(MMPROJ_FILE);
    let mut total = 0u64;
    for (name, p) in [(MODEL_FILE, &model), (MMPROJ_FILE, &mmproj)] {
        let meta = std::fs::metadata(p)
            .map_err(|e| format!("{name} 를 열 수 없습니다({}): {e}", p.display()))?;
        let head = gguf::read_head(p).map_err(|e| format!("{name}: {e}"))?;
        total += meta.len();
        log(&format!(
            "file {name} · {} · {} · {}",
            bytes_human(meta.len()),
            head.summary(),
            p.display()
        ));
    }
    set_step(2, "files", &format!("합계 {}", bytes_human(total)));

    // 3/7 — 안드로이드에는 HOME 이 없다. mistral.rs·hf-hub·dirs 가 "No home directory." 로
    //        죽던 자리라, 모델 폴더를 HOME 으로 삼아 캐시 자리를 미리 만든다.
    prepare_env(dir);
    set_step(3, "env", "HOME · HF_HOME · TMPDIR 준비");

    // 4/7 — 안드로이드 TLS. 비전 GGUF 는 Hugging Face 에 곁파일(config.json 등)을 물어보므로
    //        이 상태가 중요하다(초기화가 안 됐으면 검증 순간 panic).
    set_step(4, "tls", tls_state_text());

    // 5/7 — tokio 런타임(워커도 8MB 스택).
    let rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .thread_stack_size(STACK_BYTES)
        .enable_all()
        .build()
        .map_err(|e| format!("tokio 런타임을 만들지 못했습니다: {e}"))?;
    set_step(5, "runtime", "tokio · 워커 2 · 8MB 스택");

    // 6/7 — 여기가 가장 오래 걸리고(수십 초~수 분) 가장 많이 먹는(3GB+) 단계다.
    //        로그에 시작 시각과 메모리를 남겨 두면, 여기서 죽었는지 다음 실행에 바로 안다.
    set_step(6, "builder", "mistral.rs 모델 올리기 시작(가장 오래 걸림)");
    let build_started = Instant::now();
    let built = rt.block_on(async {
        GgufModelBuilder::new(dir.to_string(), vec![MODEL_FILE])
            // 비전 타워(mmproj) — 사진을 읽으려면 필요하다
            .with_mmproj_files(vec![MMPROJ_FILE])
            // 공개 모델만 본다(토큰 없이). CacheToken 이면 없는 토큰 파일을 뒤져 경고를 남긴다
            .with_token_source(TokenSource::None)
            .with_max_edge(edge)
            .with_max_model_len(ctx)
            .with_force_cpu()
            // 한 번에 한 질문 — KV 캐시를 늘리지 않는다
            .with_max_num_seqs(1)
            .build()
            .await
    });
    let model = match built {
        Ok(m) => m,
        Err(e) => {
            return Err(format!(
                "모델을 올리지 못했습니다({:.1}초): {e:#}",
                build_started.elapsed().as_secs_f32()
            ))
        }
    };
    log(&format!(
        "builder done · {:.1}초",
        build_started.elapsed().as_secs_f32()
    ));

    // 7/7 — 준비됨.
    *lock_or_recover(runtime_slot()) = Some(Runtime { model, rt });
    set_phase(2);
    set_step(
        7,
        "ready",
        &format!("총 {:.1}초", t0.elapsed().as_secs_f32()),
    );
    if let Some(t) = tracer() {
        t.end(
            "load",
            true,
            &format!("{:.1}초", t0.elapsed().as_secs_f32()),
        );
    }
    log_mem("mem when ready");
    Ok(())
}

/// mistral.rs 가 찾는 홈·캐시·임시 폴더를 모델 폴더 아래에 만든다.
/// `set_var` 는 프로세스 전역이라 한 번만 넣으면 그 뒤 모든 호출이 본다.
fn prepare_env(dir: &str) {
    let home = PathBuf::from(dir);
    if std::fs::create_dir_all(&home).is_err() {
        return;
    }
    let pairs: Vec<(&str, PathBuf)> = vec![
        ("HOME", home.clone()),
        ("HF_HOME", home.join(".hf")),
        ("XDG_CACHE_HOME", home.join(".cache")),
        ("XDG_DATA_HOME", home.join(".local/share")),
        ("XDG_CONFIG_HOME", home.join(".config")),
        ("TMPDIR", home.join(".tmp")),
    ];
    for (key, path) in pairs {
        let _ = std::fs::create_dir_all(&path);
        let empty = std::env::var_os(key).map(|v| v.is_empty()).unwrap_or(true);
        if empty {
            std::env::set_var(key, &path);
        }
    }
    log(&format!("env · HOME={dir} · HF_HOME={dir}/.hf"));
}

/* ── 묻기 ─────────────────────────────────────────────────────────── */

/// 대화 한 마디(`turns` JSON 의 원소).
struct Turn {
    role: TextMessageRole,
    text: String,
}

fn parse_turns(json_text: &str) -> Result<Vec<Turn>, String> {
    let v: Value =
        serde_json::from_str(json_text).map_err(|e| format!("대화 형식이 잘못됐습니다: {e}"))?;
    let arr = v.as_array().ok_or("대화가 배열이 아닙니다")?;
    if arr.is_empty() {
        return Err("물어볼 내용이 없습니다".to_string());
    }
    let mut out = Vec::with_capacity(arr.len());
    for item in arr {
        let role = match item.get("role").and_then(|r| r.as_str()).unwrap_or("user") {
            "system" => TextMessageRole::System,
            "assistant" => TextMessageRole::Assistant,
            _ => TextMessageRole::User,
        };
        let text = item
            .get("text")
            .and_then(|t| t.as_str())
            .unwrap_or("")
            .to_string();
        if text.is_empty() && !matches!(role, TextMessageRole::System) {
            continue;
        }
        out.push(Turn { role, text });
    }
    if out.is_empty() {
        return Err("물어볼 내용이 없습니다".to_string());
    }
    Ok(out)
}

/// 사진 + 대화 → 답. 실패하면 `Err(문장)`.
///
/// 사진은 **마지막 사용자 마디**에 붙는다(그것이 지금 묻는 것이다).
pub fn chat(rgba: Option<&[u8]>, w: usize, h: usize, turns_json: &str) -> Result<String, String> {
    install_panic_hook();
    let turns = parse_turns(turns_json)?;
    let ctx = lock_or_recover(slot()).ctx;
    // 답에 쓸 토큰 — 문맥의 절반을 넘기지 않는다(문맥을 넘기면 mistral.rs 가 오류를 낸다)
    let max_new = (ctx / 2).clamp(64, 768);

    if let Some(t) = tracer() {
        t.begin(
            "ask",
            &format!(
                "{}마디 · {}자 · 사진 {} · maxNew {max_new}",
                turns.len(),
                turns.iter().map(|x| x.text.chars().count()).sum::<usize>(),
                if rgba.is_some() {
                    format!("{w}x{h}")
                } else {
                    "없음".to_string()
                }
            ),
        );
    }
    let started = Instant::now();

    if PHASE.load(Ordering::SeqCst) != 2 {
        let msg =
            "모델이 아직 준비되지 않았습니다 — 「모델 올리기」를 먼저 눌러 주세요".to_string();
        log(&format!("end ask FAIL · {msg}"));
        return Err(msg);
    }

    // 8MB 스택 스레드로 넘긴다(사진·대화는 소유권을 넘겨야 한다)
    let buf = rgba.map(|r| r.to_vec());
    let json_owned = turns_json.to_string();
    let spawned = std::thread::Builder::new()
        .name("q35-ask".to_string())
        .stack_size(STACK_BYTES)
        .spawn(move || {
            std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                ask_inner(buf.as_deref(), w, h, &json_owned, max_new)
            }))
        })
        .map_err(|e| format!("질문 스레드를 만들지 못했습니다: {e}"))?;

    let joined = match spawned.join() {
        Ok(Ok(r)) => r,
        // 차단막 안에서 panic
        Ok(Err(_)) | Err(_) => Err(panic_error()),
    };
    let secs = started.elapsed().as_secs_f32();
    match &joined {
        Ok(text) => {
            log(&format!(
                "ask ok · {}자 · {:.1}초 · {:.1}자/초",
                text.chars().count(),
                secs,
                text.chars().count() as f32 / secs.max(0.01)
            ));
            if let Some(t) = tracer() {
                t.end("ask", true, &format!("{secs:.1}초"));
            }
            log_mem("mem after ask");
            Ok(text.clone())
        }
        Err(e) => {
            log(&format!("end ask FAIL · {e}"));
            log_mem("mem at ask failure");
            Err(e.clone())
        }
    }
}

fn ask_inner(
    rgba: Option<&[u8]>,
    w: usize,
    h: usize,
    turns_json: &str,
    max_new: usize,
) -> Result<String, String> {
    let turns = parse_turns(turns_json)?;
    let mut guard = lock_or_recover(runtime_slot());
    let Some(state) = guard.as_mut() else {
        return Err("모델이 아직 올라가지 않았습니다".to_string());
    };

    // 사진은 마지막 사용자 마디에 붙는다
    let img = match rgba {
        Some(b) => Some(rgba_to_image(b, w, h).ok_or("사진을 읽지 못했습니다")?),
        None => None,
    };
    let last_user = turns
        .iter()
        .rposition(|t| matches!(t.role, TextMessageRole::User));

    let mut rb = RequestBuilder::new();
    for (i, t) in turns.into_iter().enumerate() {
        let role = t.role;
        rb = match (&img, Some(i) == last_user) {
            (Some(image), true) => rb.add_image_message(role, t.text, vec![image.clone()]),
            _ => rb.add_message(role, t.text),
        };
    }
    let rb = rb
        .set_sampler_max_len(max_new)
        // 폰에서는 생각(thinking)을 끄고 바로 답한다 — 느리고 토큰을 많이 쓴다
        .enable_thinking(false)
        .set_sampler_temperature(0.7);

    let rt = &state.rt;
    let model = &state.model;
    let resp = rt
        .block_on(async { model.send_chat_request(rb).await })
        .map_err(|e| format!("모델 오류: {e}"))?;
    let text = resp
        .choices
        .first()
        .and_then(|c| c.message.content.clone())
        .unwrap_or_default();
    if text.trim().is_empty() {
        return Err("모델이 빈 답을 냈습니다 — 다시 물어봐 주세요".to_string());
    }
    log(&format!(
        "usage · prompt {} · completion {} 토큰",
        resp.usage.prompt_tokens, resp.usage.completion_tokens
    ));
    Ok(text)
}

fn rgba_to_image(rgba: &[u8], w: usize, h: usize) -> Option<image::DynamicImage> {
    use image::{ImageBuffer, Rgba};
    if w == 0 || h == 0 || rgba.len() < w * h * 4 {
        return None;
    }
    let buf: ImageBuffer<Rgba<u8>, _> =
        ImageBuffer::from_raw(w as u32, h as u32, rgba[..w * h * 4].to_vec())?;
    Some(image::DynamicImage::ImageRgba8(buf))
}

/* ── 상태·메모리 ───────────────────────────────────────────────────── */

pub fn status_json() -> String {
    let p = PHASE.load(Ordering::SeqCst);
    let s = lock_or_recover(slot());
    let ms = s
        .started
        .map(|i| i.elapsed().as_millis() as u64)
        .unwrap_or(0);
    json!({
        "phase": phase_name(p),
        "phaseCode": p,
        "step": s.step,
        "err": s.err,
        "ctx": s.ctx,
        "edge": s.edge,
        "ms": ms,
        "lastReadyMs": *lock_or_recover(LAST_MS.get_or_init(|| Mutex::new(0))),
        "steps": LOAD_STEPS,
    })
    .to_string()
}

/* ── C ABI (jni_shim.c 가 부른다) ─────────────────────────────────── */

fn cstr<'a>(p: *const c_char) -> &'a str {
    if p.is_null() {
        ""
    } else {
        unsafe { CStr::from_ptr(p).to_str().unwrap_or("") }
    }
}

fn leak(mut v: Vec<u8>, out_len: *mut i32) -> *mut u8 {
    v.shrink_to_fit();
    let len = v.len();
    let ptr = v.as_mut_ptr();
    std::mem::forget(v);
    if !out_len.is_null() {
        unsafe {
            *out_len = len as i32;
        }
    }
    ptr
}

fn leak_str(s: String, out_len: *mut i32) -> *mut u8 {
    leak(s.into_bytes(), out_len)
}

#[no_mangle]
pub extern "C" fn q35_version() -> i32 {
    VERSION_I32
}

#[no_mangle]
pub extern "C" fn q35_set_log(path: *const c_char) -> i32 {
    set_log_path(cstr(path))
}

#[no_mangle]
pub extern "C" fn q35_stage(
    a: *const c_char,
    b: *const c_char,
    dir: *const c_char,
    out_len: *mut i32,
) -> *mut u8 {
    let out = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        stage(cstr(a), cstr(b), cstr(dir))
    }))
    .unwrap_or_else(|_| json!({ "ok": false, "err": panic_error() }).to_string());
    leak_str(out, out_len)
}

#[no_mangle]
pub extern "C" fn q35_load(dir: *const c_char, ctx: i32, edge: i32) -> i32 {
    let ctx = if ctx <= 0 { CTX_DEFAULT } else { ctx as usize };
    let edge = if edge <= 0 {
        MAX_EDGE_DEFAULT
    } else {
        edge as u32
    };
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| load(cstr(dir), ctx, edge)))
        .unwrap_or(RC_PANIC)
}

#[no_mangle]
pub extern "C" fn q35_status(out_len: *mut i32) -> *mut u8 {
    leak_str(status_json(), out_len)
}

#[no_mangle]
pub extern "C" fn q35_chat(
    rgba: *const u8,
    w: i32,
    h: i32,
    turns: *const c_char,
    out_len: *mut i32,
) -> *mut u8 {
    // 호출자가 사진 없이 물으면 rgba = null, w = h = 0
    let buf = if rgba.is_null() || w <= 0 || h <= 0 {
        None
    } else {
        let n = w as usize * h as usize * 4;
        Some(unsafe { std::slice::from_raw_parts(rgba, n) })
    };
    let turns = cstr(turns);
    let out = match chat(buf, w.max(0) as usize, h.max(0) as usize, turns) {
        Ok(text) => json!({ "ok": true, "text": text }).to_string(),
        Err(e) => json!({ "ok": false, "err": e }).to_string(),
    };
    leak_str(out, out_len)
}

#[no_mangle]
pub extern "C" fn q35_mem(out_len: *mut i32) -> *mut u8 {
    leak_str(mem::snapshot("mem"), out_len)
}

#[no_mangle]
pub extern "C" fn q35_last_error(out_len: *mut i32) -> *mut u8 {
    leak_str(lock_or_recover(slot()).err.clone(), out_len)
}

#[no_mangle]
pub extern "C" fn q35_free(ptr: *mut u8, len: i32) {
    if ptr.is_null() || len < 0 {
        return;
    }
    unsafe {
        let _ = Vec::from_raw_parts(ptr, len as usize, len as usize);
    }
}

/// 쓰지 않는 경고를 막기 위한 표시(빌드 스크립트가 이름을 확인한다).
#[no_mangle]
pub extern "C" fn q35_tag() -> *const c_char {
    // 정적 문자열 — 해제하지 않는다
    static TAG: OnceLock<CString> = OnceLock::new();
    TAG.get_or_init(|| CString::new(RUNTIME_TAG).unwrap())
        .as_ptr()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn turns_are_parsed_in_order() {
        let t = parse_turns(
            r#"[{"role":"system","text":"짧게 답한다"},{"role":"user","text":"안녕"},{"role":"assistant","text":"네"},{"role":"user","text":"또"}]"#,
        )
        .unwrap();
        assert_eq!(t.len(), 4);
        assert!(matches!(t[0].role, TextMessageRole::System));
        assert!(matches!(t[1].role, TextMessageRole::User));
        assert!(matches!(t[2].role, TextMessageRole::Assistant));
        assert_eq!(t[3].text, "또");
    }

    #[test]
    fn empty_turns_are_rejected() {
        assert!(parse_turns("[]").is_err());
        assert!(parse_turns("not json").is_err());
        // 빈 사용자 마디는 버린다 (그러면 남는 것이 없다)
        assert!(parse_turns(r#"[{"role":"user","text":""}]"#).is_err());
    }

    #[test]
    fn unknown_role_defaults_to_user() {
        let t = parse_turns(r#"[{"role":"weird","text":"x"}]"#).unwrap();
        assert!(matches!(t[0].role, TextMessageRole::User));
    }

    #[test]
    fn status_json_has_phase() {
        let s = status_json();
        assert!(s.contains("\"phase\""), "{s}");
        assert!(s.contains("\"steps\":7"), "{s}");
    }

    #[test]
    fn step_names_cover_all_steps() {
        assert_eq!(step_names().len(), LOAD_STEPS as usize);
        assert_eq!(step_names()[5], "builder");
    }
}
