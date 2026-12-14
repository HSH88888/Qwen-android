# 로그 읽는 법

이 앱의 `[로그 내보내기]` 가 만드는 `qwen35-log-*.txt` 한 장이면, 앱이 왜 그렇게
동작했는지 알 수 있게 만드는 것이 목표입니다.

## 파일 안의 네 칸

1. **이번 실행 로그** — `qwen35_run.log`
2. **직전 실행 로그** — `qwen35_run_prev.log` (앱이 뜰 때 이전 파일을 옮겨 둔 것)
3. **Android logcat** — `logcat -d` (Android 12 부터는 앱 자기 로그만 보입니다)
4. **읽는 법** — 이 문서의 요약

## 한 줄의 생김새

```text
[RS] 03:41:02.310 +00.210 step 1/7 config — ctx 2048 · maxEdge 768 · cpu
 │    │            │       └ 단계 번호/전체 · 이름 · 곁정보
 │    │            └ 실행 시작으로부터 흐른 시간(초.밀리초)
 │    └ 절대 시각(UTC)
 └ [RS] Rust 런타임  ·  [KT] 앱(Kotlin)
```

## 단계(올리기)

| 번호 | 이름 | 그 단계에서 죽으면 의심할 것 |
|---|---|---|
| 1/7 | `config` | 잘못된 설정값(문맥·해상도) |
| 2/7 | `files` | 파일이 없거나 GGUF 가 아님(잘린 파일·다른 파일) |
| 3/7 | `env` | `HOME`/`HF_HOME`/`TMPDIR` 쓰기 권한 |
| 4/7 | `tls` | 인증서 검증 초기화(네트워크 곁파일 요청 시 panic) |
| 5/7 | `runtime` | 스레드/스택 생성 실패 |
| 6/7 | `builder` | **가장 흔한 자리** — 모델을 읽으며 메모리 부족(OOM) |
| 7/7 | `ready` | (여기까지 오면 성공) |

`step 6/7 builder` 에서 끊기고 직전 줄의 `MemAvailable` 이 작다면, 그 폰에서 3GB 안팎을
비울 수 없다는 뜻입니다. `설정` 에서 `MAX_CONTEXT` 를 1024 로 낮추면 KV 캐시가 절반이 됩니다.

## 끝나지 않은 일 = 크래시

로그에 `begin load` 가 있는데 `end load` 가 없으면, 그 실행은 도중에 강제 종료됐습니다.
앱은 이 규칙 하나로 직전 실행을 판정합니다(`RunLog.parse`).
"정상 종료했는가"로 판정하지 않는 이유: 사용자가 홈으로 보내면 `onDestroy` 없이
프로세스가 정리될 수 있어 거짓 경보가 잦습니다.

## 메모리 줄

```text
[RS] 03:41:03.004 +00.904 mem at step 2 · MemAvailable 2818MB / 11344MB · MemFree 120MB · VmRSS 210MB · VmSize 4.50GB · 최대 250MB · 스레드 31
```

- `MemAvailable` — 폰 전체에서 **지금 새로 쓸 수 있는** 메모리
- `VmRSS` — 이 앱이 실제로 차지한 메모리(단계마다 늘어나는 폭이 곧 그 단계의 소비)
- `스레드` — 올리기 스레드와 tokio 워커가 살아 있는지

## 자주 보는 문장

| 문장 | 뜻 |
|---|---|
| `RING_CONFIG must be set: NotPresent` | 빌드에 `ring` 기능이 섞였다 — `docs/build-4b.md` 표를 볼 것 |
| `Expect rustls-platform-verifier to be initialized` | `initContext` 를 부르기 전에 네트워크 요청이 나갔다 |
| `mmproj: 이 파일은 스트림(pipe:…)입니다` | 클라우드 문서다 — 앱 저장소로 복사해서 쓰면 된다 |
| `end stage FAIL · … GGUF 파일이 아닙니다` | 고른 파일이 모델이 아니다(받다 만 파일 등) |
| `모델이 아직 준비되지 않았습니다` | `[모델 올리기]` 를 아직 안 눌렀다 |
