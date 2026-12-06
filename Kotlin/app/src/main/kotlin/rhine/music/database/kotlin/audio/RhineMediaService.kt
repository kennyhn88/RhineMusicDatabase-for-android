package rhine.music.database.kotlin.audio

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import okhttp3.OkHttpClient
import rhine.music.database.kotlin.MainActivity
import java.io.File

/**
 * 纯 Kotlin Media3 后台音频与系统媒体会话服务。
 * 统一承载 ExoPlayer + FadeAudioProcessor，自动注册系统通知栏、锁屏卡片及蓝牙线控；
 * 并提供进程级音频流缓存（SimpleCache + LRU 淘汰）。
 */
@OptIn(UnstableApi::class)
class RhineMediaService : MediaSessionService() {
    companion object {
        val fadeProcessor = FadeAudioProcessor()

        /** 系统媒体按键「下一首」回调（由 RhineAudioPlayer 注册）。 */
        @Volatile
        var onNextRequested: (() -> Unit)? = null

        /** 系统媒体按键「上一首」回调（由 RhineAudioPlayer 注册）。 */
        @Volatile
        var onPrevRequested: (() -> Unit)? = null

        /**
         * 最近一次「准备播放」的时刻（毫秒）。
         * 界面启动时用它判断遗留播放是否早于界面销毁：早于才停，晚于（通知栏新起）不动。
         */
        @Volatile
        var lastPlayReadyAtMs: Long = 0L

        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * 界面启动时调用：若服务里还留着「界面关闭之前就在播」的播放，直接暂停（带淡出）。
         *
         * 走服务侧而不是界面侧媒体控制器：控制器的曲目数与播放意图是异步同步的，
         * 界面刚连上时常常还读不到真实状态。返回是否真的下了暂停。
         */
        fun pauseLegacyPlayback(uiDestroyedAtMs: Long): Boolean {
            val service = activeService
            val player = service?.mediaSession?.player
            val playing = player?.let { runCatching { it.mediaItemCount > 0 && it.playWhenReady }.getOrDefault(false) } ?: false
            Log.i(
                "RhineStartup",
                "legacyPlayback service=${service != null} player=${player != null} playing=$playing " +
                    "playReadyAt=$lastPlayReadyAtMs uiDestroyedAt=$uiDestroyedAtMs",
            )
            if (service == null || player == null) return false
            if (!playing) return false
            if (lastPlayReadyAtMs !in 1..uiDestroyedAtMs) return false
            mainHandler.post {
                fadeProcessor.triggerFadeOut(160L)
                mainHandler.postDelayed({
                    runCatching { service.mediaSession?.player?.pause() }
                }, 180L)
            }
            return true
        }

        const val USER_AGENT = "RhineMusicDatabase-Kotlin/1.3.30"
        const val DEFAULT_CACHE_LIMIT_MB = 512

        private const val PREFS_NAME = "rhine_kotlin_settings"
        private const val KEY_CACHE_LIMIT_MB = "audio_cache_limit_mb"
        private const val KEY_AUDIO_OUTPUT_POLICY = "audio_output_policy"
        private const val POLICY_SOURCE = "source"

        /**
         * 「输出格式」偏好：source = 保留源格式（设备完整支持时原样提交浮点/高解析源格式，否则协商回退），
         * 其余按当前系统混音格式提交。音频汇在播放器创建时定型，因此切换后需重启播放服务才生效。
         */
        fun preferSourceFormat(context: Context): Boolean {
            return try {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_AUDIO_OUTPUT_POLICY, "system") == POLICY_SOURCE
            } catch (e: Throwable) {
                false
            }
        }
        private const val CACHE_DIR_NAME = "audio"

        private val cacheLock = Any()

        /** 进程级共享缓存实例。 */
        @Volatile
        private var audioCache: SimpleCache? = null

        /** 当前缓存实例对应的上限（MiB）。 */
        @Volatile
        private var cacheLimitMb = 0

        @Volatile
        private var activeService: RhineMediaService? = null

        /** 缓存占用字节数。 */
        fun cacheSizeBytes(): Long {
            val cache = audioCache ?: return 0L
            return try {
                cache.keys.sumOf { key -> cache.getCachedBytes(key, 0L, Long.MAX_VALUE) }
            } catch (e: Throwable) {
                0L
            }
        }

        /** 清空缓存内容（不释放缓存实例，避免打断正在进行的播放）。 */
        fun clearCache() {
            val cache = audioCache ?: return
            try {
                cache.keys.toList().forEach { key ->
                    runCatching { cache.removeResource(key) }
                }
            } catch (e: Throwable) {
                // 忽略清理异常
            }
        }

        /** 指定 URL 是否已完整缓存。 */
        fun isCached(url: String): Boolean {
            if (url.isBlank()) return false
            val cache = audioCache ?: return false
            return try {
                val cachedLength = cache.getCachedLength(url, 0L, Long.MAX_VALUE)
                if (cachedLength <= 0L) return false
                val contentLength = cache.getContentMetadata(url)
                    .get(ContentMetadata.KEY_CONTENT_LENGTH, -1L)
                if (contentLength > 0L) cachedLength >= contentLength else cachedLength > 0L
            } catch (e: Throwable) {
                false
            }
        }

        /**
         * 持久化缓存上限并尽量即时生效。
         * 仅当服务未运行或播放器空闲时重建缓存；否则留待下次创建服务时生效。
         *
         * 注意：CacheDataSource.Factory.setCache 不接受 null（内部 checkNotNull），
         * 因此「关闭缓存」不是靠解绑缓存工厂，而是把播放器的数据源工厂整体换回
         * 直连上游（见 DefaultMediaSourceFactory.setDataSourceFactory）。
         */
        fun applyCacheLimit(context: Context, limitMb: Int) {
            val allowed = normalizeCacheLimitMb(limitMb)
            persistCacheLimitMb(context, allowed)
            val service = activeService ?: return
            if (!service.isPlayerIdle()) return
            service.rebuildDataSourceFactory(context)
        }

        /**
         * 按当前上限建立数据源工厂；缓存不可用或上限为 0 时退回直连上游。
         * 重建缓存会释放旧实例，因此调用方必须确保播放器空闲。
         */
        internal fun createDataSourceFactory(
            context: Context,
            upstream: DataSource.Factory,
        ): DataSource.Factory {
            val limit = readCacheLimitMb(context)
            synchronized(cacheLock) {
                if (limit <= 0) {
                    releaseCacheLocked()
                    return upstream
                }
                val cache = ensureCacheLocked(context, limit) ?: return upstream
                return CacheDataSource.Factory()
                    .setCache(cache)
                    .setUpstreamDataSourceFactory(upstream)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            }
        }

        private fun ensureCacheLocked(context: Context, limitMb: Int): SimpleCache? {
            val existing = audioCache
            if (existing != null && cacheLimitMb == limitMb) return existing
            releaseCacheLocked()
            val created = runCatching { createCacheLocked(context, limitMb) }.getOrNull() ?: return null
            audioCache = created
            cacheLimitMb = limitMb
            return created
        }

        private fun createCacheLocked(context: Context, limitMb: Int): SimpleCache {
            val dir = File(context.cacheDir, CACHE_DIR_NAME)
            if (!dir.exists()) dir.mkdirs()
            val evictor = LeastRecentlyUsedCacheEvictor(limitMb.toLong() * 1024L * 1024L)
            return SimpleCache(dir, evictor, StandaloneDatabaseProvider(context))
        }

        private fun releaseCacheLocked() {
            val cache = audioCache ?: return
            audioCache = null
            cacheLimitMb = 0
            runCatching { cache.release() }
        }

        private fun readCacheLimitMb(context: Context): Int {
            return try {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getInt(KEY_CACHE_LIMIT_MB, DEFAULT_CACHE_LIMIT_MB)
            } catch (e: Throwable) {
                DEFAULT_CACHE_LIMIT_MB
            }
        }

        private fun persistCacheLimitMb(context: Context, limitMb: Int) {
            try {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_CACHE_LIMIT_MB, limitMb)
                    .apply()
            } catch (e: Throwable) {
                // 忽略持久化异常
            }
        }

        /** 归一化到允许档位：0 / 256 / 512 / 1024 / 2048。 */
        private fun normalizeCacheLimitMb(limitMb: Int): Int = when {
            limitMb <= 0 -> 0
            limitMb < 256 -> 256
            limitMb < 512 -> 512
            limitMb < 1024 -> 1024
            else -> 2048
        }
    }

    private var mediaSession: MediaSession? = null
    private var exoPlayer: ExoPlayer? = null
    private var upstreamDataSourceFactory: DataSource.Factory? = null
    private var mediaSourceFactory: DefaultMediaSourceFactory? = null

    override fun onCreate() {
        super.onCreate()
        activeService = this

        val preferSource = preferSourceFormat(this)
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(fadeProcessor))
                    // system：按系统混音格式（16-bit）提交；source：允许浮点输出，设备不支持时由 ExoPlayer 协商回退
                    .setEnableFloatOutput(preferSource)
                    .build()
            }
        }

        val okHttp = OkHttpClient.Builder().build()
        val httpFactory = OkHttpDataSource.Factory(okHttp)
            .setUserAgent(USER_AGENT)
        // DefaultDataSource 负责 file/content/asset 等非 http 协议，http(s) 走缓存包装。
        val upstream = DefaultDataSource.Factory(this, httpFactory)
        upstreamDataSourceFactory = upstream
        val dataSourceFactory = createDataSourceFactory(this, upstream)

        val sourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        mediaSourceFactory = sourceFactory

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(sourceFactory)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) lastPlayReadyAtMs = System.currentTimeMillis()
            }
        })

        val forwarding = RhineForwardingPlayer(exo)
        exoPlayer = exo

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        mediaSession = MediaSession.Builder(this, forwarding)
            .setSessionActivity(sessionActivity)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val current = mediaSession?.player
        if (current == null || !current.playWhenReady || current.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        val session = mediaSession
        mediaSession = null
        if (session != null) {
            runCatching { session.player.release() }
            runCatching { session.release() }
        }
        mediaSourceFactory = null
        upstreamDataSourceFactory = null
        exoPlayer = null
        activeService = null
        super.onDestroy()
    }

    /** 播放器是否空闲（无播放、无缓冲）；只有空闲时才允许重建缓存。 */
    internal fun isPlayerIdle(): Boolean {
        val current = exoPlayer ?: return true
        if (current.mediaItemCount > 0 &&
            (current.isPlaying || current.playbackState == Player.STATE_BUFFERING)
        ) {
            return false
        }
        return true
    }

    /** 缓存上限变化后重新指向数据源工厂（调用方须保证播放器空闲）。 */
    internal fun rebuildDataSourceFactory(context: Context) {
        val upstream = upstreamDataSourceFactory ?: return
        val factory = runCatching { createDataSourceFactory(context, upstream) }.getOrNull() ?: return
        runCatching { mediaSourceFactory?.setDataSourceFactory(factory) }
    }

    /**
     * 包装 ExoPlayer：向系统暴露「上一首 / 下一首」命令，
     * 并把 seekToNext / seekToPrevious 路由到宿主回调（系统媒体按键、通知栏按钮）。
     *
     * Media3 的 DefaultMediaNotificationProvider 依据 player.getAvailableCommands()
     * 决定通知栏是否显示上一首/下一首按钮，因此这里必须补齐对应命令。
     */
    private inner class RhineForwardingPlayer(player: Player) : ForwardingPlayer(player) {

        override fun getAvailableCommands(): Player.Commands {
            return Player.Commands.Builder()
                .addAll(super.getAvailableCommands())
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .build()
        }

        override fun hasNext(): Boolean {
            return RhineMediaService.onNextRequested != null || super.hasNext()
        }

        override fun seekToNext() {
            val callback = RhineMediaService.onNextRequested
            if (callback != null) callback.invoke() else super.seekToNext()
        }

        override fun seekToNextMediaItem() {
            val callback = RhineMediaService.onNextRequested
            if (callback != null) callback.invoke() else super.seekToNextMediaItem()
        }

        override fun seekToPrevious() {
            val callback = RhineMediaService.onPrevRequested
            if (callback != null) callback.invoke() else super.seekToPrevious()
        }

        override fun seekToPreviousMediaItem() {
            val callback = RhineMediaService.onPrevRequested
            if (callback != null) callback.invoke() else super.seekToPreviousMediaItem()
        }
    }
}
