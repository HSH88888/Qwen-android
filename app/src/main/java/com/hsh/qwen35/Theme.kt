package com.hsh.qwen35

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 화면 색 — "조용한 계기판" 느낌.
 *
 * 이 앱의 목적은 대화보다 **상태를 정확히 보여 주는 것**이다(미로드/올리는 중/준비됨/크래시).
 * 그래서 배경은 밝고 낮게, 상태 배지와 버튼만 색을 갖는다.
 */
private val scheme = lightColorScheme(
    primary = Color(0xFF1E5BD8),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE7FE),
    onPrimaryContainer = Color(0xFF0E1E4A),
    secondary = Color(0xFF0E8A6A),
    secondaryContainer = Color(0xFFD9F3EA),
    onSecondaryContainer = Color(0xFF06382C),
    tertiary = Color(0xFFB4600F),
    background = Color(0xFFF5F6F9),
    surface = Color.White,
    surfaceVariant = Color(0xFFEDF0F6),
    onSurface = Color(0xFF161A22),
    onSurfaceVariant = Color(0xFF586071),
    outline = Color(0xFFC7CDDA),
    error = Color(0xFFB3261E),
    errorContainer = Color(0xFFFBE4E1),
)

private val typography = Typography(
    titleLarge = TextStyle(fontSize = 19.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
    bodyMedium = TextStyle(fontSize = 14.sp),
    bodySmall = TextStyle(fontSize = 12.sp),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun QwenTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = typography, content = content)
}
