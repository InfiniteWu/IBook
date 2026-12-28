package io.github.johnwoo.starread.data.epub

import android.content.Context
import io.github.johnwoo.starread.data.text.uriStableName
import java.io.File

/**
 * EPUB 插图缓存目录管理:目录名 = URI 稳定哈希 + 源内容指纹(size + CRC32)。
 *
 * 同一 URI 下的 EPUB 被原地替换时,指纹随之变化 → 自动启用新目录并清理旧版本,
 * 避免 EpubParser 的 hasImage 命中旧文件而渲染上一版插图。
 */
object EpubImageCache {

    fun dirName(uri: String, size: Long, crc32: Long): String =
        "${uriStableName(uri)}_${size.toString(16)}_${crc32.toString(16)}"

    /** 读取当前源的所有版本目录(删除书籍/清理旧版本用)。 */
    internal fun versionDirs(root: File, uri: String): List<File> {
        val prefix = uriStableName(uri) + "_"
        return root.listFiles { f -> f.isDirectory && f.name.startsWith(prefix) }?.toList() ?: emptyList()
    }

    /** 保留 [keepName],删除同一 URI 的其他历史版本目录。 */
    fun prune(context: Context, uri: String, keepName: String) =
        pruneDirs(File(context.filesDir, "epub"), uri, keepName)

    internal fun pruneDirs(root: File, uri: String, keepName: String) {
        versionDirs(root, uri).forEach { dir ->
            if (dir.name != keepName) dir.deleteRecursively()
        }
    }

    /** 删除该 URI 的全部插图缓存(书架删书时调用)。 */
    fun deleteForUri(context: Context, uri: String) =
        deleteDirs(File(context.filesDir, "epub"), uri)

    internal fun deleteDirs(root: File, uri: String) {
        versionDirs(root, uri).forEach { it.deleteRecursively() }
    }
}
