package io.github.zyakusen.tsukiyo.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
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
    val subtitleStatus: String? = null,
    val volume: Float = 1f
)

/**
 * 播放器核心：单例 ExoPlayer + MediaSession，负责播放、状态流与字幕。
 */
object PlayerManager {
    private const val SUBTITLE_PREFS = "tsukiyo_local_subtitles"
    private const val SUBTITLE_OVERRIDE_PREFIX = "track_"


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
                    publish()
                    handleTrackChange()
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    handlePlaybackError()
                }
            })
        }
        player = p
        // 若播放器曾被释放而队列仍在（如后台暂停后服务被回收），自动恢复队列与进度
        if (currentQueue.isNotEmpty()) {
            val idx = lastIndex.coerceIn(0, currentQueue.lastIndex)
            val pos = lastPositionMs.coerceAtLeast(0L)
            p.setMediaItems(currentQueue.map { buildMediaItem(it) }, idx, pos)
            p.prepare()
            ensureSession(context)
            startForegroundService(context)
            startTicker()
            publish()
        }
        return p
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
        startForegroundService(context)
        val items = queue.map { buildMediaItem(it) }
        p.setMediaItems(items, startIndex, 0L)
        p.prepare()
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
        if (p.isPlaying) {
            p.pause()
            publish()
            return
        }
        // 被其他应用抢占焦点或服务重建后，恢复可播放状态并沿用当前队列与进度。
        if (p.mediaItemCount == 0 && currentQueue.isNotEmpty()) {
            val index = lastIndex.coerceIn(0, currentQueue.lastIndex)
            p.setMediaItems(currentQueue.map { buildMediaItem(it) }, index, lastPositionMs.coerceAtLeast(0L))
        }
        when (p.playbackState) {
            Player.STATE_IDLE -> p.prepare()
            Player.STATE_ENDED -> p.seekToDefaultPosition()
        }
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

        // 0) 已物化的字幕文本（例如在详情页翻译好的译文）优先，且只对这一首有效
        val textOverride = subtitleTextOverride.takeIf {
            subtitleTextOverrideTrackId == track?.id && !it.isNullOrBlank()
        }
        if (textOverride != null) {
            val lines = parseSubtitle(textOverride)
            loadedSubtitleUrl = null
            _uiState.value = _uiState.value.copy(
                subtitleLines = lines,
                subtitleStatus = "字幕已加载 · " + lines.size + " 条"
            )
            return
        }

        // 手动指定的字幕优先（只对指定时那一首生效，换曲自动失效）
        val savedOverride = track?.id?.let { id ->
            appContext?.getSharedPreferences(SUBTITLE_PREFS, Context.MODE_PRIVATE)
                ?.getString("$SUBTITLE_OVERRIDE_PREFIX$id", null)
        }
        val override = subtitleOverrideUrl.takeIf { subtitleOverrideTrackId == track?.id }
        val url = override ?: savedOverride ?: track?.subtitleUrl
        if (url.isNullOrBlank()) {
            loadedSubtitleUrl = null
            _uiState.value = _uiState.value.copy(
                subtitleLines = emptyList(),
                currentSubtitle = null,
                subtitleStatus = if (track == null) null else "当前音频没有关联字幕"
            )
            return
        }
        if (url == loadedSubtitleUrl) return
        loadedSubtitleUrl = url
        _uiState.value = _uiState.value.copy(
            subtitleLines = emptyList(),
            currentSubtitle = null,
            subtitleStatus = "正在读取字幕…"
        )
        val subtitleSource = url
        scope.launch(Dispatchers.IO) {
            val readResult = runCatching {
                when {
                    subtitleSource.startsWith("file://") -> {
                        val f = java.io.File(Uri.parse(subtitleSource).path ?: "")
                        if (f.exists()) f.readText() else null
                    }
                    subtitleSource.startsWith("content://") -> {
                        val ctx = appContext ?: error("应用上下文不可用")
                        ctx.contentResolver.openInputStream(Uri.parse(subtitleSource))
                            ?.use { input -> input.readBytes().toString(Charsets.UTF_8).removePrefix("\uFEFF") }
                    }
                    else -> {
                        val req = Request.Builder().url(subtitleSource).build()
                        NetworkModule.authenticatedClient.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) resp.body?.string() else null
                        }
                    }
                }
            }
            val content = readResult.getOrNull()
            val parsed = runCatching { if (content.isNullOrBlank()) emptyList() else parseSubtitle(content) }
            val lines = parsed.getOrDefault(emptyList())
            val status = when {
                parsed.isFailure -> "字幕解析失败：" + (parsed.exceptionOrNull()?.message ?: "未知错误")
                readResult.isFailure -> "字幕读取失败：" + (readResult.exceptionOrNull()?.message ?: "未知错误")
                lines.isEmpty() -> "未识别到字幕内容，支持 LRC / SRT / VTT"
                else -> "字幕已加载 · " + lines.size + " 条"
            }
            // 避免慢速读取的上一首字幕在切歌后覆盖当前字幕。
            if (currentTrack()?.id == track?.id && loadedSubtitleUrl == subtitleSource) {
                _uiState.value = _uiState.value.copy(
                    subtitleLines = lines,
                    currentSubtitle = null,
                    subtitleStatus = status
                )
                publish()
            }
        }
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
        track?.id?.let { id ->
            appContext?.getSharedPreferences(SUBTITLE_PREFS, Context.MODE_PRIVATE)?.edit()?.apply {
                if (url.isNullOrBlank()) remove("$SUBTITLE_OVERRIDE_PREFIX$id")
                else putString("$SUBTITLE_OVERRIDE_PREFIX$id", url)
            }?.apply()
        }
        subtitleTextOverride = translatedText?.takeIf { it.isNotBlank() }
        subtitleTextOverrideTrackId = if (subtitleTextOverride == null) null else track?.id
        loadedSubtitleUrl = null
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
        val currentSubtitle = if (_uiState.value.subtitleEnabled) {
            val lines = _uiState.value.subtitleLines
            val idx = currentLrcIndex(lines, positionMs)
            lines.getOrNull(idx)
                ?.takeIf { it.endMs == null || positionMs < it.endMs }
                ?.text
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
