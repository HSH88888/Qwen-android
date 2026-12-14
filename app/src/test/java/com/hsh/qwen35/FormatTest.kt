package com.hsh.qwen35

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatTest {

    @Test
    fun bytesMatchWhatTheFileManagerShows() {
        assertEquals("2.74GB", Format.bytes(2_740_937_888))
        assertEquals("720.4MB", Format.bytes(720_371_584))
        assertEquals("3.46GB", Format.bytes(3_461_309_472))
        assertEquals("512B", Format.bytes(512))
    }

    @Test
    fun durationIsReadable() {
        assertEquals("500ms", Format.duration(500))
        assertEquals("1.5초", Format.duration(1_500))
        assertEquals("1분 5초", Format.duration(65_000))
    }

    @Test
    fun clockAndElapsedMatchTheRustFormat() {
        // Rust `qwen35_core::trace::fmt_clock` 과 같은 모양이어야 두 로그를 나란히 읽을 수 있다
        assertEquals("00:00:00.000Z", Format.clock(0))
        assertEquals("01:02:03.456Z", Format.clock(3_723_456))
        assertEquals("+07.769", Format.elapsed(1_000, 8_769))
        assertEquals("+00.000", Format.elapsed(1_000, 900))
    }

    @Test
    fun stampIsSortable() {
        val s = Format.stamp(1_797_252_062_113L)
        assertEquals(15, s.length)
        assertTrue(s, Regex("\\d{8}-\\d{6}").matches(s))
    }
}
