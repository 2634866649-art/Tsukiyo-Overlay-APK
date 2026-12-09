package io.github.zyakusen.tsukiyo.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import io.github.zyakusen.tsukiyo.data.api.NetworkModule
import io.github.zyakusen.tsukiyo.ui.MainActivity
import io.github.zyakusen.tsukiyo.util.currentLrcIndex
import io.github.zyakusen.tsukiyo.util.parseSubtitle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request

data class PlayerUiState(
    val currentTrack: PlayableTrack? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val bufferedMs: Long = 0,
    val currentIndex: Int = 0,
    val queueSize: Int = 0,
    val isBuffering: Boolean = false,
    val quality: String = "low",
    val subtitleLines: List<LrcLine> = emptyList(),
    val subtitleEnabled: Boolean = true,
    val currentSubtitle: String? = null,
    val subtitleError: String? = null,
    val volume: Float = 1f
)

/**
 * 播放器核心：单例 ExoPlayer + MediaSession，负责播放、状态流与字幕。
 */
object PlayerManager {

    @Volatile
    var player: ExoPlayer? = null
        private set

    @Volatile
    var mediaSession: MediaSession? = null
        private set

    @Volatile
    var currentQuality: String = "low"
        private set

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private val _sleepRemainingMs = MutableStateFlow<Long?>(null)
    val sleepRemainingMs: StateFlow<Long?> = _sleepRemainingMs.asStateFlow()

    private val _sleepFinishedPending = MutableStateFlow(false)
    val sleepFinishedPending: StateFlow<Boolean> = _sleepFinishedPending.asStateFlow()

    private var currentQueue: List<PlayableTrack> = emptyList()
    private var loadedSubtitleUrl: String? = null
    // 每次切歌/换字幕递增；旧的 IO 任务即使晚完成，也不能覆盖新曲目的字幕。
    private var subtitleLoadGeneration: Long = 0L

    /** 用户手动指定的字幕（覆盖自动匹配结果）；换曲时清空。 */
    private var subtitleOverrideUrl: String? = null
    private var subtitleOverrideTrackId: String? = null

    /**
     * "物化"的字幕文本（已翻译好的整份内容）。
     *
     * 用途：在作品详情页把字幕翻成译文后播放，应直接用译文；而**离开详情页**后页面里的
     * 翻译状态就没了，所以把译文文本直接交给播放器，退出页面/锁屏都不受影响。
     * 只对指定时的那一首有效，换曲自动失效。
     */
    private var subtitleTextOverride: String? = null
    private var subtitleTextOverrideTrackId: String? = null
    private var appContext: Context? = null
    private var fallbackTried = false
    private var lastIndex = 0
    private var lastPositionMs = 0L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var tickerJob: Job? = null
    private var sleepJob: Job? = null

    /** 设置定时停止（分钟）。 */
    fun setSleepTimer(context: Context, minutes: Int) {
        sleepJob?.cancel()
        if (minutes <= 0) {
            _sleepRemainingMs.value = null
            return
        }
        val totalMs = minutes * 60_000L
        var remaining = totalMs
        _sleepRemainingMs.value = remaining
        sleepJob = scope.launch {
            while (remaining > 0) {
                delay(1000)
                remaining -= 1000
                _sleepRemainingMs.value = remaining
            }
            _sleepRemainingMs.value = null
            player?.pause()
            _sleepFinishedPending.value = true
        }
    }

    fun cancelSleepTimer() {
        sleepJob?.cancel()
        sleepJob = null
        _sleepRemainingMs.value = null
    }

    fun acknowledgeSleepFinished() {
        _sleepFinishedPending.value = false
    }

    fun sleepRemainingMinutes(): Int? =
        _sleepRemainingMs.value?.let { ((it + 59_999) / 60_000).toInt() }

    fun ensurePlayer(context: Context): ExoPlayer {
        player?.let { return it }
        appContext = context.applicationContext
        val p = ExoPlayer.Builder(context).build().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            setHandleAudioBecomingNoisy(true)
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    publish()
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    publish()
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    fallbackTried = false
                    subtitleLoadGeneration++
                    loadedSubtitleUrl = null
                    _uiState.value = _uiState.value.copy(subtitleLines = emptyList(), currentSubtitle = null, subtitleError = null)
                    publish()
                    handleTrackChange()
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    handlePlaybackError()
                }
            })
        }
        player = p
        return p
    }

    /**
     * Called after PlaybackService has created/registered its session. Keep player creation
     * side-effect free: restoring here avoids ensurePlayer -> ensureSession recursion and
     * duplicate MediaSession instances during service startup.
     */
    fun restoreQueueAfterServiceCreated(context: Context) {
        val p = ensurePlayer(context)
        if (currentQueue.isEmpty() || p.mediaItemCount > 0) return
        val index = lastIndex.coerceIn(0, currentQueue.lastIndex)
        p.setMediaItems(currentQueue.map { buildMediaItem(it) }, index, lastPositionMs.coerceAtLeast(0L))
        p.prepare()
        startTicker()
        publish()
    }

    fun ensureSession(context: Context): MediaSession {
        mediaSession?.let { return it }
        val p = ensurePlayer(context)
        val activityIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            activityIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val session = MediaSession.Builder(context, p)
            .setSessionActivity(pendingIntent)
            .build()
        mediaSession = session
        return session
    }

    fun playQueue(context: Context, queue: List<PlayableTrack>, startIndex: Int = 0, quality: String = "low") {
        currentQueue = queue
        currentQuality = quality
        loadedSubtitleUrl = null
        fallbackTried = false
        lastIndex = 0
        lastPositionMs = 0L
        val p = ensurePlayer(context)
        ensureSession(context)
        val items = queue.map { buildMediaItem(it) }
        p.setMediaItems(items, startIndex, 0L)
        p.prepare()
        startForegroundService(context)
        p.play()
        startTicker()
        handleTrackChange()
        publish()
    }

    fun setQuality(context: Context, quality: String) {
        if (quality == currentQuality || currentQueue.isEmpty()) return
        val p = ensurePlayer(context)
        val position = p.currentPosition
        val index = p.currentMediaItemIndex.coerceIn(0, currentQueue.lastIndex)
        val wasPlaying = p.isPlaying
        currentQuality = quality
        val items = currentQueue.map { buildMediaItem(it) }
        p.setMediaItems(items, index, position)
        p.prepare()
        if (wasPlaying) p.play()
        publish()
    }

    /** 播放失败时切换到另一码率（如低码率 CDN 不可达则回退原始文件）。 */
    private fun handlePlaybackError() {
        if (fallbackTried || currentQueue.isEmpty()) {
            publish()
            return
        }
        val track = currentTrack() ?: run { publish(); return }
        val alternate = if (currentQuality == "low") "high" else "low"
        if (track.urlFor(alternate) == track.urlFor(currentQuality)) {
            publish()
            return
        }
        fallbackTried = true
        val ctx = appContext ?: run { publish(); return }
        val p = player ?: run { publish(); return }
        val position = p.currentPosition
        val index = p.currentMediaItemIndex.coerceIn(0, currentQueue.lastIndex)
        val wasPlaying = p.isPlaying
        currentQuality = alternate
        val items = currentQueue.map { buildMediaItem(it) }
        p.setMediaItems(items, index, position)
        p.prepare()
        if (wasPlaying) p.play()
        publish()
    }

    fun togglePlay(context: Context) {
        val p = ensurePlayer(context)
        ensureSession(context)
        if (p.isPlaying) {
            p.pause()
            publish()
            return
        }

        // 服务被系统回收、播放器进入 IDLE，或上一条音轨播放报错后，
        // 仅调用 play() 不会让 ExoPlayer 自动重新 prepare。
        // 先用仍保存在内存中的队列和最近进度恢复，再显式 prepare。
        if (p.mediaItemCount == 0 && currentQueue.isNotEmpty()) {
            val index = lastIndex.coerceIn(0, currentQueue.lastIndex)
            p.setMediaItems(currentQueue.map { buildMediaItem(it) }, index, lastPositionMs.coerceAtLeast(0L))
        }
        if (p.playbackState == Player.STATE_ENDED) {
            p.seekToDefaultPosition()
        }
        if (p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED) {
            p.prepare()
        }

        startForegroundService(context)
        p.play()
        startTicker()
        publish()
    }

    fun seekTo(context: Context, positionMs: Long) {
        val p = ensurePlayer(context)
        if (p.duration <= 0) return
        p.seekTo(positionMs)
        publish()
    }

    fun seekBy(context: Context, deltaMs: Long) {
        val p = ensurePlayer(context)
        if (p.duration <= 0) return
        p.seekTo((p.currentPosition + deltaMs).coerceIn(0L, p.duration))
        publish()
    }

    fun setVolume(volume: Float) {
        player?.volume = volume.coerceIn(0f, 1f)
        publish()
    }

    fun toggleSubtitle() {
        _uiState.value = _uiState.value.copy(subtitleEnabled = !_uiState.value.subtitleEnabled)
    }

    fun next(context: Context) {
        val p = ensurePlayer(context)
        if (p.hasNextMediaItem()) p.seekToNextMediaItem() else p.seekTo(0)
    }

    fun previous(context: Context) {
        val p = ensurePlayer(context)
        if (p.currentPosition > 5000) p.seekTo(0) else if (p.hasPreviousMediaItem()) p.seekToPreviousMediaItem()
    }

    fun stop(context: Context) {
        cancelSleepTimer()
        player?.stop()
        player?.clearMediaItems()
        currentQueue = emptyList()
        lastIndex = 0
        lastPositionMs = 0L
        _uiState.value = PlayerUiState(volume = _uiState.value.volume)
        stopTicker()
        runCatching { context.stopService(Intent(context, PlaybackService::class.java)) }
    }

    fun release(context: Context) {
        cancelSleepTimer()
        stopTicker()
        player?.let {
            lastIndex = it.currentMediaItemIndex
            lastPositionMs = it.currentPosition
        }
        mediaSession?.release()
        mediaSession = null
        player?.release()
        player = null
    }

    private fun startForegroundService(context: Context) {
        runCatching {
            val intent = Intent(context, PlaybackService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private fun buildMediaItem(track: PlayableTrack): MediaItem {
        val rawUri = track.urlFor(currentQuality)
        val safeUri = if (rawUri.startsWith("http://", ignoreCase = true)) {
            android.util.Log.w("PlayerManager", "Blocked cleartext playback URL for track ${track.id}")
            ""
        } else {
            rawUri
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.workTitle)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(safeUri)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun handleTrackChange() {
        val track = currentTrack()
        val trackId = track?.id
        val textOverride = subtitleTextOverride.takeIf {
            subtitleTextOverrideTrackId == trackId && !it.isNullOrBlank()
        }
        if (textOverride != null) {
            subtitleLoadGeneration++
            loadedSubtitleUrl = null
            val lines = parseSubtitle(textOverride.removePrefix("\uFEFF"))
            _uiState.value = _uiState.value.copy(
                subtitleLines = lines,
                currentSubtitle = null,
                subtitleError = if (lines.isEmpty()) "字幕文本中没有可识别的时间轴" else null
            )
            publish()
            return
        }

        val override = subtitleOverrideUrl.takeIf { subtitleOverrideTrackId == trackId }
        val url = override ?: track?.subtitleUrl
        if (url.isNullOrBlank()) {
            subtitleLoadGeneration++
            loadedSubtitleUrl = null
            _uiState.value = _uiState.value.copy(subtitleLines = emptyList(), currentSubtitle = null, subtitleError = null)
            return
        }
        if (url == loadedSubtitleUrl) return

        val generation = ++subtitleLoadGeneration
        val subtitleSource = url
        _uiState.value = _uiState.value.copy(subtitleLines = emptyList(), currentSubtitle = null, subtitleError = null)
        scope.launch {
            val result = kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching {
                    val content = if (subtitleSource.startsWith("file://")) {
                        val path = android.net.Uri.parse(subtitleSource).path ?: error("字幕文件地址无效")
                        val file = java.io.File(path)
                        check(file.isFile && file.canRead() && file.length() > 0L) { "字幕文件不存在、不可读或为空" }
                        file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
                    } else {
                        val req = Request.Builder().url(subtitleSource).build()
                        NetworkModule.authenticatedClient.newCall(req).execute().use { resp ->
                            check(resp.isSuccessful) { "字幕请求失败：HTTP " + resp.code }
                            resp.body?.string().orEmpty()
                        }
                    }
                    check(content.isNotBlank()) { "字幕内容为空" }
                    val parsed = parseSubtitle(content)
                    check(parsed.isNotEmpty()) { "未识别到有效字幕时间轴" }
                    parsed
                }
            }
            val current = currentTrack()
            val effectiveUrl = subtitleOverrideUrl.takeIf { subtitleOverrideTrackId == current?.id }
                ?: current?.subtitleUrl
            if (generation != subtitleLoadGeneration || current?.id != trackId || effectiveUrl != subtitleSource) return@launch
            result.onSuccess { lines ->
                loadedSubtitleUrl = subtitleSource
                _uiState.value = _uiState.value.copy(subtitleLines = lines, currentSubtitle = null, subtitleError = null)
                publish()
            }.onFailure { error ->
                loadedSubtitleUrl = null
                android.util.Log.e("PlayerManager", "字幕加载失败：track=$trackId, source=$subtitleSource", error)
                val reason = error.message.orEmpty()
                val userMessage = when {
                    reason.contains("未识别") -> "没有识别到有效字幕时间轴，请检查字幕格式"
                    reason.contains("为空") -> "字幕文件为空"
                    reason.contains("不可读") || reason.contains("地址无效") -> "无法读取字幕文件，请重新导入或更换字幕"
                    error is java.io.IOException -> "字幕读取失败，请检查文件或网络"
                    else -> "字幕加载失败，请重新关联字幕后重试"
                }
                _uiState.value = _uiState.value.copy(
                    subtitleLines = emptyList(),
                    currentSubtitle = null,
                    subtitleError = userMessage
                )
            }
        }
    }

    /** 手动重试当前曲目的字幕读取。 */
    fun retrySubtitleLoading() {
        loadedSubtitleUrl = null
        handleTrackChange()
    }

    /**
     * 把**整份译文**交给播放器（"物化"）。
     *
     * 之后即使离开作品详情页、页面状态被销毁，播放中的字幕仍是译文；
     * 换到别的曲目时自动失效（[trackId] 不匹配）。
     */
    fun setSubtitleTextOverride(text: String?, trackId: String?) {
        subtitleTextOverride = text
        subtitleTextOverrideTrackId = if (text.isNullOrBlank()) null else trackId
        loadedSubtitleUrl = null
        handleTrackChange()
    }

    /**
     * 手动为**当前这首**指定字幕（null = 恢复自动匹配）。
     *
     * @param translatedText 这份字幕的**译文**（如果之前翻译过）。
     *        传入后播放器直接用译文、不去读原文件 —— 这样"手动挑一份日文字幕"也能出中文。
     *
     * 换曲后自动失效，不会把上一首的字幕带到下一首。
     */
    fun setSubtitleOverride(url: String?, translatedText: String? = null) {
        val track = currentTrack()
        subtitleOverrideUrl = url
        subtitleOverrideTrackId = if (url == null) null else track?.id
        subtitleTextOverride = translatedText?.takeIf { it.isNotBlank() }
        subtitleTextOverrideTrackId = if (subtitleTextOverride == null) null else track?.id
        loadedSubtitleUrl = null
        // 只重载字幕；不再顺手 publish()（避免与 ticker 抢写 state 造成"暂无播放内容"的瞬间）
        handleTrackChange()
    }

    /** 当前播放器**正在使用**的字幕来源是不是这一份（自动匹配或手动指定都算）。 */
    fun isUsingSubtitle(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val track = currentTrack() ?: return false
        val effective = subtitleOverrideUrl.takeIf { subtitleOverrideTrackId == track.id } ?: track.subtitleUrl
        return effective == url
    }

    private fun currentTrack(): PlayableTrack? {
        val p = player ?: return null
        val idx = p.currentMediaItemIndex
        return if (idx in currentQueue.indices) currentQueue[idx] else null
    }

    private fun publish() {
        val p = player
        // 播放器短暂为空（或 mediaItemIndex 处于 INDEX_UNSET 的瞬间）时 currentTrack() 会是 null，
        // 直接写进 state 会让界面闪一下"暂无播放内容"。队列还在就沿用上一次的曲目。
        val current = currentTrack()
            ?: _uiState.value.currentTrack?.takeIf { last -> currentQueue.any { it.id == last.id } }
        val positionMs = p?.currentPosition ?: 0L
        // 持续保存最近播放位置，播放器/服务意外重建时可恢复到当前曲目与进度。
        if (p != null && p.mediaItemCount > 0 && p.currentMediaItemIndex in currentQueue.indices) {
            lastIndex = p.currentMediaItemIndex
            lastPositionMs = positionMs
        }
        val currentSubtitle = if (_uiState.value.subtitleEnabled) {
            val lines = _uiState.value.subtitleLines
            val idx = currentLrcIndex(lines, positionMs)
            if (idx >= 0) lines[idx].text else null
        } else null

        _uiState.value = _uiState.value.copy(
            currentTrack = current,
            isPlaying = p?.isPlaying == true,
            positionMs = positionMs,
            durationMs = p?.duration?.takeIf { it > 0 } ?: current?.durationMs ?: 0L,
            bufferedMs = p?.bufferedPosition ?: 0L,
            currentIndex = p?.currentMediaItemIndex ?: 0,
            queueSize = currentQueue.size,
            isBuffering = p?.playbackState == Player.STATE_BUFFERING,
            quality = currentQuality,
            currentSubtitle = currentSubtitle,
            volume = p?.volume ?: _uiState.value.volume
        )
    }

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (isActive) {
                publish()
                delay(500)
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }
}
