package com.ayaf.personalassistant.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private fun heading(size: Int, leading: Int) = TextStyle(
    fontFamily = FontFamily.Serif,
    fontWeight = FontWeight.Medium,
    fontSize = size.sp,
    lineHeight = leading.sp,
    letterSpacing = (-0.35).sp
)

val Typography = Typography(
    headlineLarge = heading(34, 42),
    headlineMedium = heading(28, 36),
    headlineSmall = heading(25, 32),
    titleLarge = heading(23, 30),
    titleMedium = heading(18, 24),
    titleSmall = heading(16, 21),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 16.sp, letterSpacing = 0.5.sp, fontWeight = FontWeight.Medium)
)
