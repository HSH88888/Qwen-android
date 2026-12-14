package com.hsh.qwen35

/**
 * 화면이 그리는 데 필요한 모든 값 — **한 덩어리**로 둔다.
 *
 * 이유: 화면(Compose)과 일(AppState)을 갈라 두면, 미리보기 사진을 만들 때
 * 폰 없이도 원하는 상태를 그대로 그려 볼 수 있다(시험에서 실제로 그렇게 한다).
 */
data class UiState(
    /** 네이티브 런타임이 준비됨(모델이 올라옴) */
    val modelReady: Boolean = false,
    /** 지금 모델을 올리는 중 */
    val loading: Boolean = false,
    /** `6/7 builder — mistral.rs 모델 올리기 시작` */
    val step: String = "",
    /** `idle` · `loading` · `ready` · `error` */
    val phase: String = "idle",
    val error: String? = null,
    /** 직전 실행이 끊긴 흔적(있으면 상단에 알린다) */
    val crashNote: String? = null,
    val crashDetail: String? = null,
    /** `Qwen3.5-4B-Q4_K_M.gguf 2.74GB + mmproj-F16.gguf 720.4MB` */
    val modelLine: String = "모델을 아직 고르지 않았습니다",
    /** 두 파일이 링크 폴더에 걸리고 검사까지 통과했는가 */
    val modelOk: Boolean = false,
    val ctx: Int = 2048,
    val edge: Int = 768,
    val messages: List<ChatMessage> = emptyList(),
    /** 답을 기다리는 중 */
    val thinking: Boolean = false,
    /** 아직 보내지 않은 사진(미리보기 주소) */
    val pendingPhoto: String? = null,
    /** 화면 아래 한 줄 안내(토스트 대신) */
    val hint: String? = null,
    val busyStaging: Boolean = false,
    val busyCopy: Boolean = false,
    val copyProgress: String? = null,
    val exporting: Boolean = false,
    val lastExport: String? = null,
    val nativeAvailable: Boolean = true,
    /** 로그 꼬리(진단 창) */
    val tail: String = "",
    /** 마지막 하트비트 메모리 문장 */
    val memLine: String = "",
) {
    /** 상단 배지 — 사용자가 고른 네 가지 상태. */
    val badge: String
        get() = when {
            loading -> "올리는 중"
            modelReady -> "준비됨"
            error != null -> "실패"
            crashNote != null -> "직전 크래시 감지됨"
            else -> "미로드"
        }

    /** 배지 색 계열: `idle` · `busy` · `ok` · `bad` · `warn` */
    val badgeTone: String
        get() = when {
            loading -> "busy"
            modelReady -> "ok"
            error != null -> "bad"
            crashNote != null -> "warn"
            else -> "idle"
        }

    val canAsk: Boolean get() = modelReady && !thinking
}
