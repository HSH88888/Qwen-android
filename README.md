# Qwen 3.5-4B (안드로이드)

폰 안에서만 도는 **초단순 채팅 앱**입니다. Qwen 3.5-4B(Q4_K_M)를 CPU 로 올리고,
텍스트와 사진 한 장으로 묻고 답합니다. 그리고 — 이 앱의 진짜 목적 —
**모델을 올리다 앱이 강제 종료되면 어느 단계에서, 메모리가 얼마였는지 로그로 남깁니다.**

- 화면: `app/` (Kotlin · Jetpack Compose, 껍데기만)
- 두뇌: `core/` 순수 Rust (추적 로그 · 메모리 읽기 · GGUF 머리말 검사, 외부 크레이트 0개)
- 런타임: `vlm/` mistral.rs 기반 온디바이스 추론 (`libqwen35.so`, CPU · arm64)

## 왜 이 앱을 따로 만들었나

`Diagrams-rust-llm-picle` v2.1.4 에서 `4B로 읽기` 를 누르면 앱이 아무 문장도 없이
꺼졌습니다. 원인을 잡으려면 도면 분석 코드를 다 걷어내고 **모델을 올리는 일만 하는 앱**이
필요했습니다. 그래서 이 저장소는 채팅 한 화면과 로그 한 파일만 남겼습니다.

v2.1.4 에서 이미 고친 것들은 그대로 가져왔습니다.

| 문제 | 여기서의 처리 |
|---|---|
| `RING_CONFIG must be set: NotPresent` 패닉 | mistralrs features 에서 `ring`(분산 ring-allreduce) 제거 |
| `Expect rustls-platform-verifier to be initialized` 패닉 | 앱이 `initContext(Context)` 로 JNI 다리를 먼저 연다 |
| `panic = "abort"` 라 앱이 그냥 튕김 | `panic = "unwind"` + `catch_unwind` → 오류 코드 + 문장 |
| 안드로이드에 `HOME` 이 없어 `No home directory.` | 모델 폴더를 `HOME`·`HF_HOME`·`TMPDIR` 로 |
| 스택 1MB 에서 SIGSEGV | 모델 올리기·질문을 8MB 스택 전용 스레드에서 |
| 메모리 부족(OOM) | `largeHeap`, `MAX_CONTEXT` 2048, `MAX_EDGE` 768, `max_num_seqs 1` |

## 쓰는 법

1. **모델 파일 두 개를 폰에 둡니다**(이미 받아 두었다면 그대로).
   `Qwen3.5-4B-Q4_K_M.gguf` (2.74GB) · `mmproj-F16.gguf` (720MB)
   — 공개 배포: `unsloth/Qwen3.5-4B-GGUF`
2. 앱에서 **[모델] → 파일 두 개 고르기** — 순서는 상관없습니다(이름·크기로 짝을 짓습니다).
   앱은 3.4GB 를 **복사하지 않습니다.** SAF 서술자(`/proc/self/fd/N`)로 바로 읽고,
   앱 저장소에는 이름만 맞춘 심볼릭 링크를 겁니다.
3. **[모델 올리기]** — 상단 배지가 `올리는 중 → 준비됨` 으로 바뀝니다.
4. 질문을 적고 **[보내기]**. 사진을 붙이려면 **[사진]**.
5. 문제가 생기면 **[로그 내보내기]** — `Download/qwen35-log-*.txt` 로 저장되고
   공유 시트가 떠서 바로 보낼 수 있습니다.

> 클라우드 문서(스트림)처럼 서술자로 읽을 수 없는 파일은 **[모델] → 앱 저장소로 복사**로
> 한 번만 복사해 쓰면 됩니다(빈 자리 3.4GB 필요).

## 크래시를 어떻게 잡나

안드로이드는 메모리가 모자라면 `lmkd` 가 프로세스를 `SIGKILL` 합니다. 그때는 예외도,
`onDestroy` 도, 마지막 logcat 줄도 남지 않습니다. 그래서 **한 줄마다 디스크까지 내립니다**
(`write` → `flush` → `sync_all`).

```text
=== qwen35 app start 03:41:02.100Z (epoch 1797252062) ===
[KT] 03:41:02.100 +00.000 앱 시작 · 1.0.0 (code 1) · samsung SM-S918N
[RS] 03:41:02.200 +00.100 begin load — /data/.../stage · ctx 2048 · maxEdge 768 · cpu
[RS] 03:41:02.310 +00.210 step 1/7 config — ctx 2048 · maxEdge 768 · cpu
[RS] 03:41:03.002 +00.902 step 2/7 files — 합계 3.46GB
[RS] 03:41:03.004 +00.904 mem at step 2 · MemAvailable 2818MB / 11344MB · VmRSS 210MB · 스레드 31
[RS] 03:41:03.400 +01.300 step 6/7 builder — mistral.rs 모델 올리기 시작(가장 오래 걸림)
[KT] 03:41:38.900 +36.800 heartbeat · 6/7 builder … · MemAvailable 640MB / 11344MB · VmRSS 2903MB
                                    ← 여기서 로그가 끊기면 그 단계에서 강제 종료된 것
```

- `[RS]` Rust 런타임, `[KT]` 앱(Kotlin). 두 쪽이 **같은 파일**에 시간 순으로 남깁니다.
- `+07.769` 는 실행 시작으로부터 흐른 시간입니다.
- 마지막 줄이 `step n/7 …` 인 채로 끝나면 → 그 단계에서 프로세스가 죽었습니다.
- `MemAvailable` 이 줄어드는 속도가 그 단계가 먹은 메모리입니다.

앱을 다시 켜면 직전 로그(`qwen35_run_prev.log`)에서 **끝나지 않은 일**을 찾아
상단에 `직전 크래시 감지됨 · step 6/7 builder` 를 띄웁니다.
"정상 종료했는가"로 판정하지 않는 이유: 홈으로 보내면 `onDestroy` 없이도 프로세스가
정리되어 거짓 경보가 잦기 때문입니다.

## 빌드

```bash
# 순수 Rust 코어 시험(외부 크레이트 0개 — 컴퓨터에서 바로)
cargo test -p qwen35-core

# 폰용 런타임 .so (mistral.rs — 메모리 8GB+ 필요, 30~60분)
sh vlm/build-android.sh

# APK
./gradlew :app:assembleRelease
```

`.github/workflows/build-apk.yml` 이 push 때마다 위를 전부 돌리고
서명된 APK 를 Release 에 올립니다. (개발 컨테이너는 프로세스당 2GiB 제한이라
mistralrs 컴파일이 불가능해서 런타임 .so 는 Actions 에서만 만듭니다.)

### 자동 빌드 켜기 (한 번만, 웹에서 3번 누르기)

이 저장소에 처음 올릴 때는 자동 푸시 토큰에 `workflows` 권한이 없어 워크플로 파일을
`docs/build-apk.yml` 로 두었습니다. 아래처럼 한 번만 옮겨 주면 그때부터 자동으로 돕니다.

1. GitHub 저장소 → **Actions** → *set up a workflow yourself*
2. 파일 이름을 `build-apk.yml` 로 하고, `docs/build-apk.yml` 내용을 그대로 붙여 넣기
3. **Commit changes** — 이 순간부터 push 마다 APK 가 Release 에 올라갑니다

(저장소 Settings → Secrets → Actions 에 `KEYSTORE_BASE64` 를 넣어 두면 서명키가
영구히 고정됩니다. 없으면 Actions 캐시에 만든 키를 쓰고, 캐시가 비면 새로 만듭니다.)

## 남은 한계

- 실기기 시험 기록은 `docs/test-log.md` 에 남깁니다. 4B 로드 성공/실패는 그 문서를 보세요.
- 사진은 긴 변 768px 로 줄여서 봅니다 — 작은 글씨 판독에는 약합니다.
- 문맥 2048 토큰을 넘는 대화는 **오래된 마디부터 버립니다**(앱이 자동으로).
- 클라우드 문서 제공자의 스트림 파일은 복사가 필요합니다.
- Android 12 부터 앱은 자기 로그만 볼 수 있습니다 — `logcat` 항목은 앱 범위입니다.
