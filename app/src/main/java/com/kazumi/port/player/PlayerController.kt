package com.kazumi.port.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.kazumi.port.data.repository.DanmakuApi
import com.kazumi.port.data.repository.DownloadRepository
import com.kazumi.port.data.repository.SettingsManager
import com.kazumi.port.network.HttpClientFactory
import com.kazumi.port.service.VideoSourceFormat
import com.kazumi.port.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 播放器初始化参数（对应原版 PlaybackInitParams）
 */
data class PlaybackInitParams(
    val videoUrl: String,
    val offset: Int = 0,
    val isLocalPlayback: Boolean = false,
    val bangumiId: Int = 0,
    val pluginName: String = "",
    val episode: Int = 1,
    val danmakuEpisodeNumber: Int = 0,
    val episodeTitle: String = "",
    val referer: String = "",
    val httpHeaders: Map<String, String> = emptyMap(),
    val adBlockerEnabled: Boolean = false,
    val currentRoad: Int = 0,
    val coverUrl: String? = null,
    val bangumiName: String = "",
    val videoSourceFormat: VideoSourceFormat = VideoSourceFormat.AUTO
)

/**
 * 播放器状态（供 Compose 观察）
 */
data class PlayerUiState(
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val currentPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val volume: Float = 1.0f,
    val isMuted: Boolean = false,
    val errorMessage: String? = null,
    val videoUrl: String = "",
    val isLocalPlayback: Boolean = false,
    val episodeTitle: String = "",
    val bangumiName: String = "",
    val coverUrl: String? = null
)

/**
 * 媒体播放器（Media3 ExoPlayer 封装）
 *
 * 对应原版 player_controller.dart + player_playback_controller.dart 的 Kotlin 侧整合。
 * 第 7 步补强后能力：
 * - 在线 HLS / 直链 mp4（带 Referer/UA）/ 本地文件
 * - 倍速（默认列表 0.25~3.0）/ 音量 / 静音 / seek（含交互式拖拽）/ 暂停 / 播放
 * - 弹幕加载与调度（PlayerDanmakuController）
 * - 截图（Android 直接保存相册）
 * - 同步播放（Syncplay）
 * - 面板状态（比例/亮度/锁屏/控制条显隐/各类 HUD）
 */
class PlayerController(
    private val context: Context,
    private val settings: SettingsManager,
    private val downloadRepository: DownloadRepository
) {

    private val tag = "PlayerController"

    private var exoPlayer: ExoPlayer? = null

    /** 当前播放参数（用于换集/换线路） */
    @Volatile
    var currentParams: PlaybackInitParams? = null
        private set

    /** 播放速度（记住当前值，供 HUD/菜单显示） */
    @Volatile
    var playbackSpeed: Float = 1.0f
        private set

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    /** 播放结束事件计数（每次 STATE_ENDED +1，供上层实现自动连播） */
    private val _playbackEndedTick = MutableStateFlow(0)
    val playbackEndedTick: StateFlow<Int> = _playbackEndedTick.asStateFlow()

    /**
     * 当前 ExoPlayer 实例（供 Compose 观察）。
     *
     * 必须做成 StateFlow：PlayerView 绑定播放器这件事不能只靠 AndroidView 的
     * update 回调——如果 update 里读不到 Compose 状态，播放器实例从 null 变成
     * 非 null 时不会触发任何失效，表现为"有声音、能拖进度、但永远没有画面"
     * （ExoPlayer 播音频不需要 Surface，视频渲染器则因拿不到 Surface 而不初始化）。
     */
    private val _playerState = MutableStateFlow<ExoPlayer?>(null)
    val playerState: StateFlow<ExoPlayer?> = _playerState.asStateFlow()

    /** 面板状态（比例/锁屏/HUD 等） */
    private val _panelState = MutableStateFlow(PlayerPanelState())
    val panelState: StateFlow<PlayerPanelState> = _panelState.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 弹幕控制器 */
    val danmaku: PlayerDanmakuController = PlayerDanmakuController(
        danmakuApi = DanmakuApi(settings = settings),
        settings = settings,
        downloadRepository = downloadRepository,
        // 屏蔽词来自本地 danmaku_shield 表（对应原版 shieldList），每次装载弹幕时读取，改完即时生效
        shieldRulesProvider = {
            com.kazumi.port.KazumiApp.get().database.shieldDao().getAll().map { it.content }
        }
    )

    /** 截图控制器 */
    val screenshots: PlayerScreenshotController = PlayerScreenshotController(context)

    /** 同步播放控制器（须在 seeking 前声明，seeking 回调引用它） */
    val syncplay: PlayerSyncPlayController = PlayerSyncPlayController(
        settings = settings,
        bangumiIdProvider = { currentParams?.bangumiId ?: 0 },
        currentEpisodeProvider = { currentParams?.episode ?: 1 },
        currentRoadProvider = { currentParams?.currentRoad ?: 0 },
        playingProvider = { exoPlayer?.isPlaying ?: false },
        currentPositionMsProvider = { exoPlayer?.currentPosition ?: 0L },
        playerPositionMsProvider = { exoPlayer?.currentPosition ?: 0L },
        durationMsProvider = { exoPlayer?.duration?.takeIf { it > 0 } ?: 0L },
        pauseAction = { enableSync -> pause(enableSync = enableSync) },
        playAction = { enableSync -> play(enableSync = enableSync) },
        seekAction = { targetMs, enableSync -> seekTo(targetMs, enableSync = enableSync) },
        changeEpisodeAction = { _, _, _ -> }
    )

    /** seek 控制器 */
    val seeking: PlayerSeekController = PlayerSeekController(
        playerProvider = { exoPlayer },
        pauseAction = { pause(enableSync = false) },
        playAction = { play(enableSync = false) },
        onSeekCompleted = { enableSync ->
            if (syncplay.hasSession) {
                syncplay.setCurrentPosition()
                if (enableSync) syncplay.requestSync(doSeek = true)
            }
        }
    )

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _uiState.update { it.copy(isPlaying = isPlaying) }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val stateName = when (playbackState) {
                Player.STATE_IDLE -> "IDLE"
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_READY -> "READY"
                Player.STATE_ENDED -> "ENDED"
                else -> "UNKNOWN($playbackState)"
            }
            FileLogger.i(tag, "playbackState=$stateName")
            // 播放结束事件：供上层实现"自动连播"（对齐原版 autoPlayNext）
            if (playbackState == Player.STATE_ENDED) {
                _playbackEndedTick.update { it + 1 }
            }
            val loading = playbackState == Player.STATE_BUFFERING
            _uiState.update { it.copy(isLoading = loading) }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(tag, "playback error: ${error.message}", error)
            FileLogger.e(
                tag,
                "playback error: code=${error.errorCodeName}(${error.errorCode}) " +
                    "msg=${error.message} cause=${error.cause?.javaClass?.simpleName}:${error.cause?.message}"
            )
            _uiState.update {
                it.copy(
                    errorMessage = error.errorCodeName,
                    isLoading = false
                )
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (mediaItem != null) {
                _uiState.update { it.copy(durationMs = exoPlayer?.duration?.takeIf { d -> d > 0 } ?: 0L) }
            }
        }
    }

    /**
     * 渲染诊断：黑屏排查需要区分"没解码"和"解码了但没显示"，
     * onRenderedFirstFrame 只有真正出帧才会回调。
     */
    private val analyticsListener = object : AnalyticsListener {
        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            renderTimeMs: Long
        ) {
            FileLogger.i(tag, "first frame rendered: output=${output.javaClass.simpleName} renderTime=${renderTimeMs}ms")
        }

        override fun onVideoSizeChanged(eventTime: AnalyticsListener.EventTime, videoSize: VideoSize) {
            FileLogger.i(
                tag,
                "videoSize=${videoSize.width}x${videoSize.height} ratio=${videoSize.pixelWidthHeightRatio}"
            )
        }
    }

    /**
     * 初始化并开始播放
     * 对应原版 PlayerController.init()
     */
    suspend fun init(params: PlaybackInitParams): Boolean {
        release()

        currentParams = params
        _uiState.value = PlayerUiState(
            isLoading = true,
            videoUrl = params.videoUrl,
            isLocalPlayback = params.isLocalPlayback,
            episodeTitle = params.episodeTitle,
            bangumiName = params.bangumiName,
            coverUrl = params.coverUrl
        )
        _panelState.value = PlayerPanelState()

        // 读默认设置
        playbackSpeed = settings.defaultPlaySpeed().toFloat()
        _uiState.update { it.copy(playbackSpeed = playbackSpeed) }
        _panelState.value = _panelState.value.copy(
            aspectRatioMode = PlayerAspectRatio.fromStorageValue(
                settings.getInt(SettingsManager.Player.DEFAULT_ASPECT_RATIO_TYPE, 1)
            )
        )

        // 缓冲策略：对齐原版（media_kit/mpv）"几乎一次拉完"的观感。
        //
        // 原版参数：demuxer-max-bytes = 1500MB、cache-secs = 36000（约 10 小时），
        // 也就是 mpv 会非常激进地把后续内容提前拉进内存/缓存，因此极少出现"看着看着卡一下"。
        //
        // 移植版此前用 `ExoPlayer.Builder(context).build()`，即 media3 默认 DefaultLoadControl：
        // min=max=50s、起播阈值 2.5s、重缓冲 5s。实测日志（kazumi_2026-11-25）里，
        // 21:16:37 起到 21:18:33 连续 5 次 playbackState=BUFFERING（间隔 16~57 秒），
        // 就是"缓冲窗口太小 + 重缓冲门槛高"的典型表现。
        //
        // 这里把缓冲窗口拉到 2 分钟（max），起播降到 1.5s、重缓冲降到 3s，
        // 并保留 30s 回退缓冲（seek 回看不用重新请求）；同时用 setTargetBufferBytes
        // 限制总占用上限，避免长视频把内存吃穿（1500MB 是桌面 mpv 的量级，手机上不可照搬）。
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 30_000,
                /* maxBufferMs = */ 120_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 3_000
            )
            // 回退缓冲 30s：拖回去看不用重新下载；true = 保留关键帧起点
            .setBackBuffer(30_000, true)
            // 总缓冲上限 96MB：既够 2 分钟高码率，又不至于 OOM
            .setTargetBufferBytes(96 * 1024 * 1024)
            .build()

        val player = ExoPlayer.Builder(context).setLoadControl(loadControl).build().apply {
            addListener(playerListener)
            addAnalyticsListener(analyticsListener)
            setPlayWhenReady(true)
            repeatMode = Player.REPEAT_MODE_OFF
            playbackParameters = androidx.media3.common.PlaybackParameters(playbackSpeed)
            // 音量完全交给系统媒体音量（STREAM_MUSIC）控制，ExoPlayer 内部固定 1.0
            volume = 1.0f
        }
        exoPlayer = player
        _playerState.value = player

        // 恢复记住的音量/静音（对齐原版 player_controller.dart init：
        // 应用 defaultVolume + playerMuted）。仅当用户明确改过默认音量或
        // 上次处于静音时才恢复，避免默认值(100%/未静音)每次强制覆盖系统音量。
        runCatching {
            val storedMuted = settings.getBoolean(SettingsManager.Player.PLAYER_MUTED, false)
            val storedVolume = settings.getDouble(SettingsManager.Player.DEFAULT_VOLUME, 100.0)
            val am = audioManager
            if (storedMuted && am != null) {
                val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                if (max > 0) {
                    memoryVolume = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                    am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 0, 0)
                }
            } else if (storedVolume != 100.0 && storedVolume > 0f) {
                setSystemVolume((storedVolume / 100.0).toFloat())
            }
        }

        return try {
            val mediaSource = buildMediaSource(params)
            FileLogger.i(
                tag,
                "init: url=${params.videoUrl.take(160)} format=${params.videoSourceFormat} " +
                    "offset=${params.offset} local=${params.isLocalPlayback} " +
                    "mediaSource=${mediaSource.javaClass.simpleName}"
            )
            player.setMediaSource(mediaSource)
            player.prepare()
            if (params.offset > 0) {
                player.seekTo(params.offset * 1000L)
            }
            player.play()
            _uiState.update { it.copy(isLoading = false) }
            true
        } catch (e: Exception) {
            Log.w(tag, "failed to init playback: ${e.message}")
            _uiState.update {
                it.copy(
                    isLoading = false,
                    errorMessage = e.message
                )
            }
            false
        }
    }

    private fun buildMediaSource(params: PlaybackInitParams): MediaSource {
        val url = params.videoUrl
        val dataSourceFactory = buildHttpDataSourceFactory(params)

        // 本地文件：统一走 Progressive（ExoPlayer 自动识别容器）
        if (params.isLocalPlayback || url.startsWith("/") || url.startsWith("file://")) {
            val localUri = if (url.startsWith("file://")) Uri.parse(url) else Uri.fromFile(java.io.File(url))
            return ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(localUri))
        }

        val uri = Uri.parse(url)
        val mediaItem = MediaItem.Builder()
            .setUri(uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(params.episodeTitle.ifEmpty { params.bangumiName })
                    .setArtist(params.bangumiName)
                    .build()
            )
            .build()

        // 显式指定的格式优先（规则解析时已知 HLS），否则交给 DefaultMediaSourceFactory
        // 按内容自动探测（HLS/DASH/MP4 等），不再手搓 .m3u8 后缀判断——
        // 原版 media_kit 也是自动探测，手搓后缀正是 PARSING_CONTAINER_UNSUPPORTED 的根因。
        return when (params.videoSourceFormat) {
            VideoSourceFormat.HLS ->
                HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
            VideoSourceFormat.AUTO -> {
                val factory = DefaultMediaSourceFactory(context)
                    .setDataSourceFactory(dataSourceFactory)
                factory.createMediaSource(mediaItem)
            }
        }
    }

    private fun buildHttpDataSourceFactory(params: PlaybackInitParams): HttpDataSource.Factory {
        // 播放器网络复用全局 OkHttp（media3-datasource-okhttp 标准桥接）：
        // 自动带随机浏览器 UA + 代理设置 + 连接复用，与原版一致性最高
        //（原版 media_kit 也走应用网络栈：随机 UA + http-proxy）。
        // 播放器拉流使用宽松 TLS client：视频 CDN 证书链五花八门（如 v5.ppqrrs.com），
        // 严格校验会报 Trust anchor not found → ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        // （官方 Kazumi 聚合播放器同样不校验证书）。仅播放器拉流走 lenient，全局请求不受影响。
        val factory = OkHttpDataSource.Factory(HttpClientFactory.getLenientClient())
        // 注意：setDefaultRequestProperties 是"整体替换"而不是合并，
        // 以前在循环里逐个 set 会让最终只剩最后一个头（UA 或 Referer 被丢掉）。
        val headers = LinkedHashMap<String, String>()
        headers.putAll(params.httpHeaders)
        if (params.referer.isNotBlank() &&
            headers.keys.none { it.equals("referer", ignoreCase = true) }
        ) {
            headers["referer"] = params.referer
        }
        if (headers.isNotEmpty()) {
            factory.setDefaultRequestProperties(headers)
        }
        FileLogger.i(tag, "http headers=${headers.keys.joinToString(",")}")
        return factory
    }

    // ------------------------------------------------------------------
    // 播放控制
    // ------------------------------------------------------------------

    fun play(enableSync: Boolean = true) {
        val player = exoPlayer ?: return
        // 注意：这里不能改弹幕开关。旧代码在 play()/pause() 里强制 setDanmakuEnabled(true/false)，
        // 会把用户手动关掉的弹幕在恢复播放时又打开，也会在暂停时把弹幕整层清空。
        player.play()
        _uiState.update { it.copy(isPlaying = true) }
        if (syncplay.hasSession && enableSync) {
            syncplay.setCurrentPosition()
            syncplay.requestSync()
        }
    }

    fun pause(enableSync: Boolean = true) {
        val player = exoPlayer ?: return
        // 同上：暂停不改变弹幕开关，否则暂停一次弹幕就被永久关掉
        player.pause()
        _uiState.update { it.copy(isPlaying = false) }
        if (syncplay.hasSession && enableSync) {
            syncplay.setCurrentPosition()
            syncplay.requestSync()
        }
    }

    fun playOrPause() {
        val player = exoPlayer ?: return
        // 用播放意图（playWhenReady）判断而不是 isPlaying()：
        // 缓冲期 isPlaying()=false 但实际在缓冲，此时点暂停应真正暂停，
        // 用 isPlaying() 判断会误调 play()（保持缓冲不断，用户以为按钮坏了）。
        if (player.playWhenReady) pause() else play()
    }

    fun seekTo(positionMs: Long, enableSync: Boolean = true) {
        seeking.seekTo(positionMs, enableSync = enableSync)
    }

    fun seekBy(offsetMs: Long, enableSync: Boolean = true) {
        seeking.seekBy(offsetMs, enableSync = enableSync)
    }

    fun setPlaybackSpeed(speed: Float) {
        playbackSpeed = speed
        exoPlayer?.playbackParameters = androidx.media3.common.PlaybackParameters(speed)
        _uiState.update { it.copy(playbackSpeed = speed) }
        // 弹幕跟随倍速由渲染层读取
        scope.launch { danmaku.danmakuDurationForSpeed(speed) }
    }

    fun setVolume(volume: Float) {
        val player = exoPlayer ?: return
        player.volume = volume.coerceIn(0f, 1f)
        _uiState.update {
            it.copy(
                volume = player.volume,
                isMuted = player.volume == 0f
            )
        }
    }

    // ---- 系统媒体音量（STREAM_MUSIC）----
    // 用户要求：作为安卓原生应用应调系统接口调真正的媒体音量，而不是只调视频内音量。
    // ExoPlayer volume 固定 1.0（不参与控制），音量完全由 AudioManager 的媒体音量决定。

    private val audioManager: android.media.AudioManager? get() =
        context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager

    /** 系统媒体音量 0f..1f（STREAM_MUSIC） */
    fun systemVolume(): Float {
        val am = audioManager ?: return 0f
        val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        if (max <= 0) return 0f
        return am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).toFloat() / max.toFloat()
    }

    /** 设置系统媒体音量（0f..1f），STREAM_MUSIC */
    fun setSystemVolume(volume: Float) {
        val am = audioManager ?: return
        val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        if (max <= 0) return
        val level = (volume.coerceIn(0f, 1f) * max).toInt()
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, level, 0)
        _uiState.update {
            it.copy(
                volume = systemVolume(),
                isMuted = systemVolume() == 0f
            )
        }
        // 持久化默认音量（对齐原版 player_controller.dart setVolume：写入 defaultVolume）
        scope.launch {
            settings.setDouble(SettingsManager.Player.DEFAULT_VOLUME, systemVolume().toDouble())
        }
    }

    /** 静音状态持久化（playerMuted） */
    private fun persistMuted(muted: Boolean) {
        scope.launch {
            settings.setBoolean(SettingsManager.Player.PLAYER_MUTED, muted)
        }
    }

    /** 切换系统媒体音量静音（记忆原音量，取消静音时恢复） */
    fun toggleSystemMute() {
        val am = audioManager ?: return
        val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        if (max <= 0) return
        val cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        if (cur == 0) {
            // 取消静音：恢复上次音量（memory 不存在时用 max/2）
            val restore = if (memoryVolume > 0) memoryVolume else max / 2
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, restore, 0)
            persistMuted(false)
        } else {
            memoryVolume = cur
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 0, 0)
            persistMuted(true)
        }
        _uiState.update {
            it.copy(
                volume = systemVolume(),
                isMuted = systemVolume() == 0f
            )
        }
    }

    /** 静音前记住的音量（取消静音恢复用） */
    private var memoryVolume: Int = 0

    /** 当前播放位置（ms），由 Compose 轮询或 Listener 驱动 */
    fun currentPosition(): Long = exoPlayer?.currentPosition ?: 0L

    fun duration(): Long = exoPlayer?.duration ?: 0L

    fun isPlaying(): Boolean = exoPlayer?.isPlaying ?: false

    /**
     * 用户是否"想播放"（播放意图，对应 ExoPlayer.playWhenReady）。
     * 与 isPlaying() 的区别：缓冲期（STATE_BUFFERING）playWhenReady=true 而 isPlaying=false。
     * 手势 seek 恢复播放必须用意图判断，否则缓冲期轻轻一滑就被永久卡在暂停。
     */
    fun wantsToPlay(): Boolean = exoPlayer?.playWhenReady ?: false

    /** 暴露 ExoPlayer 给 Compose AndroidView（PlayerView.player 赋值用） */
    fun exoPlayerCompat(): ExoPlayer? = exoPlayer

    /**
     * 播放位置（ms），独立于 uiState 高频更新。
     *
     * 拆出来的原因：进度每 200ms 采样一次，若写进 uiState（data class），每次 copy 都会
     * 产生新实例 → 播放页顶层 collectAsState 每 200ms 整页重组一次。实测日志里
     * "PlayerPage 组合开始" 在 14 秒内刷了约 30 次，播放开始几秒（解析+弹幕装载叠加）
     * CPU 明显飙高，明显卡顿。单独用 StateFlow 后只有真正需要进度的小组件重组。
     */
    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    /**
     * 已缓冲位置（ms），与 [positionMs] 同频采样。
     *
     * 用途：底部进度条要画"缓冲段"（对齐原版 player_progress_bar.dart 的 buffered 参数）。
     * 同样独立成 StateFlow 而不放进 uiState，避免每 200ms 产出新 uiState 触发整页重组。
     */
    private val _bufferedMs = MutableStateFlow(0L)
    val bufferedMs: StateFlow<Long> = _bufferedMs.asStateFlow()

    /**
     * 定时刷新进度（供 Compose LaunchedEffect 调用）
     *
     * 只写独立 positionMs；uiState.durationMs 仅在真正变化时才更新，
     * 避免每 200ms 产出一个新 uiState 实例触发整页重组。
     */
    suspend fun tickProgress() {
        val player = exoPlayer ?: return
        _positionMs.value = player.currentPosition
        // 已缓冲位置：进度条画缓冲段用。bufferedPosition 恒 >= currentPosition，
        // 但拖动/换集瞬间可能短暂读到旧值，这里不做额外校验（绘制侧会 clamp）。
        _bufferedMs.value = player.bufferedPosition
        // ExoPlayer 在时长未知/直播流时 duration 返回 C.TIME_UNSET（Long.MIN_VALUE），
        // 直接写入会让底部进度与 HUD 显示成垃圾值，统一过滤为 0。
        val duration = player.duration.takeIf { d -> d > 0 } ?: 0L
        // 用原子 update（而非 读旧值→写 copy）：播放器回调（isPlaying/loading 等）也在
        // 并发更新 uiState，若先读再写会基于过期快照 copy，丢掉对方的同帧更新。
        _uiState.update {
            if (it.durationMs != duration) it.copy(durationMs = duration) else it
        }
    }

    // ------------------------------------------------------------------
    // 面板控制
    // ------------------------------------------------------------------

    fun setPanel(transform: (PlayerPanelState) -> PlayerPanelState) {
        _panelState.update(transform)
    }

    fun setAspectRatio(mode: PlayerAspectRatio) {
        _panelState.update { it.copy(aspectRatioMode = mode) }
    }

    fun setBrightness(value: Double) {
        _panelState.update { it.copy(brightness = value.coerceIn(0.0, 1.0)) }
    }

    fun toggleLockPanel() {
        _panelState.update { it.copy(lockPanel = !it.lockPanel) }
    }

    fun setShowVideoController(show: Boolean) {
        _panelState.update { it.copy(showVideoController = show) }
    }

    // ------------------------------------------------------------------
    // 弹幕
    // ------------------------------------------------------------------

    /** 加载当前剧集弹幕（对应原版 fetchDanmaku）
     *  @param bangumiName 可选：补取的番剧名（在线播放 init 时可能还没拿到名字，
     *  补名后重试时传入覆盖 currentParams 里的空快照，供标题兜底匹配）
     */
    suspend fun fetchDanmaku(
        bangumiName: String? = null,
        forceReload: Boolean = false
    ): PlayerDanmakuController.DanmakuLoadResult {
        val params = currentParams ?: return PlayerDanmakuController.DanmakuLoadResult.failed(0)
        // 走完整的串行 + 幂等装载入口：清空/取数/写入在同一把锁内完成。
        // 旧实现是 beginDanmakuLoad() → fetchDanmaku() → applyDanmakuLoad() 三步分别调用，
        // 播放页的两处调用（首轮装载 / 补名重载）会交错成 clear→clear→add→add，
        // 同一秒的 bucket 被追加两遍，屏幕上表现为同一条弹幕出现两次。
        val result = danmaku.loadDanmakuAndApply(
            bangumiId = params.bangumiId,
            pluginName = params.pluginName,
            episode = params.episode,
            isLocalPlayback = params.isLocalPlayback,
            bangumiName = bangumiName ?: params.bangumiName,
            forceReload = forceReload
        )
        FileLogger.i(
            "Danmaku",
            "装载完成 status=${result.status} count=${result.danmakus.size} bangumi=${params.bangumiId} ep=${params.episode}"
        )
        return result
    }

    // ------------------------------------------------------------------
    // 同步播放
    // ------------------------------------------------------------------

    fun createSyncPlayRoom(room: String, username: String) {
        scope.launch {
            val ok = syncplay.createRoom(room, username)
            if (ok) {
                syncplay.setPlayingBangumi()
            }
        }
    }

    fun exitSyncPlayRoom() {
        syncplay.exitRoom()
    }

    fun sendSyncPlayChatMessage(message: String) {
        syncplay.sendChatMessage(message)
    }

    // ------------------------------------------------------------------
    // 截图
    // ------------------------------------------------------------------

    /** 截图并保存到相册（Android 路径） */
    suspend fun captureScreenshot(captureBitmap: () -> android.graphics.Bitmap?): Boolean =
        screenshots.captureAndSave(captureBitmap)

    // ------------------------------------------------------------------
    // 释放资源
    // ------------------------------------------------------------------

    /** 释放资源 */
    fun release() {
        val player = exoPlayer
        if (player != null) {
            player.removeListener(playerListener)
            player.release()
        }
        exoPlayer = null
        _playerState.value = null
        _uiState.value = PlayerUiState()
        _panelState.value = PlayerPanelState()
    }

    /** 彻底销毁（页面退出） */
    fun dispose() {
        release()
        syncplay.dispose()
        scope.cancel()
    }
}