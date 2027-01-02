package io.github.johnwoo.starread.ui.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.johnwoo.starread.data.entity.Book

/**
 * 首页「继续阅读」大卡:第一屏唯一主行动入口。
 * 数据全部来自本地 Book 实体(coverPath / title / lastCharOffset / progressPercent),
 * 零外联;点击直接恢复到上次阅读位置。
 *
 * 视觉沿用成熟阅读器的暖纸色大卡:左侧封面 + 右侧「继续阅读」眉标、书名、
 * 已读百分比与细进度条。
 */
@Composable
internal fun ContinueReadingCard(
    book: Book,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cover = rememberCover(book)
    val progress = book.progressPercent.coerceIn(0f, 1f)
    val cardBg = MaterialTheme.colorScheme.surfaceVariant
    val accent = MaterialTheme.colorScheme.primary

    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(cardBg)
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(width = 96.dp, height = 138.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (cover != null) cardBg else placeholderColor(book.id)),
            contentAlignment = Alignment.Center,
        ) {
            if (cover != null) {
                Image(
                    bitmap = cover,
                    contentDescription = book.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(138.dp),
                )
            } else {
                Text(
                    text = book.title.trim().firstOrNull { it.isLetterOrDigit() }?.toString() ?: "📖",
                    color = Color.White.copy(alpha = 0.92f),
                    fontSize = 34.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        Spacer(Modifier.width(16.dp))

        Column(Modifier.weight(1f)) {
            Text(
                "继续阅读",
                color = accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                book.title,
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp),
            )
            Text(
                "${book.format.uppercase()} · 已读 ${(progress * 100).toInt()}%",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
            Spacer(Modifier.height(14.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                        RoundedCornerShape(50),
                    ),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(progress.coerceAtLeast(0.01f))
                        .height(4.dp)
                        .background(accent, RoundedCornerShape(50)),
                )
            }
        }
    }
}
