package io.github.zyakusen.tsukiyo.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.OutlinedTextField
import io.github.zyakusen.tsukiyo.data.LocalLibraryStore
import io.github.zyakusen.tsukiyo.data.LocalMedia
import io.github.zyakusen.tsukiyo.data.LocalWork
import android.media.MediaMetadataRetriever
import java.util.UUID
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.navigation.NavHostController
import coil.compose.AsyncImage
import io.github.zyakusen.tsukiyo.data.entity.DownloadItem
import io.github.zyakusen.tsukiyo.download.ExportOptions
import io.github.zyakusen.tsukiyo.player.PlayableTrack
import io.github.zyakusen.tsukiyo.player.PlayerManager
import io.github.zyakusen.tsukiyo.ui.LocalContainer
import io.github.zyakusen.tsukiyo.ui.components.CoverImage
import io.github.zyakusen.tsukiyo.ui.components.EmptyState
import io.github.zyakusen.tsukiyo.ui.components.MiddleEllipsisText
import io.github.zyakusen.tsukiyo.ui.components.PathEllipsisText
import io.github.zyakusen.tsukiyo.ui.components.TopBar
import io.github.zyakusen.tsukiyo.util.baseName
import io.github.zyakusen.tsukiyo.util.SubtitleMatch
import io.github.zyakusen.tsukiyo.util.formatSize
import io.github.zyakusen.tsukiyo.util.isAudioFile
import io.github.zyakusen.tsukiyo.util.isImageFile
import io.github.zyakusen.tsukiyo.util.isSubtitleFile
import io.github.zyakusen.tsukiyo.util.isVideoFile
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DownloadsScreen(navController: NavHostController) {
    val container = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val downloads by container.downloadManager.observeAll().collectAsState(initial = emptyList())
    var selectedWork by rememberSaveable { mutableStateOf<Long?>(null) }
    var previewImage by remember { mutableStateOf<String?>(null) }
    var previewText by remember { mutableStateOf<String?>(null) }
    var deleteWorkId by remember { mutableStateOf<Long?>(null) }
    var exportWorkId by remember { mutableStateOf<Long?>(null) }
    var exportItem by remember { mutableStateOf<DownloadItem?>(null) }
    var localWorks by remember { mutableStateOf(LocalLibraryStore.loadWorks(context)) }
    var localMedia by remember { mutableStateOf(LocalLibraryStore.loadMedia(context)) }
    var selectedLocalWork by rememberSaveable { mutableStateOf<Long?>(null) }
    var creatingLocalWork by remember { mutableStateOf(false) }
    var localWorkTitle by remember { mutableStateOf("") }
    var linkSubtitleForAudioId by remember { mutableStateOf<String?>(null) }

    fun persistLocal() = LocalLibraryStore.save(context, localWorks, localMedia)

    fun displayName(uri: Uri): String {
        var name: String? = null
        runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) name = it.getString(0) }
        }
        return name?.takeIf { it.isNotBlank() } ?: (uri.lastPathSegment ?: "未命名文件")
    }

    fun copyLocalUri(uri: Uri, workId: Long, type: String) {
        val originalName = displayName(uri)
        // Audio files can be very large. Never copy or inspect them on Compose's main thread:
        // doing so can freeze the UI long enough for Android to report an ANR or kill the app.
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val workDir = File(context.filesDir, "local_library/$workId").apply { mkdirs() }
                val safeName = originalName.replace(Regex("""[\\/:*?"<>|]"""), "_")
                val target = File(workDir, "${UUID.randomUUID()}_${safeName}")
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    } ?: error("无法读取所选文件")
                    check(target.isFile && target.length() > 0L) { "所选文件为空或无法完整读取" }
                    var duration = 0L
                    if (type == "audio") {
                        val retriever = MediaMetadataRetriever()
                        try {
                            runCatching {
                                retriever.setDataSource(target.absolutePath)
                                duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                            }
                        } finally {
                            runCatching { retriever.release() }
                        }
                    }
                    LocalMedia(UUID.randomUUID().toString(), workId, originalName, target.absolutePath, type, duration)
                }.onFailure {
                    target.delete()
                }
            }
            result.onSuccess { media ->
                localMedia = localMedia + media
                persistLocal()
                Toast.makeText(context, "已导入：${media.title}", Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(context, "导入失败：${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // 不依赖文件提供方上报的 MIME 类型：不少 Android 文件管理器会把 .lrc
    // 标成 application/octet-stream 或自定义类型，按 text/* 过滤会漏掉它们。
    // 先允许系统文件选择器显示文件，再按真实文件名扩展名做白名单校验。
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val id = selectedLocalWork
        if (id != null) {
            val accepted = uris.filter { uri ->
                val name = displayName(uri)
                isAudioFile(name) && !isVideoFile(name)
            }
            accepted.forEach { copyLocalUri(it, id, "audio") }
            val skipped = uris.size - accepted.size
            if (skipped > 0) Toast.makeText(context, "已跳过 $skipped 个非音频文件", Toast.LENGTH_SHORT).show()
            if (uris.isNotEmpty() && accepted.isEmpty()) {
                Toast.makeText(context, "未识别到支持的音频文件", Toast.LENGTH_LONG).show()
            }
        }
    }
    val subtitlePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val id = selectedLocalWork
        if (id != null) {
            val accepted = uris.filter { isSubtitleFile(displayName(it)) }
            accepted.forEach { copyLocalUri(it, id, "subtitle") }
            val skipped = uris.size - accepted.size
            if (skipped > 0) Toast.makeText(context, "已跳过 $skipped 个非字幕文件；支持 LRC、VTT、SRT、ASS、SSA、TXT", Toast.LENGTH_LONG).show()
            if (uris.isNotEmpty() && accepted.isEmpty()) {
                Toast.makeText(context, "没有识别到字幕文件，请确认文件名以 .lrc 等字幕扩展名结尾", Toast.LENGTH_LONG).show()
            }
        }
    }
    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val id = selectedLocalWork
        if (id != null && uri != null) {
            val workDir = File(context.filesDir, "local_library/$id").apply { mkdirs() }
            val target = File(workDir, "cover_${UUID.randomUUID()}")
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                    ?: error("无法读取封面")
                localWorks = localWorks.map { if (it.id == id) it.copy(coverPath = target.absolutePath) else it }
                persistLocal()
            }.onFailure { target.delete(); Toast.makeText(context, "封面导入失败", Toast.LENGTH_SHORT).show() }
        }
    }

    fun exportUri(): String? {
        val uri = container.settingsStore.exportDirUri
        if (uri.isBlank()) {
            Toast.makeText(context, "请先在设置中设置导出目录", Toast.LENGTH_SHORT).show()
            return null
        }
        return uri
    }

    fun exportFile(item: DownloadItem, options: ExportOptions) {
        val uri = exportUri() ?: return
        scope.launch {
            val result = container.downloadManager.exportFile(item, uri, options)
            result.onSuccess { s -> Toast.makeText(context, "「${item.workTitle}」${s.text}", Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(context, "导出失败：${it.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    fun exportWork(workId: Long, options: ExportOptions) {
        val uri = exportUri() ?: return
        scope.launch {
            val result = container.downloadManager.exportWork(workId, uri, options)
            result.onSuccess { s -> Toast.makeText(context, s.text, Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(context, "导出失败：${it.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    fun preview(item: DownloadItem) {
        val path = item.localPath ?: return
        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(context, "文件不存在", Toast.LENGTH_SHORT).show()
            return
        }
        val title = item.title
        when {
            isImageFile(title) -> previewImage = path
            isSubtitleFile(title) -> scope.launch {
                previewText = runCatching { file.readText() }.getOrElse { "（读取失败）" }
            }
            else -> Toast.makeText(context, "该类型暂不支持预览", Toast.LENGTH_SHORT).show()
        }
    }

    fun play(item: DownloadItem) {
        val playableItems = downloads
            .filter {
                it.workId == item.workId &&
                    it.status == DownloadItem.STATUS_DONE &&
                    isAudioFile(it.title) &&
                    !isVideoFile(it.title) &&
                    !it.localPath.isNullOrBlank()
            }
            .sortedWith { a, b -> naturalCompareTitles(a.title, b.title) }

        val queue = playableItems.mapNotNull { audio ->
            val file = audio.localPath?.let(::File) ?: return@mapNotNull null
            if (!file.exists()) return@mapNotNull null
            val base = baseName(audio.title)
            val subtitleFile = downloads
                .filter {
                    it.workId == audio.workId &&
                        isSubtitleFile(it.title) &&
                        baseName(it.title) == base
                }
                .mapNotNull { it.localPath?.let(::File) }
                .firstOrNull { it.exists() }
            PlayableTrack(
                id = audio.id,
                title = audio.title,
                highUrl = Uri.fromFile(file).toString(),
                lowUrl = null,
                workTitle = audio.workTitle,
                workId = audio.workId,
                workCode = audio.workCode,
                coverUrl = audio.coverUrl,
                durationMs = audio.duration,
                subtitleUrl = subtitleFile?.let { Uri.fromFile(it).toString() }
            )
        }
        if (queue.isEmpty()) {
            Toast.makeText(context, "没有可播放的已下载音频", Toast.LENGTH_SHORT).show()
            return
        }
        // 点击哪一首就从哪一首开始；随后由 ExoPlayer 按队列顺序自动播放同作品的下一首。
        val startIndex = queue.indexOfFirst { it.id == item.id }.coerceAtLeast(0)
        val idle = PlayerManager.uiState.value.let { it.currentTrack == null || !it.isPlaying }
        PlayerManager.playQueue(context, queue, startIndex, "high")
        if (idle) navController.navigate(io.github.zyakusen.tsukiyo.ui.navigation.Routes.PLAYER)
    }

    val selected = selectedWork
    BackHandler(enabled = selected != null || selectedLocalWork != null) {
        if (selectedLocalWork != null) selectedLocalWork = null else selectedWork = null
    }
    if (selectedLocalWork != null) {
        val localId = selectedLocalWork!!
        val work = localWorks.firstOrNull { it.id == localId }
        val entries = localMedia.filter { it.workId == localId }.sortedWith { a, b -> naturalCompareTitles(a.title, b.title) }
        Column(Modifier.fillMaxSize()) {
            TopBar(work?.title ?: "本地作品", onBack = { selectedLocalWork = null }, actions = {
                IconButton(onClick = { audioPicker.launch(arrayOf("*/*")) }) { Icon(Icons.Filled.Add, "导入音频") }
                IconButton(onClick = { subtitlePicker.launch(arrayOf("*/*")) }) { Icon(Icons.Filled.Description, "导入字幕") }
                IconButton(onClick = { coverPicker.launch("image/*") }) { Icon(Icons.Filled.Image, "设置封面") }
            })
            if (entries.isEmpty()) EmptyState("导入本地音频和字幕") else LazyColumn(Modifier.fillMaxSize()) {
                items(entries, key = { it.id }) { media ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(media.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(if (media.type == "audio") "本地音频" else "字幕文件", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (media.type == "audio") {
                                val subtitlesForWork = entries.filter { it.type == "subtitle" && File(it.path).isFile }
                                val linkedSubtitle = media.subtitleId?.let { id -> subtitlesForWork.firstOrNull { it.id == id } }
                                val bestTitle = SubtitleMatch.best(media.title, subtitlesForWork.map { it.title })
                                val automaticSubtitle = bestTitle?.let { title -> subtitlesForWork.firstOrNull { it.title == title } }
                                    ?: subtitlesForWork.singleOrNull()
                                val visibleSubtitle = linkedSubtitle ?: automaticSubtitle
                                Text(
                                    visibleSubtitle?.let { "字幕：${it.title}" } ?: "字幕：未关联",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (visibleSubtitle == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (media.type == "audio") {
                            IconButton(onClick = {
                                val audios = entries.filter {
                                    it.type == "audio" && File(it.path).let { file ->
                                        file.isFile && file.canRead() && file.length() > 0L
                                    }
                                }
                                val subtitles = entries.filter { it.type == "subtitle" && File(it.path).exists() }
                                val queue = audios.map { audio ->
                                    val linked = audio.subtitleId?.let { id -> subtitles.firstOrNull { it.id == id } }
                                    val matchedTitle = SubtitleMatch.best(audio.title, subtitles.map { it.title })
                                    val matched = matchedTitle?.let { title -> subtitles.firstOrNull { it.title == title } }
                                    val sub = linked ?: matched ?: subtitles.singleOrNull()
                                    PlayableTrack(
                                        id = audio.id, title = audio.title, highUrl = Uri.fromFile(File(audio.path)).toString(), lowUrl = null,
                                        workTitle = work?.title ?: "本地作品", workId = localId, workCode = "local",
                                        coverUrl = work?.coverPath?.let { Uri.fromFile(File(it)).toString() }, durationMs = audio.durationMs,
                                        subtitleUrl = sub?.let { Uri.fromFile(File(it.path)).toString() }, isLocal = true
                                    )
                                }
                                val start = queue.indexOfFirst { it.id == media.id }.coerceAtLeast(0)
                                if (queue.isNotEmpty()) {
                                    val idle = PlayerManager.uiState.value.let { it.currentTrack == null || !it.isPlaying }
                                    PlayerManager.playQueue(context, queue, start, "high")
                                    if (idle) navController.navigate(io.github.zyakusen.tsukiyo.ui.navigation.Routes.PLAYER)
                                }
                            }) { Icon(Icons.Filled.PlayArrow, "播放") }
                            IconButton(onClick = { linkSubtitleForAudioId = media.id }) {
                                Icon(Icons.Filled.Description, "关联字幕")
                            }
                        }
                        IconButton(onClick = {
                            File(media.path).delete()
                            localMedia = localMedia.filterNot { it.id == media.id }
                            persistLocal()
                        }) { Icon(Icons.Filled.Delete, "删除文件") }
                    }
                }
            }
        }
    } else if (selected == null) {
        Column(Modifier.fillMaxSize()) {
            TopBar("我的下载", actions = {
                IconButton(onClick = { creatingLocalWork = true; localWorkTitle = "" }) { Icon(Icons.Filled.Add, "新建本地作品") }
            })
            if (downloads.isEmpty() && localWorks.isEmpty()) {
                EmptyState("暂无下载或本地作品")
            } else {
                val groups = downloads.groupBy { it.workId }
                LazyColumn(Modifier.fillMaxSize()) {
                    items(localWorks, key = { "local-${it.id}" }) { local ->
                        val count = localMedia.count { it.workId == local.id }
                        Row(Modifier.fillMaxWidth().clickable { selectedLocalWork = local.id }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            CoverImage(local.coverPath?.let { Uri.fromFile(File(it)).toString() }, Modifier.size(52.dp))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(local.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                                Text("本地作品 · $count 个文件", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Icon(Icons.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    groups.forEach { (workId, items) ->
                        item(key = "download-$workId") {
                            val first = items.firstOrNull()
                            Row(
                                Modifier.fillMaxWidth().clickable { selectedWork = workId }.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CoverImage(first?.coverUrl, Modifier.size(52.dp))
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        first?.workTitle ?: "",
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyLarge
                                    )
                                    Text(
                                        "${items.size} 个文件",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = { exportWorkId = workId }) { Icon(Icons.Filled.UploadFile, "导出") }
                                IconButton(onClick = { deleteWorkId = workId }) { Icon(Icons.Filled.Delete, "删除作品") }
                                Icon(Icons.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    } else {
        val items = downloads.filter { it.workId == selected }.sortedWith { a, b -> naturalCompareTitles(a.title, b.title) }
        val workTitle = items.firstOrNull()?.workTitle ?: ""
        Column(Modifier.fillMaxSize()) {
            TopBar(
                workTitle,
                onBack = { selectedWork = null },
                actions = {
                    val failed = items.filter { it.status == DownloadItem.STATUS_FAILED }
                    if (failed.isNotEmpty()) {
                        IconButton(onClick = {
                            scope.launch { failed.forEach { container.downloadManager.retry(it) } }
                        }) {
                            Icon(Icons.Filled.Refresh, "重试失败")
                        }
                    }
                }
            )
            LazyColumn(Modifier.fillMaxSize()) {
                items(items, key = { it.id }) { item ->
                    val isAudio = isAudioFile(item.title)
                    val canPreview = item.status == DownloadItem.STATUS_DONE && !isAudio
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = canPreview) { preview(item) }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        // 上半行：左侧文件名+状态，右侧操作按钮（按钮统一 40dp、图标 20dp，缩小占位与间隙）
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                MiddleEllipsisText(
                                    text = item.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    headRatio = 0.6f
                                )
                                when (item.status) {
                                    DownloadItem.STATUS_DONE -> Text(
                                        "已下载 · ${formatSize(item.sizeBytes)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    DownloadItem.STATUS_DOWNLOADING -> {
                                        Spacer(Modifier.height(4.dp))
                                        LinearProgressIndicator(
                                            progress = { item.progress },
                                            modifier = Modifier.fillMaxWidth().height(4.dp)
                                        )
                                        Text("下载中 ${(item.progress * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    DownloadItem.STATUS_PAUSED -> Text("已暂停", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    DownloadItem.STATUS_FAILED -> Text("下载失败", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                    else -> Text("排队中", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                when (item.status) {
                                    DownloadItem.STATUS_DONE -> {
                                        if (isAudio) {
                                            IconButton(onClick = { play(item) }, modifier = Modifier.size(40.dp)) {
                                                Icon(Icons.Filled.PlayArrow, "播放", modifier = Modifier.size(20.dp))
                                            }
                                        } else {
                                            IconButton(onClick = { preview(item) }, modifier = Modifier.size(40.dp)) {
                                                Icon(
                                                    if (isImageFile(item.title)) Icons.Filled.Image else Icons.Filled.Description,
                                                    "预览",
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                        }
                                        IconButton(onClick = {
                                            // 只有音频才有字幕需要转换/内嵌（mp4/webm 这类视频除外），
                                            // 非音频直接导出，不弹这个选择框
                                            if (isAudioFile(item.title) && !isVideoFile(item.title)) {
                                                exportItem = item
                                            } else {
                                                exportFile(item, ExportOptions(convertSubtitles = false, includeCover = false))
                                            }
                                        }, modifier = Modifier.size(40.dp)) {
                                            Icon(Icons.Filled.UploadFile, "导出", modifier = Modifier.size(20.dp))
                                        }
                                    }
                                    DownloadItem.STATUS_DOWNLOADING, DownloadItem.STATUS_QUEUED -> {
                                        IconButton(onClick = { scope.launch { container.downloadManager.pause(item.id) } }, modifier = Modifier.size(40.dp)) {
                                            Icon(Icons.Filled.Pause, "暂停", modifier = Modifier.size(20.dp))
                                        }
                                    }
                                    DownloadItem.STATUS_PAUSED -> {
                                        IconButton(onClick = { scope.launch { container.downloadManager.resume(item.id) } }, modifier = Modifier.size(40.dp)) {
                                            Icon(Icons.Filled.PlayArrow, "继续", modifier = Modifier.size(20.dp))
                                        }
                                    }
                                    DownloadItem.STATUS_FAILED -> {
                                        IconButton(onClick = { scope.launch { container.downloadManager.retry(item) } }, modifier = Modifier.size(40.dp)) {
                                            Icon(Icons.Filled.Refresh, "重试", modifier = Modifier.size(20.dp))
                                        }
                                    }
                                }
                                IconButton(onClick = { scope.launch { container.downloadManager.delete(item) } }, modifier = Modifier.size(40.dp)) {
                                    Icon(Icons.Filled.Delete, "删除", modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                        // 下半行：灰色父目录路径**占满整行**（不再被右侧按钮挤压），
                        // 用于区分同名/仅结尾不同的文件（wav 与 mp3、含SE 与 无SE）
                        if (item.folderPath.isNotBlank()) {
                            Spacer(Modifier.height(2.dp))
                            PathEllipsisText(
                                folderPath = item.folderPath,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }
    }

    if (creatingLocalWork) {
        AlertDialog(
            onDismissRequest = { creatingLocalWork = false },
            title = { Text("新建本地作品") },
            text = { OutlinedTextField(value = localWorkTitle, onValueChange = { localWorkTitle = it }, label = { Text("作品名称") }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    val title = localWorkTitle.trim()
                    if (title.isNotEmpty()) {
                        val id = System.currentTimeMillis()
                        localWorks = listOf(LocalWork(id, title, null, id)) + localWorks
                        persistLocal()
                        selectedLocalWork = id
                        creatingLocalWork = false
                    }
                }) { Text("创建") }
            },
            dismissButton = { TextButton(onClick = { creatingLocalWork = false }) { Text("取消") } }
        )
    }

    linkSubtitleForAudioId?.let { audioId ->
        val audio = localMedia.firstOrNull { it.id == audioId && it.type == "audio" }
        val candidates = localMedia.filter { it.workId == audio?.workId && it.type == "subtitle" && File(it.path).isFile && File(it.path).canRead() }
        AlertDialog(
            onDismissRequest = { linkSubtitleForAudioId = null },
            title = { Text("为音轨关联字幕") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(audio?.title ?: "音频", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (candidates.isEmpty()) {
                        Text("本作品还没有可用字幕，请先导入 LRC、VTT 或 SRT 文件。")
                    } else {
                        candidates.forEach { subtitle ->
                            TextButton(onClick = {
                                localMedia = localMedia.map { item ->
                                    if (item.id == audioId) item.copy(subtitleId = subtitle.id) else item
                                }
                                persistLocal()
                                linkSubtitleForAudioId = null
                                Toast.makeText(context, "已关联：" + subtitle.title, Toast.LENGTH_SHORT).show()
                            }) { Text(subtitle.title, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        }
                    }
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        localMedia = localMedia.map { if (it.id == audioId) it.copy(subtitleId = null) else it }
                        persistLocal()
                        linkSubtitleForAudioId = null
                        Toast.makeText(context, "已恢复自动匹配", Toast.LENGTH_SHORT).show()
                    }) { Text("取消关联") }
                    TextButton(onClick = { linkSubtitleForAudioId = null }) { Text("关闭") }
                }
            }
        )
    }

    previewImage?.let { path ->
        Dialog(onDismissRequest = { previewImage = null }) {
            Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface) {
                AsyncImage(
                    model = File(path),
                    contentDescription = "图片预览",
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }

    previewText?.let { content ->
        AlertDialog(
            onDismissRequest = { previewText = null },
            title = { Text("文本 / 字幕预览") },
            text = {
                Text(
                    content,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                )
            },
            confirmButton = { TextButton(onClick = { previewText = null }) { Text("关闭") } }
        )
    }

    exportWorkId?.let { workId ->
        ExportDialog(
            onDismiss = { exportWorkId = null },
            onConfirm = { opts ->
                exportWorkId = null
                exportWork(workId, opts)
            }
        )
    }

    exportItem?.let { item ->
        ExportDialog(
            onDismiss = { exportItem = null },
            onConfirm = { opts ->
                exportItem = null
                exportFile(item, opts)
            }
        )
    }

    deleteWorkId?.let { workId ->
        val title = downloads.firstOrNull { it.workId == workId }?.workTitle ?: ""
        AlertDialog(
            onDismissRequest = { deleteWorkId = null },
            title = { Text("删除作品") },
            text = { Text("确定要删除「$title」下所有已下载的文件吗？此操作不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    deleteWorkId = null
                    scope.launch { container.downloadManager.deleteWork(workId) }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteWorkId = null }) { Text("取消") } }
        )
    }
}

/** 按文件名中的数字自然排序：第 2 集排在第 10 集之前。 */
private fun naturalCompareTitles(left: String, right: String): Int {
    val chunksA = Regex("\\d+|\\D+").findAll(left.lowercase()).map { it.value }.toList()
    val chunksB = Regex("\\d+|\\D+").findAll(right.lowercase()).map { it.value }.toList()
    for (i in 0 until minOf(chunksA.size, chunksB.size)) {
        val a = chunksA[i]
        val b = chunksB[i]
        val aDigits = a.firstOrNull()?.isDigit() == true
        val bDigits = b.firstOrNull()?.isDigit() == true
        val cmp = if (aDigits && bDigits) {
            val aa = a.trimStart('0').ifEmpty { "0" }
            val bb = b.trimStart('0').ifEmpty { "0" }
            if (aa.length != bb.length) aa.length.compareTo(bb.length) else aa.compareTo(bb)
        } else a.compareTo(b)
        if (cmp != 0) return cmp
    }
    return chunksA.size.compareTo(chunksB.size)
}


@Composable
private fun ExportDialog(onDismiss: () -> Unit, onConfirm: (ExportOptions) -> Unit) {
    var convertSubtitles by remember { mutableStateOf(true) }
    var includeCover by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导出选项") },
        text = {
            Column {
                Row(
                    Modifier.fillMaxWidth().clickable { convertSubtitles = !convertSubtitles }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = convertSubtitles, onCheckedChange = { convertSubtitles = it })
                    Text("转换字幕（VTT→LRC 并内嵌歌词）", style = MaterialTheme.typography.bodyMedium)
                }
                Row(
                    Modifier.fillMaxWidth().clickable { includeCover = !includeCover }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = includeCover, onCheckedChange = { includeCover = it })
                    Text("放入作品封面（folder.jpg）", style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(ExportOptions(convertSubtitles, includeCover)) }) { Text("导出") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
