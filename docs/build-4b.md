# 4B 런타임(`libqwen35.so`) 빌드

## 무엇을 만드나

`vlm/` 크레이트(mistral.rs · Qwen3.5-4B · CPU)를 `aarch64-linux-android` 로 빌드해
`staticlib`(`libqwen35_vlm.a`)을 만들고, `vlm/jni_shim.c`(JNI 다리)와 함께 링크해
`app/src/main/jniLibs/arm64-v8a/libqwen35.so` 를 만듭니다. 크기는 45~50MB 정도입니다.

```bash
sh vlm/build-android.sh
```

필요한 것: Rust(aarch64-linux-android 타깃) · Android NDK r27 · cmake · Java(jni.h) · 디스크 20GB

## 왜 개발 컨테이너에서 못 만드나

`mistralrs-core` 한 크레이트를 rustc 가 처리할 때 2GiB 를 넘게 씁니다. 개발 컨테이너는
프로세스당 데이터 메모리 상한이 2GiB(RLIMIT_DATA)라 `cargo check` 조차 OOM 으로 죽습니다.
그래서 GitHub Actions(`ubuntu-latest` 16GB + 스왑 8GB)에서만 만듭니다.

## 꼭 지켜야 하는 설정 (지우면 폰에서 다시 죽습니다)

| 설정 | 자리 | 이유 |
|---|---|---|
| `default-features = false` (features 에 `ring` 없음) | `vlm/Cargo.toml` | mistralrs 의 `ring` 은 TLS 가 아니라 분산 ring-allreduce 다. 켜면 모델을 올릴 때 `RingConfig::load()` 가 `RING_CONFIG` 환경변수를 요구하며 panic 한다. |
| `panic = "unwind"` | `vlm/Cargo.toml` | abort 면 panic 즉시 프로세스가 끝나 `catch_unwind` 가 무력해진다(폰에서 "앱이 튕김"). |
| `RUSTFLAGS` 에서 `-C panic=abort` 제거 | `vlm/build-android.sh` | 바깥 환경이 넣은 abort 를 그대로 두면 위와 같은 일이 된다. |
| `rustls-platform-verifier = "0.7.1"` + `jni = "0.22"` | `vlm/Cargo.toml` | reqwest 0.13 이 인증서 검증을 이 크레이트에 맡긴다. 버전이 jni 0.22.4 와 같아야 타입이 맞는다. |
| `org.rustls:rustls-platform-verifier:0.2.0` | `app/build.gradle.kts` | Rust 가 부르는 Kotlin 쪽(`CertificateVerifier`)이 든 AAR. |
| proguard keep | `app/proguard-rules.pro` | R8 이 JNI 호출을 볼 수 없어 지우면 검증 순간 panic. |

## 빌드 뒤 자동 확인(`build-android.sh` 마지막)

`.so` 안의 문자열·심벌로 **새 소스가 들어갔는지** 확인하고, 없으면 실패합니다.

- `qwen35 run` — 추적 로그 머리말(`qwen35-core` 가 링크됐는가)
- `runtime v1.0.0` — 런타임 태그
- `Java_com_hsh_qwen35_NativeQwen_{initContext,stageNative,loadNative,statusNative,chatNative}`

## 서명키

APK 서명키(`app/qwen35.keystore`)는 저장소에 올리지 않습니다(`.gitignore`).
워크플로는 ① 저장소 비밀값 `KEYSTORE_BASE64` → ② Actions 캐시 → ③ 새로 만들기 순서로
키를 얻습니다. ③으로 만든 키가 캐시에서 사라지면 서명이 바뀌므로, 폰에서 한 번
지우고 다시 설치해야 합니다. 영구 고정은 ①을 등록하는 것이 가장 확실합니다.

```bash
# 비밀값에 넣을 문자열 만들기
base64 -w0 app/qwen35.keystore
```

## 서명 없이 나온 APK 를 직접 서명하기

자동 빌드에서 키를 못 얻어 서명 없이 나온 경우(로그에 경고가 남습니다):

```bash
apksigner sign --ks app/qwen35.keystore --ks-pass pass:qwen352026 \
  --key-pass pass:qwen352026 --ks-key-alias qwen35 \
  --out Qwen35-signed.apk Qwen35-unsigned.apk
apksigner verify --print-certs Qwen35-signed.apk
```
