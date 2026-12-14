//! 폰의 메모리 형편 — 로그에 남겨 **OOM 으로 죽었는지** 나중에 가릴 수 있게.
//!
//! 두 파일만 읽는다(권한이 필요 없다. 자기 프로세스에 대해서는 늘 열려 있다).
//!
//! * `/proc/meminfo` → `MemTotal` · `MemFree` · `MemAvailable` (kB)
//!   `MemAvailable` 이 폰 전체에서 **지금 새로 쓸 수 있는** 양이다. 4B 모델은 KV 캐시까지
//!   합쳐 3GB 안팎을 요구하므로, 이 값이 그보다 작으면 올리기 전에 알려 줘야 한다.
//! * `/proc/self/status` → `VmSize`(가상) · `VmRSS`(실제 상주) · `VmHWM`(최대) · `Threads`
//!   `VmRSS` 가 단계마다 얼마씩 늘어나는지가 곧 "어디서 메모리를 먹었는지"다.

/// `/proc/meminfo` 에서 읽는 값(kB).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct MemInfo {
    pub total_kb: u64,
    pub free_kb: u64,
    pub available_kb: u64,
}

/// `/proc/self/status` 에서 읽는 값(kB, 스레드 수).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct SelfStatus {
    pub vm_size_kb: u64,
    pub vm_rss_kb: u64,
    pub vm_hwm_kb: u64,
    pub threads: u32,
}

/// `MemTotal:       11617236 kB` 같은 줄에서 숫자만 뽑는다.
fn field_kb(line: &str) -> Option<u64> {
    line.split_whitespace()
        .nth(1)?
        .parse::<u64>()
        .ok()
}

impl MemInfo {
    /// `/proc/meminfo` 본문을 해석한다. 세 값 중 하나라도 없으면 `None`.
    pub fn parse(text: &str) -> Option<MemInfo> {
        let mut m = MemInfo::default();
        let (mut t, mut f, mut a) = (false, false, false);
        for line in text.lines() {
            if line.starts_with("MemTotal:") {
                m.total_kb = field_kb(line)?;
                t = true;
            } else if line.starts_with("MemFree:") {
                m.free_kb = field_kb(line)?;
                f = true;
            } else if line.starts_with("MemAvailable:") {
                m.available_kb = field_kb(line)?;
                a = true;
            }
        }
        if t && f && a {
            Some(m)
        } else {
            None
        }
    }

    /// 폰 전체 기준 한 마디 — `MemAvailable 3120MB / 11600MB · MemFree 120MB`.
    pub fn summary(&self) -> String {
        format!(
            "MemAvailable {}MB / {}MB · MemFree {}MB",
            crate::kb_to_mb(self.available_kb),
            crate::kb_to_mb(self.total_kb),
            crate::kb_to_mb(self.free_kb)
        )
    }
}

impl SelfStatus {
    /// `/proc/self/status` 본문을 해석한다. 최소한 `VmRSS` 는 있어야 `Some`.
    pub fn parse(text: &str) -> Option<SelfStatus> {
        let mut s = SelfStatus::default();
        let mut rss = false;
        for line in text.lines() {
            if let Some(rest) = line.strip_prefix("VmSize:") {
                s.vm_size_kb = field_kb(&format!("VmSize:{rest}")).unwrap_or(0);
            } else if let Some(rest) = line.strip_prefix("VmRSS:") {
                s.vm_rss_kb = field_kb(&format!("VmRSS:{rest}"))?;
                rss = true;
            } else if let Some(rest) = line.strip_prefix("VmHWM:") {
                s.vm_hwm_kb = field_kb(&format!("VmHWM:{rest}")).unwrap_or(0);
            } else if let Some(rest) = line.strip_prefix("Threads:") {
                s.threads = rest
                    .split_whitespace()
                    .next()
                    .and_then(|v| v.parse().ok())
                    .unwrap_or(0);
            }
        }
        if rss {
            Some(s)
        } else {
            None
        }
    }

    /// 이 프로세스 기준 한 마디 — `VmRSS 210MB · VmSize 4.20GB · 최대 250MB · 스레드 34`.
    pub fn summary(&self) -> String {
        format!(
            "VmRSS {}MB · VmSize {} · 최대 {}MB · 스레드 {}",
            crate::kb_to_mb(self.vm_rss_kb),
            crate::bytes_human(self.vm_size_kb * 1024),
            crate::kb_to_mb(self.vm_hwm_kb),
            self.threads
        )
    }
}

/// 폰 전체 메모리(지금 못 읽으면 `None`).
pub fn meminfo() -> Option<MemInfo> {
    let text = std::fs::read_to_string("/proc/meminfo").ok()?;
    MemInfo::parse(&text)
}

/// 이 프로세스의 메모리(지금 못 읽으면 `None`).
pub fn self_status() -> Option<SelfStatus> {
    let text = std::fs::read_to_string("/proc/self/status").ok()?;
    SelfStatus::parse(&text)
}

/// 로그에 한 줄로 남길 메모리 형편 — `mem step 3 · MemAvailable … · VmRSS …`.
///
/// 둘 중 못 읽는 것이 있으면 읽은 것만 적는다(로그가 목적이므로 절대 실패하지 않는다).
pub fn snapshot(tag: &str) -> String {
    let phone = meminfo().map(|m| m.summary());
    let me = self_status().map(|s| s.summary());
    match (phone, me) {
        (Some(p), Some(s)) => format!("{tag} · {p} · {s}"),
        (Some(p), None) => format!("{tag} · {p}"),
        (None, Some(s)) => format!("{tag} · {s}"),
        (None, None) => format!("{tag} · 메모리 정보를 읽지 못했습니다"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const MEMINFO: &str = "\
MemTotal:       11617236 kB
MemFree:          120332 kB
MemAvailable:    3186472 kB
Buffers:           41204 kB
Cached:          2401836 kB
";

    const STATUS: &str = "\
Name:\tqwen35
VmPeak:\t 4401234 kB
VmSize:\t 4399210 kB
VmHWM:\t  256012 kB
VmRSS:\t  210344 kB
Threads:\t34
";

    #[test]
    fn meminfo_is_parsed() {
        let m = MemInfo::parse(MEMINFO).unwrap();
        assert_eq!(m.total_kb, 11_617_236);
        assert_eq!(m.free_kb, 120_332);
        assert_eq!(m.available_kb, 3_186_472);
        assert_eq!(
            m.summary(),
            "MemAvailable 3111MB / 11344MB · MemFree 117MB"
        );
    }

    #[test]
    fn meminfo_without_available_is_rejected() {
        let text = "MemTotal: 100 kB\nMemFree: 10 kB\n";
        assert!(MemInfo::parse(text).is_none());
    }

    #[test]
    fn self_status_is_parsed() {
        let s = SelfStatus::parse(STATUS).unwrap();
        assert_eq!(s.vm_rss_kb, 210_344);
        assert_eq!(s.vm_size_kb, 4_399_210);
        assert_eq!(s.vm_hwm_kb, 256_012);
        assert_eq!(s.threads, 34);
        assert_eq!(s.summary(), "VmRSS 205MB · VmSize 4.50GB · 최대 250MB · 스레드 34");
    }

    #[test]
    fn self_status_without_rss_is_rejected() {
        assert!(SelfStatus::parse("Name:\tqwen35\nThreads:\t9\n").is_none());
    }

    #[test]
    fn snapshot_never_fails() {
        // 이 컴퓨터에서도, 폰에서도 문장 하나는 나와야 한다
        let s = snapshot("mem test");
        assert!(s.starts_with("mem test · "), "{s}");
    }
}
