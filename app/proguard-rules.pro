# JNI 다리(NativeQwen)는 R8 이 호출을 볼 수 없다 — 이름으로 찾으므로 지우면 안 된다.
-keep class com.hsh.qwen35.NativeQwen { *; }

# rustls-platform-verifier 의 Kotlin 쪽 — Rust 가 JNI 로 부른다.
-keep class org.rustls.platformverifier.** { *; }

# 액티비티·프로바이더는 매니페스트가 부르므로 남긴다
-keep class com.hsh.qwen35.MainActivity { *; }
