//! GGUF 머리말 검사 — 3.4GB 를 올리기 전 0.1초 확인.
//!
//! GGUF 파일은 이렇게 시작한다(`llama.cpp` 의 `gguf.cpp` 와 같은 배치).
//!
//! ```text
//! offset 0   magic   "GGUF"   (4바이트)
//! offset 4   version u32 LE   (지금은 3)
//! offset 8   tensor_count u64 LE
//! offset 16  metadata_kv_count u64 LE
//! ```
//!
//! 폰에서 이것을 보는 이유: 사용자가 SAF 로 고른 파일이 **다른 파일**(예: 아직 받다 만
//! `.gguf.part`, 또는 이름만 같은 압축 파일)일 수 있다. 그대로 올리면 mistral.rs 가
//! 3.4GB 를 다 읽은 뒤에야 오류를 내고, 폰에서는 그것이 곧 OOM 이다.
//! 여기서 먼저 막고 **로그에 이유를 남긴다**.

use std::io::Read;
use std::path::Path;

/// GGUF 매직.
pub const MAGIC: &[u8; 4] = b"GGUF";

/// 머리말을 읽는 데 필요한 최소 바이트.
pub const HEAD_LEN: usize = 24;

/// 머리말에서 뽑은 값.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Head {
    pub version: u32,
    pub tensors: u64,
    pub kvs: u64,
}

impl Head {
    /// 로그에 그대로 쓰는 한 마디 — `GGUF v3 · 텐서 1234 · 메타 40`.
    pub fn summary(&self) -> String {
        format!(
            "GGUF v{} · 텐서 {} · 메타 {}",
            self.version, self.tensors, self.kvs
        )
    }
}

fn u32_le(b: &[u8]) -> u32 {
    u32::from_le_bytes([b[0], b[1], b[2], b[3]])
}

fn u64_le(b: &[u8]) -> u64 {
    u64::from_le_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]])
}

/// 바이트에서 머리말을 해석한다.
pub fn parse_head(b: &[u8]) -> Result<Head, String> {
    if b.len() < HEAD_LEN {
        return Err(format!(
            "파일이 너무 짧습니다({}바이트 < {HEAD_LEN}) — 아직 다 받지 못한 파일일 수 있습니다",
            b.len()
        ));
    }
    if &b[0..4] != MAGIC {
        let shown: String = b[0..4]
            .iter()
            .map(|c| {
                if c.is_ascii_graphic() {
                    (*c as char).to_string()
                } else {
                    format!("\\x{c:02x}")
                }
            })
            .collect();
        return Err(format!(
            "GGUF 파일이 아닙니다(머리말 {shown}) — 모델 파일인지 확인해 주세요"
        ));
    }
    let version = u32_le(&b[4..8]);
    if !(1..=3).contains(&version) {
        return Err(format!(
            "지원하지 않는 GGUF 버전 {version} (1~3만 읽습니다)"
        ));
    }
    let tensors = u64_le(&b[8..16]);
    let kvs = u64_le(&b[16..24]);
    // 텐서가 하나도 없는 파일은 모델이 아니다(잘린 파일·빈 파일)
    if tensors == 0 {
        return Err("텐서가 0개입니다 — 모델 파일이 아니거나 손상되었습니다".to_string());
    }
    Ok(Head {
        version,
        tensors,
        kvs,
    })
}

/// 파일 앞부분만 읽어 머리말을 확인한다(3.4GB 를 읽지 않는다).
pub fn read_head(path: impl AsRef<Path>) -> Result<Head, String> {
    let path = path.as_ref();
    let mut f = std::fs::File::open(path)
        .map_err(|e| format!("파일을 열지 못했습니다({}): {e}", path.display()))?;
    let mut buf = [0u8; HEAD_LEN];
    f.read_exact(&mut buf)
        .map_err(|e| format!("머리말을 읽지 못했습니다({}): {e}", path.display()))?;
    parse_head(&buf)
}

/// 파일 이름이 비전 타워(mmproj)인가 — 사용자가 두 파일을 골랐을 때 짝을 짓는 데 쓴다.
pub fn is_mmproj(name: &str) -> bool {
    let n = name.to_ascii_lowercase();
    n.contains("mmproj")
}

/// 파일 이름이 본체 모델인가(이름만 보고 가르는 1차 기준).
pub fn is_model(name: &str) -> bool {
    let n = name.to_ascii_lowercase();
    n.ends_with(".gguf") && !n.contains("mmproj")
}

/// 사용자가 고른 두 파일(이름, 바이트)을 `(model, mmproj)` 로 짝짓는다.
///
/// 이름이 분명하면 이름으로, 이름이 애매하면 **큰 쪽이 본체**다
/// (Qwen3.5-4B 는 본체 2.74GB · mmproj 720MB 라 크기 차이가 확실하다).
pub fn pair_files(mut files: Vec<(String, u64)>) -> Result<((String, u64), (String, u64)), String> {
    if files.len() != 2 {
        return Err(format!(
            "모델 파일과 mmproj 파일 두 개를 골라 주세요(지금 {}개)",
            files.len()
        ));
    }
    let mm_idx = files.iter().position(|(n, _)| is_mmproj(n));
    let model_idx = files.iter().position(|(n, _)| is_model(n));
    let (m, p) = match (model_idx, mm_idx) {
        (Some(m), Some(p)) if m != p => (m, p),
        _ => {
            // 이름으로 못 가르면 크기로 — 큰 쪽이 본체
            if files[0].1 >= files[1].1 {
                (0, 1)
            } else {
                (1, 0)
            }
        }
    };
    let model = files.remove(m);
    // 앞에서 하나를 뺐으므로 mmproj 의 자리가 당겨진다
    let p = if p > m { p - 1 } else { p };
    let mmproj = files.remove(p);
    Ok((model, mmproj))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn head_bytes(version: u32, tensors: u64, kvs: u64) -> Vec<u8> {
        let mut v = Vec::new();
        v.extend_from_slice(MAGIC);
        v.extend_from_slice(&version.to_le_bytes());
        v.extend_from_slice(&tensors.to_le_bytes());
        v.extend_from_slice(&kvs.to_le_bytes());
        v
    }

    #[test]
    fn good_header_is_read() {
        let h = parse_head(&head_bytes(3, 1234, 40)).unwrap();
        assert_eq!(h.version, 3);
        assert_eq!(h.tensors, 1234);
        assert_eq!(h.kvs, 40);
        assert_eq!(h.summary(), "GGUF v3 · 텐서 1234 · 메타 40");
    }

    #[test]
    fn short_file_is_rejected() {
        let err = parse_head(&head_bytes(3, 1, 1)[..10]).unwrap_err();
        assert!(err.contains("너무 짧습니다"), "{err}");
    }

    #[test]
    fn wrong_magic_is_rejected_with_what_it_found() {
        let mut b = head_bytes(3, 1, 1);
        b[0..4].copy_from_slice(b"PK\x03\x04");
        let err = parse_head(&b).unwrap_err();
        assert!(err.contains("GGUF 파일이 아닙니다"), "{err}");
        assert!(err.contains("PK"), "무엇인지 알려 줘야 한다: {err}");
    }

    #[test]
    fn future_version_is_rejected() {
        let err = parse_head(&head_bytes(4, 1, 1)).unwrap_err();
        assert!(err.contains("버전 4"), "{err}");
    }

    #[test]
    fn empty_model_is_rejected() {
        let err = parse_head(&head_bytes(3, 0, 0)).unwrap_err();
        assert!(err.contains("텐서가 0개"), "{err}");
    }

    #[test]
    fn names_are_classified() {
        assert!(is_mmproj("mmproj-F16.gguf"));
        assert!(is_mmproj("MMPROJ.gguf"));
        assert!(!is_mmproj("Qwen3.5-4B-Q4_K_M.gguf"));
        assert!(is_model("Qwen3.5-4B-Q4_K_M.gguf"));
        assert!(!is_model("mmproj-F16.gguf"));
        assert!(!is_model("notes.txt"));
    }

    #[test]
    fn pair_by_name() {
        let files = vec![
            ("mmproj-F16.gguf".to_string(), 720_371_584),
            ("Qwen3.5-4B-Q4_K_M.gguf".to_string(), 2_740_937_888),
        ];
        let ((m, _), (p, _)) = pair_files(files).unwrap();
        assert_eq!(m, "Qwen3.5-4B-Q4_K_M.gguf");
        assert_eq!(p, "mmproj-F16.gguf");
    }

    #[test]
    fn pair_by_name_reversed_order() {
        let files = vec![
            ("Qwen3.5-4B-Q4_K_M.gguf".to_string(), 2_740_937_888),
            ("mmproj-F16.gguf".to_string(), 720_371_584),
        ];
        let ((m, _), (p, _)) = pair_files(files).unwrap();
        assert_eq!(m, "Qwen3.5-4B-Q4_K_M.gguf");
        assert_eq!(p, "mmproj-F16.gguf");
    }

    #[test]
    fn pair_by_size_when_names_are_unclear() {
        let files = vec![
            ("a.gguf".to_string(), 720_371_584),
            ("b.gguf".to_string(), 2_740_937_888),
        ];
        let ((m, _), (p, _)) = pair_files(files).unwrap();
        assert_eq!(m, "b.gguf");
        assert_eq!(p, "a.gguf");
    }

    #[test]
    fn pair_needs_exactly_two() {
        assert!(pair_files(vec![("a.gguf".to_string(), 1)]).is_err());
        assert!(pair_files(vec![]).is_err());
    }
}
