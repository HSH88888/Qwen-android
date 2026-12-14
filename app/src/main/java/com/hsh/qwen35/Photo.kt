package com.hsh.qwen35

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.nio.ByteBuffer

/**
 * 고른 사진 → 모델이 먹는 RGBA 픽셀.
 *
 * 폰 사진은 12MP(4000×3000)짜리가 흔한데, 그것을 그대로 넘기면 비트맵만 48MB 이고
 * 비전 타워가 보는 토큰도 폭발한다. 그래서 **긴 변을 768 로 줄여서** 넘긴다
 * (Rust 쪽 `MAX_EDGE` 와 같은 값). 줄이는 동안에도 원본을 통째로 올리지 않도록
 * 먼저 크기만 읽고(`inJustDecodeBounds`) 그에 맞춰 `inSampleSize` 로 줄여 디코드한다.
 */
data class Photo(
    val w: Int,
    val h: Int,
    val rgba: ByteArray,
) {
    val pixels: Int get() = w * h
}

object PhotoLoader {

    /** 고른 사진을 [maxEdge] 이하로 줄여 RGBA 로. 실패하면 null. */
    fun load(ctx: Context, uri: Uri, maxEdge: Int = 768): Photo? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        } catch (t: Throwable) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxEdge && bounds.outHeight / (sample * 2) >= maxEdge) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = try {
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (t: Throwable) {
            null
        } ?: return null

        val scaled = scaleTo(decoded, maxEdge)
        if (scaled !== decoded) decoded.recycle()
        return try {
            toRgba(scaled)
        } finally {
            scaled.recycle()
        }
    }

    /** 긴 변이 [maxEdge] 를 넘지 않게(넘지 않으면 그대로 돌려준다). */
    fun scaleTo(bmp: Bitmap, maxEdge: Int): Bitmap {
        val long = maxOf(bmp.width, bmp.height)
        if (long <= maxEdge) return bmp
        val ratio = maxEdge.toFloat() / long
        val w = (bmp.width * ratio).toInt().coerceAtLeast(1)
        val h = (bmp.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bmp, w, h, true)
    }

    private fun toRgba(bmp: Bitmap): Photo {
        val w = bmp.width
        val h = bmp.height
        val buf = ByteBuffer.allocate(w * h * 4)
        bmp.copyPixelsToBuffer(buf)
        return Photo(w, h, buf.array())
    }

    /** 화면에 붙일 작은 미리보기(원본을 메모리에 들고 있지 않게). */
    fun thumbnail(ctx: Context, uri: Uri, maxEdge: Int = 480): Bitmap? = try {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        if (bytes == null) null
        else {
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            scaleTo(bmp, maxEdge)
        }
    } catch (t: Throwable) {
        null
    }

    /** 시험·로그용 — RGBA 길이가 기대와 맞는지. */
    fun expectBytes(photo: Photo): Int = photo.w * photo.h * 4
}
