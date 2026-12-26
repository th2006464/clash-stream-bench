package com.csbench.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class CsColors(
    val pageBg: Color,
    val groupBg: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accent: Color,
    val onAccent: Color,
    val warn: Color,
    val divider: Color,
)

@Composable
fun csColors(): CsColors {
    val dark = isSystemInDarkTheme()
    return if (dark) {
        CsColors(
            pageBg = PageBgDark,
            groupBg = GroupBgDark,
            textPrimary = TextPrimaryDark,
            textSecondary = TextSecondaryDark,
            accent = AccentDark,
            onAccent = GroupBgDark,
            warn = WarnDark,
            divider = Color(0xFF38383A),
        )
    } else {
        CsColors(
            pageBg = PageBgLight,
            groupBg = GroupBgLight,
            textPrimary = TextPrimaryLight,
            textSecondary = TextSecondaryLight,
            accent = AccentLight,
            onAccent = GroupBgLight,
            warn = WarnLight,
            divider = Color(0xFFE5E5EA),
        )
    }
}

private val CsType = Typography().let { t ->
    // 字级遵循 DESIGN.md：标题 32sp 粗体，关键读数 22sp 半粗体，正文 17sp，辅助 14sp。
    t.copy(
        displaySmall = t.displaySmall.copy(fontSize = 32.sp, fontWeight = FontWeight.Bold),
        headlineMedium = t.headlineMedium.copy(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
        bodyLarge = t.bodyLarge.copy(fontSize = 17.sp),
        bodyMedium = t.bodyMedium.copy(fontSize = 14.sp),
        labelMedium = t.labelMedium.copy(fontSize = 14.sp),
    )
}

// 数值使用等宽数字，按小数位对齐（DESIGN.md「统一主题」）。
val TabularNumbers = TextStyle(fontFeatureSettings = "tnum")

val CsShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(16.dp),
)

@Composable
fun CsBenchTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = if (dark) {
        darkColorScheme(
            background = PageBgDark,
            surface = GroupBgDark,
            primary = AccentDark,
            onPrimary = GroupBgDark,
            onBackground = TextPrimaryDark,
            onSurface = TextPrimaryDark,
            secondaryContainer = AccentDark,
            onSecondaryContainer = GroupBgDark,
            secondary = TextSecondaryDark,
            onSecondary = GroupBgDark,
            error = WarnDark,
            outline = Color(0xFF38383A),
            surfaceVariant = Color(0xFF2C2C2E),
            onSurfaceVariant = TextSecondaryDark,
        )
    } else {
        lightColorScheme(
            background = PageBgLight,
            surface = GroupBgLight,
            primary = AccentLight,
            onPrimary = GroupBgLight,
            onBackground = TextPrimaryLight,
            onSurface = TextPrimaryLight,
            secondaryContainer = AccentLight,
            onSecondaryContainer = GroupBgLight,
            secondary = TextSecondaryLight,
            onSecondary = GroupBgLight,
            error = WarnLight,
            outline = Color(0xFFE5E5EA),
            surfaceVariant = Color(0xFFF2F2F7),
            onSurfaceVariant = TextSecondaryLight,
        )
    }
    MaterialTheme(
        colorScheme = scheme,
        typography = CsType,
        shapes = CsShapes,
    ) {
        androidx.compose.material3.Surface(color = scheme.background, content = content)
    }
}
