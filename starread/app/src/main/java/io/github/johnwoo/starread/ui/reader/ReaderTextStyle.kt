package io.github.johnwoo.starread.ui.reader

import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/**
 * 正文样式的**唯一来源**:渲染([ReaderScreen] 的 Text)与分页测量
 * ([ComposeTextMeasurer])共用本工厂,杜绝两处样式定义漂移。
 *
 * - fontFamily/fontWeight/letterSpacing 显式钉死:渲染侧 Text 若省略会继承
 *   LocalTextStyle(MaterialTheme),测量侧却是全新 TextStyle——这些字段
 *   任何一处不一致都会造成行宽/行高分叉(比 includeFontPadding 更隐蔽)。
 * - includeFontPadding=false + Trim.Both:去掉首行上方/末行下方的额外空间,
 *   页高 = 行数 × 行高,与分页高度预算严格同口径。
 */
object ReaderTextStyle {

    fun body(fontSizeSp: Float, lineHeightMultiplier: Float): TextStyle = TextStyle(
        fontSize = fontSizeSp.sp,
        lineHeight = (fontSizeSp * lineHeightMultiplier).sp,
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.em,
        textAlign = TextAlign.Start,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.Both,
        ),
    )
}