//! Qwen 3.5-4B 안드로이드 앱의 **순수 Rust 두뇌**.
//!
//! 외부 크레이트를 하나도 쓰지 않는다(사용자 규칙: 모든 프로그램은 순수 Rust).
//! 여기 있는 것은 세 가지뿐이고, 셋 다 폰에서 앱이 **왜 죽었는지**를 남기기 위한 것이다.
//!
//! * [`trace`] — 단계마다 디스크에 먼저 적고 `flush` + `sync_all` 하는 추적 로그.
//!   안드로이드의 `lmkd`(메모리 감시)는 프로세스를 예고 없이 SIGKILL 하므로,
//!   메모리에 들고 있던 로그는 함께 사라진다. 디스크에 적어 둔 것만 다음 실행에서 읽힌다.
//! * [`mem`] — `/proc/meminfo`(`MemAvailable`)와 `/proc/self/status`(`VmRSS`/`VmSize`) 해석.
//!   OOM 으로 죽었는지, 죽기 직전 얼마나 남았는지 로그만 보고 가릴 수 있게 한다.
//! * [`gguf`] — 모델 파일 머리말(`GGUF` magic · version) 검사. 3.4GB 를 올리기 전에
//!   "이 파일이 정말 GGUF 인가"를 0.1초에 확인한다(잘못된 파일로 30분을 태우지 않는다).
//!
//! 이 크레이트는 화면(JNI)과 무관하므로 컴퓨터에서 `cargo test` 로 그대로 시험된다.

pub mod gguf;
pub mod mem;
pub mod trace;

/// 사람이 읽는 크기 표기 — `2.74GB`, `720.4MB`, `912B`.
///
/// 1000 기준이다. 폰의 파일 관리자(문서 UI)가 2_740_937_888 바이트를
/// "2.74 GB" 로 보여 주므로, 로그도 같은 숫자로 적어야 눈으로 맞춰 볼 수 있다.
pub fn bytes_human(n: u64) -> String {
    const KB: f64 = 1000.0;
    const MB: f64 = KB * 1000.0;
    const GB: f64 = MB * 1000.0;
    let f = n as f64;
    if f >= GB {
        format!("{:.2}GB", f / GB)
    } else if f >= MB {
        format!("{:.1}MB", f / MB)
    } else if f >= KB {
        format!("{:.1}KB", f / KB)
    } else {
        format!("{n}B")
    }
}

/// kB 단위 값을 MB 로 — `/proc` 는 늘 kB 로 준다.
pub fn kb_to_mb(kb: u64) -> u64 {
    kb / 1024
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bytes_are_human_readable() {
        assert_eq!(bytes_human(912), "912B");
        assert_eq!(bytes_human(640 * 1000), "640.0KB");
        // 사용자가 폰에서 보는 값 그대로
        assert_eq!(bytes_human(2_740_937_888), "2.74GB");
        assert_eq!(bytes_human(720_371_584), "720.4MB");
        assert_eq!(bytes_human(3_461_309_472), "3.46GB");
    }

    #[test]
    fn kb_to_mb_rounds_down() {
        assert_eq!(kb_to_mb(0), 0);
        assert_eq!(kb_to_mb(2047), 1);
        assert_eq!(kb_to_mb(3_145_728), 3072);
    }
}
