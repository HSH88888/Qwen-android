#!/bin/sh
# Qwen 3.5-4B — 폰(arm64-v8a)용 런타임 .so 빌드
#
#   sh vlm/build-android.sh
#
# 결과: app/src/main/jniLibs/arm64-v8a/libqwen35.so
#
# ── 이 스크립트가 작업 컨테이너에서 돌지 못하는 이유 ──────────────────────
# mistralrs-core 한 크레이트를 rustc 가 처리할 때 2GiB 를 넘게 쓰는데, 이 환경은
# 프로세스당 데이터 메모리 상한이 2GiB 라 `cargo check` 조차 OOM 으로 죽는다.
# 그래서 GitHub Actions(ubuntu-latest 16GB + 스왑 8GB)에서 돌린다 — .github/workflows/build-apk.yml
#
# ── 필요한 것 ────────────────────────────────────────────────────────────
#  · Rust 1.85+ (aarch64-linux-android 타깃)  · Android NDK r27 (clang++)
#  · cmake · make (AWS-LC) — aws-lc-sys 는 rustls 기본 provider
#  · 디스크 여유 20GB
set -eu
cd "$(dirname "$0")"
ROOT=$(cd .. && pwd)

SDK=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/workspace/android-sdk}}
NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}
if [ -z "$NDK" ]; then
    for d in "$SDK"/ndk/*; do
        [ -d "$d" ] && NDK=$d
    done
fi
[ -n "$NDK" ] || { echo "NDK 를 찾지 못했습니다 (ANDROID_NDK_HOME)"; exit 1; }
[ -d "$NDK" ] || { echo "NDK 경로가 없습니다: $NDK"; exit 1; }
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
API=26
TARGET=aarch64-linux-android

# ── 도구 경로 — 작업 컨테이너(/workspace/…)와 GitHub 우분투 러너($HOME) 둘 다 ──
DEF_HOME=${HOME:-/root}
DEF_CARGO=$DEF_HOME/.cargo
DEF_RUSTUP=$DEF_HOME/.rustup
DEF_TARGET=$ROOT/target/vlm
[ -d /workspace/.cargo ] && DEF_CARGO=/workspace/.cargo
[ -d /workspace/.rustup ] && DEF_RUSTUP=/workspace/.rustup
export CARGO_HOME=${CARGO_HOME:-$DEF_CARGO}
export RUSTUP_HOME=${RUSTUP_HOME:-$DEF_RUSTUP}
export PATH="$CARGO_HOME/bin:$PATH"
export CARGO_TARGET_DIR=${CARGO_TARGET_DIR:-$DEF_TARGET}

export CC_aarch64_linux_android="$TC/aarch64-linux-android$API-clang"
export CXX_aarch64_linux_android="$TC/aarch64-linux-android$API-clang++"
export AR_aarch64_linux_android="$TC/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_aarch64_linux_android"
# aws-lc-sys 같은 C/asm 의존성이 크로스 컴파일을 알아채도록
export CC="$CC_aarch64_linux_android"
export CXX="$CXX_aarch64_linux_android"
export AR="$AR_aarch64_linux_android"
# arm64 폰은 fp16 산술을 갖는다 — gemm-f16 이 요구한다.
# panic 설정은 **덮어쓰지 않는다**(Cargo.toml 의 panic="unwind" 그대로).
# 바깥 환경에서 -C panic=abort 가 들어오면 그 항목만 떼어 낸다 — 그대로 두면
# abort 빌드가 되어 catch_unwind 가 무력해지고, 폰에서는 "앱이 그냥 튕김"이 된다.
export RUSTFLAGS="$(printf '%s -C target-feature=+fullfp16' "${RUSTFLAGS:-}" | sed 's/-C[[:space:]]*panic=abort//g')"
echo "    NDK=$NDK"
echo "    CARGO_TARGET_DIR=$CARGO_TARGET_DIR"
echo "    RUSTFLAGS=$RUSTFLAGS"

echo "==> mistral.rs(Qwen3.5-4B · CPU) 를 $TARGET 로 빌드합니다 (30~60분 걸릴 수 있습니다)"
cargo build --release --target "$TARGET"

# ── JNI 헤더 ──
JDK=${JAVA_HOME:-}
if [ -z "$JDK" ]; then
    for d in /workspace/toolchain/jdk-*; do
        [ -d "$d" ] && JDK=$d
    done
fi
if [ -z "$JDK" ] && command -v javac >/dev/null 2>&1; then
    JDK=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")
fi
[ -n "$JDK" ] && [ -f "$JDK/include/jni.h" ] || { echo "jni.h 를 찾지 못했습니다 (JAVA_HOME)"; exit 1; }
JNI_INC="$JDK/include"

A="$CARGO_TARGET_DIR/$TARGET/release/libqwen35_vlm.a"
[ -f "$A" ] || { echo "!! $A 가 없습니다"; exit 1; }

OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$OUT" build
"$CC_aarch64_linux_android" -O2 -fPIC -c jni_shim.c -o build/jni_shim_qwen.o \
    -I "$JNI_INC" -I "$JNI_INC/linux"
"$CC_aarch64_linux_android" -shared -o "$OUT/libqwen35.so" \
    build/jni_shim_qwen.o "$A" \
    -Wl,--gc-sections -Wl,--version-script=qwen_exports.map -s -llog -lm -ldl \
    || "$CC_aarch64_linux_android" -shared -o "$OUT/libqwen35.so" \
       build/jni_shim_qwen.o "$A" \
       -Wl,--gc-sections -Wl,--version-script=qwen_exports.map -s
ls -l "$OUT/libqwen35.so"

# ── 결과 확인 — 새 소스가 정말 들어갔는지 .so 안의 문자열·심벌로 본다 ──────
fail=0
if grep -a -q "qwen35 run" "$OUT/libqwen35.so"; then
    echo "==> 확인: 추적 로그 머리말 있음 (=== qwen35 run)"
else
    echo "!! 경고: 추적 로그 머리말이 없습니다 — qwen35-core 가 링크되지 않았습니다"
    fail=1
fi
if grep -a -q "runtime v1.0.0" "$OUT/libqwen35.so"; then
    echo "==> 확인: runtime v1.0.0 표시 있음"
else
    echo "!! 경고: runtime v1.0.0 문자열이 없습니다 — 옛 소스로 빌드된 것 같습니다"
    fail=1
fi
NM="$TC/llvm-nm"
if [ -x "$NM" ]; then
    for sym in initContext stageNative loadNative statusNative chatNative; do
        if "$NM" -D --defined-only "$OUT/libqwen35.so" | grep -q "Java_com_hsh_qwen35_NativeQwen_$sym"; then
            echo "==> 확인: 심벌 있음 (NativeQwen_$sym)"
        else
            echo "!! 경고: 심벌이 없습니다 (NativeQwen_$sym) — jni_shim.c / qwen_exports.map 확인"
            fail=1
        fi
    done
fi
if grep -a -q "RING_CONFIG must be set" "$OUT/libqwen35.so"; then
    echo "==> 참고: RING_CONFIG 문장이 .so 안에 남아 있습니다 (mistralrs-quant 의 분산 모듈은"
    echo "    feature 와 상관없이 컴파일됩니다 — 링커가 안 지운 문자열일 뿐이고, ring 기능이"
    echo "    꺼졌으므로 RingConfig::load() 를 부르는 경로는 없습니다)"
fi
[ "$fail" = "0" ] || { echo "!! 위 경고를 확인하세요"; exit 1; }

echo "==> 완료: $OUT/libqwen35.so ($(wc -c < "$OUT/libqwen35.so") bytes)"
