package io.github.johnwoo.starread.ui.reader

import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.unit.Constraints
import io.github.johnwoo.starread.pagination.BlockLayout
import io.github.johnwoo.starread.pagination.ImageBlock
import io.github.johnwoo.starread.pagination.ImageRect
import io.github.johnwoo.starread.pagination.LayoutMeasurer
import io.github.johnwoo.starread.pagination.LineLayout
import io.github.johnwoo.starread.pagination.PageLayoutConfig
import io.github.johnwoo.starread.pagination.TextBlock
import io.github.johnwoo.starread.pagination.TextLayoutConfig

/**
 * Compose 真实排版 → [:pagination.LayoutMeasurer] 适配(改造方案阶段 2)。
 *
 * 行几何以 [TextLayoutResult] 为权威(行底位置裁决高度,不用「行数 × 配置行高」折算);
 * 行区间 [getLineStart(i), getLineStart(i+1)) 恰好平铺块文本(末行至文本末尾),
 * 换行符归属其所在行——页面文本片段 = 块文本在行边界处的子串,整体作为一个
 * [androidx.compose.material3.Text] 渲染时贪心重排与测量逐行一致(沿用旧
 * segmentsFor/PagePlanner 的已验证口径)。
 *
 * 与渲染共用 [ReaderTextStyle.body] 唯一样式源,宽度约束同口径
 * (fixedWidth = 可用文本宽度),保证「测得的行 == 画出的行」。
 */
class ComposeLayoutMeasurer(
    private val textMeasurer: TextMeasurer,
) : LayoutMeasurer {

    override fun measureText(block: TextBlock, config: TextLayoutConfig): BlockLayout {
        // 幻影行治理(2027-01-01 真机实证):块构建器把段落分隔空行吸收进块尾,但渲染
        // 片段一律剔除尾换行(见 ChapterPaginator.stripTrailingNewline),段落间距改由
        // PageLayoutConfig.paragraphSpacingPx 承担。故测量口径必须与渲染一致——剔除块尾
        // 换行后再测,BlockLayout 高度 = 片段实际渲染高度,杜绝「预留含幻影行、渲染无」
        // 的过度预留(否则页底大量留白、段落被提前挤下页)。尾换行是块 span 的平铺占位,
        // 分页器游标靠 bi++/off 推进,与行覆盖范围解耦,剔除不影响页区间平铺。
        val text = block.text.trimEnd('\n')
        if (text.isEmpty()) {
            return BlockLayout(block.id, config.fingerprint, emptyList(), 0f)
        }
        val layout = textMeasurer.measure(
            text = text,
            style = ReaderTextStyle.body(config.fontSizeSp, config.lineHeightMultiplier),
            constraints = Constraints.fixedWidth(config.widthPx.toInt().coerceAtLeast(1)),
        )
        val n = layout.lineCount
        if (n == 0) {
            return BlockLayout(block.id, config.fingerprint, emptyList(), 0f)
        }
        val lines = ArrayList<LineLayout>(n)
        var y = 0f
        for (i in 0 until n) {
            val start = layout.getLineStart(i)
            // 平铺:本行止于下一行起点;末行至文本末尾(含尾部换行/空白)
            val end = if (i + 1 < n) layout.getLineStart(i + 1) else text.length
            val bottom = layout.getLineBottom(i)
            lines += LineLayout(start, end, top = y, bottom = bottom)
            y = bottom
        }
        return BlockLayout(block.id, config.fingerprint, lines, y)
    }

    override fun measureImage(block: ImageBlock, config: PageLayoutConfig): ImageRect {
        val availableW = config.widthPx
        val availableH = (config.heightPx - 2f * config.imagePaddingPx).coerceAtLeast(1f)
        val iw = block.intrinsicWidth
        val ih = block.intrinsicHeight
        if (iw != null && ih != null && iw > 0 && ih > 0) {
            // 固有尺寸已知:按可用宽度等比缩放;高于整页可用高度时等比缩放到整页内
            val h = availableW * ih.toFloat() / iw.toFloat()
            if (h <= availableH) return ImageRect(availableW, h)
            val w = availableH * iw.toFloat() / ih.toFloat()
            return ImageRect(w, availableH)
        }
        // 固有尺寸未知:确定性回退(宽 × 3/4,钳到可用高度),分页与渲染同规则
        return ImageRect(availableW, (availableW * 0.75f).coerceAtMost(availableH))
    }
}