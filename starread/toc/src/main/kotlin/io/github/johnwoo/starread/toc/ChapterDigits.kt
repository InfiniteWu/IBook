package io.github.johnwoo.starread.toc

/**
 * 章号数字字符集(单一事实来源)。
 *
 * [ChapterMatcher] 用它识别章号 token,[TextNormalizer](app 模块)用它判定章标题,
 * 两处共用同一字符集以避免「目录认得、排版不认得」的口径漂移。
 *
 * 覆盖:阿拉伯数字、全角数字、中文小写与大写数字、旧式「○」、数位词(十百千拾佰仟)。
 * 作为正则字符类使用时可直接内插:`[${ChapterDigits.CHARS}]`。
 */
object ChapterDigits {
    const val CHARS =
        "0-9○〇一二三四五六七八九十零壹贰叁肆伍陆柒捌玖拾百佰千仟０１２３４５６７８９Ｏ万两"
}
