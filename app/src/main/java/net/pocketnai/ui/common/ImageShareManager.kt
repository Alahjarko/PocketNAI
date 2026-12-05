package net.pocketnai.ui.common

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.pocketnai.PocketNaiApplication
import net.pocketnai.data.export.ExportImageSanitizer
import net.pocketnai.data.files.MediaFormat
import java.io.File
import java.util.UUID

/**
 * 图像系统分享工具类。
 *
 * 通过 FileProvider 获取只读内容 URI，拉起系统选择器（Intent.ACTION_SEND / ACTION_SEND_MULTIPLE）。
 * 当用户在设置中开启「导出图片不包含元数据」时，先在缓存目录生成剥离元数据与隐写的临时清洁副本再拉起分享，
 * 且不在 Intent 中附带提示词标题。
 */
object ImageShareManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private fun shouldStripMetadata(context: Context): Boolean =
        (context.applicationContext as? PocketNaiApplication)
            ?.container?.settingsStore?.stripExportMetadata?.value == true

    /**
     * 分享单张图片。
     */
    fun shareSingle(context: Context, file: File, title: String? = null) {
        if (!file.isFile || file.length() == 0L) return
        if (!shouldStripMetadata(context)) {
            launchSingleShareIntent(context, file, title)
            return
        }
        val appCtx = context.applicationContext
        scope.launch {
            val cleaned = withContext(Dispatchers.IO) {
                prepareCleanShareCopies(appCtx, listOf(file)).firstOrNull()
            } ?: return@launch
            launchSingleShareIntent(context, cleaned, title = null)
        }
    }

    /**
     * 批量分享多张图片。
     */
    fun shareMultiple(context: Context, files: List<File>, title: String? = null) {
        val validFiles = files.filter { it.isFile && it.length() > 0L }
        if (validFiles.isEmpty()) return

        if (validFiles.size == 1) {
            shareSingle(context, validFiles.first(), title)
            return
        }

        if (!shouldStripMetadata(context)) {
            launchMultiShareIntent(context, validFiles, title)
            return
        }
        val appCtx = context.applicationContext
        scope.launch {
            val cleaned = withContext(Dispatchers.IO) {
                prepareCleanShareCopies(appCtx, validFiles)
            }
            if (cleaned.isNotEmpty()) {
                launchMultiShareIntent(context, cleaned, title = null)
            }
        }
    }

    private fun prepareCleanShareCopies(appContext: Context, sources: List<File>): List<File> {
        val dir = File(appContext.cacheDir, "shared_clean").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 6L * 3600_000L
        dir.listFiles()?.forEach { old ->
            if (old.lastModified() < cutoff) runCatching { old.delete() }
        }
        val batchTag = UUID.randomUUID().toString().substring(0, 8)
        return sources.mapIndexedNotNull { index, src ->
            runCatching {
                val ext = src.extension.ifBlank { "png" }
                val out = File(dir, "PocketNAI_${batchTag}_${(index + 1).toString().padStart(2, '0')}.$ext")
                out.outputStream().buffered().use { stream ->
                    ExportImageSanitizer.writeClean(src, stream)
                }
                out
            }.getOrNull()
        }
    }

    private fun launchSingleShareIntent(context: Context, file: File, title: String?) {
        val uri: Uri = try {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file,
            )
        } catch (_: IllegalArgumentException) {
            return
        }

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = MediaFormat.mimeType(file)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (!title.isNullOrBlank()) {
                putExtra(Intent.EXTRA_SUBJECT, title)
            }
        }

        val chooser = Intent.createChooser(shareIntent, title ?: "分享图片").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    private fun launchMultiShareIntent(context: Context, files: List<File>, title: String?) {
        val authority = "${context.packageName}.fileprovider"
        val uris = ArrayList<Uri>(files.size)
        for (file in files) {
            try {
                uris.add(FileProvider.getUriForFile(context, authority, file))
            } catch (_: IllegalArgumentException) {
                // 跳过无法获取 Uri 的文件
            }
        }
        if (uris.isEmpty()) return

        val shareIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = files.map(MediaFormat::mimeType).distinct().singleOrNull() ?: "image/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (!title.isNullOrBlank()) {
                putExtra(Intent.EXTRA_SUBJECT, title)
            }
        }

        val chooser = Intent.createChooser(shareIntent, title ?: "批量分享图片").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }
}
