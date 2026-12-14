//! 추적 로그 — **프로세스가 강제 종료되어도 살아남는** 한 줄씩의 기록.
//!
//! 안드로이드가 메모리 때문에 앱을 죽이는 방식(`lmkd` → `SIGKILL`)에는 예외도,
//! `onDestroy` 도, Kotlin 쪽 콜백도 없다. 남는 것은 **이미 디스크에 내려간 것**뿐이다.
//! 그래서 이 모듈은 한 줄을 쓸 때마다 다음을 지킨다.
//!
//! 1. `append` 로 연다 — 여러 스레드가 동시에 써도 앞의 내용을 덮지 않는다.
//! 2. `write_all` → `flush` → **`sync_all`** — 페이지 캐시에만 두지 않고 커널·장치까지 내린다.
//!    (`flush` 만으로는 `SIGKILL` 뒤에도 남지만, 폰이 같이 죽는 경우까지 막으려면 `sync_all`)
//! 3. 한 줄에 **절대 시각 + 실행 시작부터의 경과**를 함께 적는다 — Kotlin 이 쓴 줄과
//!    Rust 가 쓴 줄을 시간 순으로 맞춰 읽을 수 있다.
//!
//! 형식(사람이 읽고, 앱이 그대로 잘라 쓴다):
//!
//! ```text
//! === qwen35 run 2026-12-15 03:41:02.113Z (epoch 1797…) ===
//! [RS] 03:41:02.113 +00.001 step 1/6 prepare_env (HOME=… HF_HOME=…)
//! [KT] 03:41:02.400 +00.288 load 요청 · ctx 2048 · maxEdge 768
//! [RS] 03:41:09.881 +07.769 panic: … (src/lib.rs:123)
//! [RS] 03:41:09.882 +07.770 end load FAIL · …
//! ```

use std::fs::OpenOptions;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

/// Rust 쪽 줄에 붙는 이름. Kotlin 은 `[KT]` 를 쓴다.
pub const SIDE_RS: &str = "RS";

/// 지금 시각(epoch 밀리초).
pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// `HH:MM:SS.mmm` (UTC) — chrono 없이. 사람이 읽고 기기끼리 맞추기만 하면 된다.
pub fn fmt_clock(ms: u64) -> String {
    let secs = ms / 1000;
    let sod = secs % 86_400;
    format!(
        "{:02}:{:02}:{:02}.{:03}Z",
        sod / 3600,
        (sod / 60) % 60,
        sod % 60,
        ms % 1000
    )
}

/// `+07.769` — 실행 시작으로부터 흐른 시간. 두 쪽(Rust/Kotlin) 로그를 겹쳐 보는 기준.
pub fn fmt_elapsed(start_ms: u64, now: u64) -> String {
    let d = now.saturating_sub(start_ms);
    format!("+{:02}.{:03}", d / 1000, d % 1000)
}

/// 한 실행의 로그 파일. 여러 스레드가 함께 쓴다.
pub struct Tracer {
    path: PathBuf,
    start_ms: u64,
    /// 줄 하나를 통째로 쓰기 위한 잠금(다른 스레드와 줄이 섞이지 않게)
    lock: Mutex<()>,
}

impl Tracer {
    /// 로그 파일을 연다(없으면 만든다). 부모 폴더도 만든다.
    /// 첫 줄에 실행 머리말을 적는다.
    pub fn create(path: impl AsRef<Path>) -> std::io::Result<Tracer> {
        let path = path.as_ref().to_path_buf();
        if let Some(dir) = path.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        let start_ms = now_ms();
        let t = Tracer {
            path,
            start_ms,
            lock: Mutex::new(()),
        };
        t.raw(&format!(
            "=== qwen35 run {} (epoch {}) ===",
            fmt_clock(start_ms),
            start_ms / 1000
        ));
        Ok(t)
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn start_ms(&self) -> u64 {
        self.start_ms
    }

    /// 지금까지 흐른 시간 표기(`+07.769`).
    pub fn elapsed(&self) -> String {
        fmt_elapsed(self.start_ms, now_ms())
    }

    /// 로그 한 줄. 반환값은 "정말 디스크까지 갔는가"(실패해도 앱은 계속 간다).
    pub fn line(&self, side: &str, msg: &str) -> bool {
        let now = now_ms();
        self.raw(&format!(
            "[{side}] {} {} {}",
            fmt_clock(now),
            fmt_elapsed(self.start_ms, now),
            // 줄바꿈이 들어오면 로그 한 줄이 깨진다 — 공백으로 눕힌다
            msg.replace('\n', " ⏎ ")
        ))
    }

    /// Rust 쪽 한 줄.
    pub fn rs(&self, msg: &str) -> bool {
        self.line(SIDE_RS, msg)
    }

    /// `step 3/6 builder_start (…)` — 단계 이름과 곁정보.
    pub fn step(&self, n: u32, total: u32, name: &str, detail: &str) -> bool {
        let d = if detail.is_empty() {
            String::new()
        } else {
            format!(" ({detail})")
        };
        self.rs(&format!("step {n}/{total} {name}{d}"))
    }

    /// 어떤 일의 시작 — 그 뒤에 `end` 가 없으면 그 일은 도중에 죽은 것이다.
    pub fn begin(&self, op: &str, detail: &str) -> bool {
        let d = if detail.is_empty() {
            String::new()
        } else {
            format!(" — {detail}")
        };
        self.rs(&format!("begin {op}{d}"))
    }

    /// 어떤 일의 끝. `ok` 면 `end <op> ok`, 아니면 `end <op> FAIL · 까닭`.
    pub fn end(&self, op: &str, ok: bool, detail: &str) -> bool {
        if ok {
            let d = if detail.is_empty() {
                String::new()
            } else {
                format!(" · {detail}")
            };
            self.rs(&format!("end {op} ok{d}"))
        } else {
            self.rs(&format!("end {op} FAIL · {detail}"))
        }
    }

    /// 잠금 안에서 그대로 한 줄 쓴다(시각 표기 없이).
    fn raw(&self, line: &str) -> bool {
        let _guard = match self.lock.lock() {
            Ok(g) => g,
            // 다른 스레드가 panic 으로 잠금을 오염시켰어도 계속 쓴다 — 로그가 목적이다
            Err(p) => p.into_inner(),
        };
        let Ok(mut f) = OpenOptions::new()
            .create(true)
            .append(true)
            .open(&self.path)
        else {
            return false;
        };
        if f.write_all(format!("{line}\n").as_bytes()).is_err() {
            return false;
        }
        if f.flush().is_err() {
            return false;
        }
        // 여기까지가 "프로세스가 죽어도 남는" 지점이다
        f.sync_all().is_ok()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp(name: &str) -> PathBuf {
        let mut p = std::env::temp_dir();
        p.push(format!(
            "q35-trace-{}-{}-{}",
            name,
            std::process::id(),
            now_ms()
        ));
        p.push("run.log");
        p
    }

    #[test]
    fn clock_and_elapsed_format() {
        assert_eq!(fmt_clock(0), "00:00:00.000Z");
        assert_eq!(fmt_clock(3_723_456), "01:02:03.456Z");
        assert_eq!(fmt_elapsed(1_000, 8_769), "+07.769");
        assert_eq!(fmt_elapsed(1_000, 1_000), "+00.000");
        // 시계가 뒤로 가도 음수가 되지 않는다
        assert_eq!(fmt_elapsed(1_000, 900), "+00.000");
    }

    #[test]
    fn lines_are_appended_with_side_and_time() {
        let path = temp("append");
        let t = Tracer::create(&path).unwrap();
        assert!(t.rs("hello"));
        assert!(t.line("KT", "from kotlin"));
        let text = std::fs::read_to_string(&path).unwrap();
        assert!(text.contains("=== qwen35 run "), "머리말이 없다: {text}");
        assert!(text.contains("[RS] "), "Rust 줄이 없다: {text}");
        assert!(text.contains("hello"));
        assert!(text.contains("[KT] "), "Kotlin 줄이 없다: {text}");
        assert!(text.contains("from kotlin"));
        let _ = std::fs::remove_dir_all(path.parent().unwrap());
    }

    #[test]
    fn existing_log_is_not_truncated() {
        // 앱이 여러 번 열어도 앞의 기록(지난 실행)을 지우지 않는다
        let path = temp("append2");
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        {
            let mut f = std::fs::File::create(&path).unwrap();
            f.write_all(b"old run\n").unwrap();
        }
        let t = Tracer::create(&path).unwrap();
        t.rs("new run");
        let text = std::fs::read_to_string(&path).unwrap();
        assert!(text.starts_with("old run\n"), "앞 기록이 지워졌다: {text}");
        assert!(text.contains("new run"));
        let _ = std::fs::remove_dir_all(path.parent().unwrap());
    }

    #[test]
    fn step_begin_end_shape() {
        let path = temp("steps");
        let t = Tracer::create(&path).unwrap();
        t.begin("load", "ctx 2048");
        t.step(3, 6, "builder_start", "Q4_K_M · cpu");
        t.end("load", false, "OOM");
        let text = std::fs::read_to_string(&path).unwrap();
        assert!(text.contains("begin load — ctx 2048"));
        assert!(text.contains("step 3/6 builder_start (Q4_K_M · cpu)"));
        assert!(text.contains("end load FAIL · OOM"));
        let _ = std::fs::remove_dir_all(path.parent().unwrap());
    }

    #[test]
    fn newlines_are_flattened() {
        let path = temp("nl");
        let t = Tracer::create(&path).unwrap();
        t.rs("two\nlines");
        let text = std::fs::read_to_string(&path).unwrap();
        // 머리말 1줄 + 내용 1줄
        assert_eq!(text.lines().count(), 2, "{text}");
        assert!(text.contains("two ⏎ lines"));
        let _ = std::fs::remove_dir_all(path.parent().unwrap());
    }
}
