package com.hsh.qwen35

/**
 * 화면·로그에 쓰는 표기.
 *
 * 크기는 **1000 기준**이다 — 폰의 파일 관리자가 2_740_937_888 바이트를 "2.74 GB" 로
 * 보여 주므로, 앱이 다른 숫자를 보여 주면 사용자가 같은 파일인지 확인할 수 없다.
 */
object Format {

    fun bytes(n: Long): String {
        val f = n.toDouble()
        return when {
            f >= 1_000_000_000 -> String.format("%.2fGB", f / 1_000_000_000)
            f >= 1_000_000 -> String.format("%.1fMB", f / 1_000_000)
            f >= 1_000 -> String.format("%.1fKB", f / 1_000)
            else -> "${n}B"
        }
    }

    /** `1분 12초` / `12.3초` — 오래 걸리는 단계를 사람이 견딜 수 있게 보여 준다. */
    fun duration(ms: Long): String {
        if (ms < 1000) return "${ms}ms"
        val s = ms / 1000
        return if (s < 60) String.format("%.1f초", ms / 1000.0)
        else "${s / 60}분 ${s % 60}초"
    }

    /** 로그용 시각 `03:41:02.113Z`(UTC) — Rust 쪽(`qwen35-core`)과 같은 형식. */
    fun clock(epochMs: Long): String {
        val sod = (epochMs / 1000) % 86_400
        return String.format(
            "%02d:%02d:%02d.%03dZ",
            sod / 3600, (sod / 60) % 60, sod % 60, epochMs % 1000,
        )
    }

    /** 실행 시작으로부터의 경과 `+07.769` — 두 쪽 로그를 겹쳐 보는 기준. */
    fun elapsed(startMs: Long, nowMs: Long): String {
        val d = (nowMs - startMs).coerceAtLeast(0)
        return String.format("+%02d.%03d", d / 1000, d % 1000)
    }

    /** `20261215-034102` — 내보내는 파일 이름에 붙는 시각(지역 시각). */
    fun stamp(epochMs: Long): String {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = epochMs
        return String.format(
            "%04d%02d%02d-%02d%02d%02d",
            c.get(java.util.Calendar.YEAR),
            c.get(java.util.Calendar.MONTH) + 1,
            c.get(java.util.Calendar.DAY_OF_MONTH),
            c.get(java.util.Calendar.HOUR_OF_DAY),
            c.get(java.util.Calendar.MINUTE),
            c.get(java.util.Calendar.SECOND),
        )
    }
}
