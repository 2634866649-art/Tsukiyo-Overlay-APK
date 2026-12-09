package io.github.zyakusen.tsukiyo.download

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import io.github.zyakusen.tsukiyo.data.dao.DownloadDao
import io.github.zyakusen.tsukiyo.data.entity.DownloadItem
import io.github.zyakusen.tsukiyo.util.isAudioFile
import io.github.zyakusen.tsukiyo.util.isImageFile
import io.github.zyakusen.tsukiyo.util.isSubtitleFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

data class LegacyImportSummary(
    val works: Int,
    val imported: Int,
    val skipped: Int,
    val failed: Int
)

/**
 * Imports the per-work folder structure exported by the legacy Build 18 app.
 * It copies files into this app's own storage and rebuilds local download rows;
 * it never attempts to access another package's private database.
 */
class LegacyImportManager(
    context: Context,
    private val dao: DownloadDao
) {
    private val appContext = context.applicationContext
    private val downloadDir = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "asmr_downloads").apply { mkdirs() }

    /**
     * Imports individually selected local audio/subtitle/cover files into one local collection.
     * Files are copied into app-owned storage so playback remains available after picker grants expire.
     */
    suspend fun importFiles(fileUris: List<Uri>, workTitle: String = "本地导入"): LegacyImportSummary =
        withContext(Dispatchers.IO) {
            val entries = fileUris.mapNotNull { uri ->
                DocumentFile.fromSingleUri(appContext, uri)?.takeIf { it.isFile }
            }.filter { doc ->
                val name = doc.name ?: return@filter false
                isAudioFile(name) || isSubtitleFile(name) || isImageFile(name)
            }
            if (entries.isEmpty()) throw IOException("没有选择可导入的音频、字幕或图片文件")

            val workId = stableLong("work:$workTitle")
            var coverUri: String? = null
            var preferredCoverFound = false
            var imported = 0
            var skipped = 0
            var failed = 0
            val imageEntries = entries.filter { isImageFile(it.name ?: "") }
            for (doc in imageEntries) {
                runCatching {
                    copyEntry(doc, "${doc.name ?: "cover"}#${digest(doc.uri.toString())}", workTitle, workId, null)
                }.onSuccess { copied ->
                    if (copied.inserted) imported++ else skipped++
                    val candidateUri = Uri.fromFile(copied.file).toString()
                    val preferred = doc.name?.lowercase() in setOf(
                        "cover.jpg", "cover.jpeg", "cover.png", "folder.jpg", "folder.png", "poster.jpg"
                    )
                    if (preferred || coverUri == null) {
                        coverUri = candidateUri
                        preferredCoverFound = preferred
                    } else if (preferredCoverFound) {
                        // Keep the explicitly named cover once one has been found.
                    }
                }.onFailure { failed++ }
            }
            for (doc in entries.filterNot { isImageFile(it.name ?: "") }) {
                runCatching {
                    copyEntry(doc, "${doc.name ?: "imported_file"}#${digest(doc.uri.toString())}", workTitle, workId, coverUri)
                }.onSuccess { copied -> if (copied.inserted) imported++ else skipped++ }
                    .onFailure { failed++ }
            }
            LegacyImportSummary(1, imported, skipped, failed)
        }

    suspend fun importTree(treeUri: Uri): LegacyImportSummary = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: throw IOException("无法读取所选目录")
        if (!root.isDirectory) throw IOException("请选择旧版导出的文件夹")

        val children = root.listFiles()
        val childDirs = children.filter { it.isDirectory }
        val hasDirectMedia = children.any { child ->
            val name = child.name ?: return@any false
            child.isFile && (isAudioFile(name) || isSubtitleFile(name) || isImageFile(name))
        }
        val workRoots = when {
            hasDirectMedia -> listOf(root)
            childDirs.isNotEmpty() -> childDirs
            else -> emptyList()
        }
        if (workRoots.isEmpty()) throw IOException("所选目录中没有找到作品文件夹或文件")

        var imported = 0
        var skipped = 0
        var failed = 0
        var processedWorks = 0

        for (workRoot in workRoots) {
            val workTitle = workRoot.name?.takeIf { it.isNotBlank() } ?: "旧版导入"
            val entries = mutableListOf<Pair<DocumentFile, String>>()
            collectFiles(workRoot, "", entries)
            val mediaEntries = entries.filter { (doc, _) ->
                val name = doc.name ?: return@filter false
                isAudioFile(name) || isSubtitleFile(name) || isImageFile(name)
            }
            if (mediaEntries.isEmpty()) continue
            processedWorks++

            val workId = stableLong("work:$workTitle")
            val importedImages = mutableMapOf<String, String>()

            for ((doc, relativePath) in mediaEntries.filter { isImageFile(it.first.name ?: "") }) {
                runCatching { copyEntry(doc, relativePath, workTitle, workId, null) }
                    .onSuccess { copied ->
                        if (copied.inserted) imported++ else skipped++
                        importedImages[relativePath.substringBeforeLast('/', "")] = Uri.fromFile(copied.file).toString()
                    }
                    .onFailure { failed++ }
            }

            for ((doc, relativePath) in mediaEntries.filterNot { isImageFile(it.first.name ?: "") }) {
                val parent = relativePath.substringBeforeLast('/', "")
                val cover = importedImages[parent] ?: importedImages[""]
                runCatching { copyEntry(doc, relativePath, workTitle, workId, cover) }
                    .onSuccess { copied -> if (copied.inserted) imported++ else skipped++ }
                    .onFailure { failed++ }
            }
        }

        if (processedWorks == 0) throw IOException("没有找到可导入的音频、字幕或图片文件")
        LegacyImportSummary(processedWorks, imported, skipped, failed)
    }

    private fun collectFiles(
        directory: DocumentFile,
        parent: String,
        output: MutableList<Pair<DocumentFile, String>>
    ) {
        for (child in directory.listFiles()) {
            val name = child.name ?: continue
            val relative = if (parent.isBlank()) name else "$parent/$name"
            if (child.isDirectory) collectFiles(child, relative, output)
            else if (child.isFile) output += child to relative
        }
    }

    private data class CopiedEntry(val file: File, val inserted: Boolean)

    private suspend fun copyEntry(
        source: DocumentFile,
        relativePath: String,
        workTitle: String,
        workId: Long,
        coverUri: String?
    ): CopiedEntry {
        val originalName = source.name ?: throw IOException("文件名为空")
        val id = "legacy_" + digest("$workTitle/$relativePath:${source.length()}")
        if (dao.exists(id)) {
            val existingFile = dao.get(id)?.localPath?.let(::File)
            if (existingFile?.exists() == true) return CopiedEntry(existingFile, false)
        }

        val safeName = originalName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "imported_file" }
        val target = File(downloadDir, "${id.take(12)}_$safeName")
        try {
            appContext.contentResolver.openInputStream(source.uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: throw IOException("无法读取文件：$originalName")
        } catch (error: Exception) {
            target.delete()
            throw error
        }

        val parent = relativePath.substringBeforeLast('/', "")
        val item = DownloadItem(
            id = id,
            workId = workId,
            workTitle = workTitle,
            workCode = "legacy-import",
            title = originalName,
            url = "legacy-import://local",
            fileName = target.name,
            coverUrl = if (isAudioFile(originalName)) coverUri else null,
            duration = 0L,
            sizeBytes = target.length(),
            status = DownloadItem.STATUS_DONE,
            progress = 1f,
            localPath = target.absolutePath,
            createdAt = source.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
            folderPath = parent
        )
        dao.insert(item)
        return CopiedEntry(target, true)
    }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun stableLong(value: String): Long =
        (digest(value).take(15).toLong(16) and Long.MAX_VALUE).coerceAtLeast(1L)
}
