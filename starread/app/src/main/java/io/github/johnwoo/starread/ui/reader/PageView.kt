package io.github.johnwoo.starread.ui.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.johnwoo.starread.pagination.PageContent
import io.github.johnwoo.starread.pagination.PageFragment

/**
 * 一页内容的渲染(改造方案 §5.2):只消费 [PageContent.fragments],
 * 不做任何布局决策——文本片段 = 块文本在行边界处的子串整体渲染
 * (贪心重排与测量逐行一致),图片片段 = 分页已定几何的矩形
 * (像素异步解码,不改变几何)。
 *
 * 高度口径:文本行高由 [ReaderTextStyle.body] 唯一来源裁决;
 * 图片占位 = rect 高度 + 2×imagePadding(与分页器预留同值同单位);
 * 段间距 = 同页相邻片段之间的 [paragraphSpacingPx] Spacer(页首不加),
 * 与 [io.github.johnwoo.starread.pagination.ChapterPaginator] 的块间预留同口径。
 */
@Composable
internal fun PageView(
    page: PageContent,
    fontSizeSp: Float,
    lineHeightMultiplier: Float,
    color: Color,
    imagePaddingPx: Float,
    paragraphSpacingPx: Float,
    blockText: (blockIndex: Int) -> String?,
    imageSource: (blockIndex: Int) -> String?,
) {
    val density = LocalDensity.current
    val imagePadding = with(density) { imagePaddingPx.toDp() }
    val paragraphSpacing = with(density) { paragraphSpacingPx.toDp() }
    Column(
        Modifier
            .fillMaxSize()
            .padding(start = H_PADDING_DP.dp, end = H_PADDING_DP.dp),
    ) {
        page.fragments.forEachIndexed { index, frag ->
            // 段间距:同页相邻块之间(分页器 !isPageStart 预留同口径);页首不加,
            // 避免页顶空行。片段与块一一对应,故 index>0 即「非页首块」。
            if (index > 0 && paragraphSpacingPx > 0f) {
                Spacer(Modifier.height(paragraphSpacing))
            }
            when (frag) {
                is PageFragment.Text -> {
                    val blockTextAll = blockText(frag.blockIndex) ?: return@forEachIndexed
                    val end = frag.endOffsetInBlock.coerceIn(0, blockTextAll.length)
                    val start = frag.startOffsetInBlock.coerceIn(0, end)
                    if (start == end) return@forEachIndexed
                    Text(
                        text = blockTextAll.substring(start, end),
                        style = ReaderTextStyle.body(fontSizeSp, lineHeightMultiplier),
                        color = color,
                    )
                }

                is PageFragment.Image -> {
                    val source = imageSource(frag.blockIndex)
                    val height = with(density) { frag.rect.heightPx.toDp() }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = imagePadding)
                            .height(height),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (source == null) {
                            Text(
                                "〔插图缺失〕",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.outline,
                            )
                        } else {
                            // Fit 在固定矩形内等比呈现:几何与分页预留严格一致
                            EpubImage(source, Modifier.fillMaxWidth().fillMaxHeight())
                        }
                    }
                }
            }
        }
    }
}