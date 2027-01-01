package io.github.johnwoo.starread.pagination

/**
 * 页面身份与页面内容(改造方案 §2.4)。
 *
 * 页面区间为半开字符区间 [startCharOffset, endCharOffset)(全局坐标);
 * 相邻页满足 prev.end == next.start。pageIndex 只是派生序号,
 * 跨配置/跨会话的持久身份一律以 [PageKey] 为准。
 */

/** 页面起点:章内块索引 + 块内字符偏移(UTF-16)。段落跨页拆分时偏移可非 0。 */
data class PageStart(
    val blockIndex: Int,
    val charOffsetInBlock: Int = 0,
)

/**
 * 页面身份键。四要素缺一不可:
 * bookRevision(内容版本)+ pageLayoutFingerprint(页面分配参数)+ chapterIndex + 页起点。
 * 不同排版配置/不同内容版本之间页面不可比,缓存键必须含全部要素。
 */
data class PageKey(
    val bookRevision: String,
    val pageLayoutFingerprint: String,
    val chapterIndex: Int,
    val start: PageStart,
)

/**
 * 页内绘制片段:由分页核心给出,渲染层只消费。
 * 文本片段 = 某文本块的子区间(起点必为行边界,渲染重排与测量一致);
 * 图片片段 = 确定几何的矩形(像素异步加载,不改变几何)。
 */
sealed interface PageFragment {
    val blockIndex: Int

    /**
     * 文本片段:块 [startOffsetInBlock, endOffsetInBlock) 子串,渲染为整段 Text。
     * 起点必为行边界,**且绝不以换行结尾**(整块与部分一律如此):文本片段独立重排的
     * 行数 = 换行数 + 1,尾换行会多出一行幻影空行、高度超分页预留 → 页底截行
     * (分页器已剔除尾换行)。页字符区间(endCharOffset)仍取行边界,与片段终点之间
     * 的间隙字符只可能是换行(不可见、永不渲染),不影响进度/定位。
     */
    data class Text(
        override val blockIndex: Int,
        val startOffsetInBlock: Int,
        val endOffsetInBlock: Int,
    ) : PageFragment

    /** 图片片段:几何已定;source 为 null 时渲染占位文字(仍在同一矩形内)。 */
    data class Image(
        override val blockIndex: Int,
        val rect: ImageRect,
    ) : PageFragment
}

/** 一页的完整内容(布局就绪态)。 */
data class PageContent(
    val key: PageKey,
    val chapterIndex: Int,
    /** 本次排版配置下从章首正向生成的派生序号(仅会话内使用)。 */
    val pageIndex: Int,
    /** 页起点(全局字符偏移,半开区间下界)。 */
    val startCharOffset: Int,
    /** 页终点(全局字符偏移,半开区间上界;章末页 = 章末)。 */
    val endCharOffset: Int,
    val fragments: List<PageFragment>,
)

/** 分页游标:正向生成的推进位置(章内块 + 块内偏移 + 派生页序号)。 */
data class PaginationCursor(
    val blockIndex: Int,
    val charOffsetInBlock: Int = 0,
    val pageIndex: Int = 0,
)

/** [StreamingChapterPaginator.nextPage] 的结果。 */
sealed interface PageResult {
    data class Success(
        val page: PageContent,
        val nextCursor: PaginationCursor,
        /** 本页是否已把章内容取尽(下一页调用将返回 [ChapterEnd])。 */
        val isLastInChapter: Boolean,
    ) : PageResult

    /** 章内容已耗尽:不存在更多页面;禁止伪造哨兵页。 */
    data object ChapterEnd : PageResult
}

/**
 * 页面就绪状态(改造方案 §2.6):内容 → 布局 → 呈现三级就绪。
 * 只有 [GestureReady] 的页面才能成为翻页目标(手势准入)。
 */
sealed interface PageState {
    /** 尚未开始准备。 */
    data object Missing : PageState

    /** 正在加载正文/资源元数据。 */
    data object LoadingContent : PageState

    /** 正在计算页面布局。 */
    data object PreparingLayout : PageState

    /** 页面边界与几何已确定(可渲染骨架)。 */
    data class LayoutReady(val page: PageContent) : PageState

    /** 满足翻页呈现要求:可成为手势目标。 */
    data class GestureReady(val page: PageContent) : PageState

    /** 准备失败,可重试或降级。 */
    data class Failed(val cause: Throwable) : PageState
}