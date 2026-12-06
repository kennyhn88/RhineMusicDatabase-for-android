package rhine.music.database.kotlin

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import rhine.music.database.kotlin.audio.RhineAudioPlayer
import rhine.music.database.kotlin.audio.RhineMediaService
import rhine.music.database.kotlin.audio.UiSoundFeedback
import rhine.music.database.kotlin.data.LyricOffsetStore
import rhine.music.database.kotlin.data.LyricsCacheStore
import rhine.music.database.kotlin.data.PlaybackSession
import rhine.music.database.kotlin.data.RhineAppSettings
import rhine.music.database.kotlin.data.RhineHistoryStore
import rhine.music.database.kotlin.data.RhineSessionStore
import rhine.music.database.kotlin.data.RhineSettingsStore
import rhine.music.database.kotlin.data.SessionTrack
import rhine.music.database.kotlin.data.UpdateChecker
import rhine.music.database.kotlin.data.toMusicTrack
import rhine.music.database.kotlin.data.toSessionTrack
import rhine.music.database.kotlin.protocol.AaMode
import rhine.music.database.kotlin.protocol.AnimationSpeed
import rhine.music.database.kotlin.protocol.ArchiveLane2Mode
import rhine.music.database.kotlin.protocol.ArchiveLane3Mode
import rhine.music.database.kotlin.protocol.AudioOutputPolicy
import rhine.music.database.kotlin.protocol.BodianApiClient
import rhine.music.database.kotlin.protocol.CdDetailScope
import rhine.music.database.kotlin.protocol.KugouApiClient
import rhine.music.database.kotlin.protocol.LocalMediaScanner
import rhine.music.database.kotlin.protocol.LyricDocument
import rhine.music.database.kotlin.protocol.LyricsParser
import rhine.music.database.kotlin.protocol.MotionMode
import rhine.music.database.kotlin.protocol.MusicAlbum
import rhine.music.database.kotlin.protocol.MusicArtist
import rhine.music.database.kotlin.protocol.MusicComment
import rhine.music.database.kotlin.protocol.MusicPlatform
import rhine.music.database.kotlin.protocol.MusicPlaylistSummary
import rhine.music.database.kotlin.protocol.MusicSource
import rhine.music.database.kotlin.protocol.MusicTrack
import rhine.music.database.kotlin.protocol.NeteaseApiClient
import rhine.music.database.kotlin.protocol.NeteaseCrypto
import rhine.music.database.kotlin.protocol.QqMusicApiClient
import rhine.music.database.kotlin.protocol.SearchResult
import rhine.music.database.kotlin.protocol.SearchType
import rhine.music.database.kotlin.protocol.SirenApiClient
import rhine.music.database.kotlin.protocol.SinglePlayMode
import rhine.music.database.kotlin.protocol.SoundQuality
import rhine.music.database.kotlin.protocol.ThemeMode
import rhine.music.database.kotlin.scene3d.OpticalArchiveGlView
import rhine.music.database.kotlin.scene3d.OpticalSceneController
import rhine.music.database.kotlin.scene3d.SceneColumnSpec
import rhine.music.database.kotlin.ui.AlbumOverlay
import rhine.music.database.kotlin.ui.ArchiveScreen
import rhine.music.database.kotlin.ui.ArchiveSlotKey
import rhine.music.database.kotlin.ui.ArchiveTabSlot
import rhine.music.database.kotlin.ui.ArtistOverlay
import rhine.music.database.kotlin.ui.BottomPlayerAndNav
import rhine.music.database.kotlin.ui.CommentsOverlay
import rhine.music.database.kotlin.ui.DetailSheet
import rhine.music.database.kotlin.ui.LyricsPage
import rhine.music.database.kotlin.ui.DiscoverScreen
import rhine.music.database.kotlin.ui.MainNavTab
import rhine.music.database.kotlin.ui.PerformanceHudCard
import rhine.music.database.kotlin.ui.PlatformLoginOverlay
import rhine.music.database.kotlin.ui.PlatformPickerOverlay
import rhine.music.database.kotlin.ui.PlaybackMode
import rhine.music.database.kotlin.ui.PlaylistManagerOverlay
import rhine.music.database.kotlin.ui.PlaylistPickerOverlay
import rhine.music.database.kotlin.ui.QueueOverlay
import rhine.music.database.kotlin.ui.RhineColors
import rhine.music.database.kotlin.ui.BootOverlay
import rhine.music.database.kotlin.ui.RhineFonts
import rhine.music.database.kotlin.ui.SearchScreen
import rhine.music.database.kotlin.ui.SettingsCallbacks
import rhine.music.database.kotlin.ui.SettingsScreen
import rhine.music.database.kotlin.ui.buildArchiveTabs
import kotlin.random.Random

class MainActivity : ComponentActivity() {
    /** 3D 机架视图（由 Compose 树注册）：随界面生命周期暂停 / 恢复渲染线程。 */
    private var archiveGlView: OpticalArchiveGlView? = null

    /** 界面是否处于前台（onResume 之后、onPause 之前）；后台时轮询循环据此休眠。 */
    @Volatile
    private var uiResumed = false

    internal fun attachArchiveGlView(view: OpticalArchiveGlView?) {
        archiveGlView = view
    }

    internal val isUiResumed: Boolean get() = uiResumed

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // 「启动时不要默认继续播放」：是否算启动要等旧界面实例销毁后才能判定，
        // 判定放在 RhineDatabaseApp 的启动 effect 里（先建后拆的顺序下 onCreate 会早于旧实例的 onDestroy）。
        val liveBefore = uiLiveInstances
        uiLiveInstances = liveBefore + 1
        Log.i("RhineStartup", "onCreate liveBefore=$liveBefore live=$uiLiveInstances")
        val regularTf = android.graphics.Typeface.createFromAsset(assets, "RhineMiSans-regular.otf")
        val demiboldTf = android.graphics.Typeface.createFromAsset(assets, "RhineMiSans-demibold.otf")
        val boldTf = android.graphics.Typeface.createFromAsset(assets, "RhineMiSans-bold.otf")
        val fonts = RhineFonts(
            regular = FontFamily(androidx.compose.ui.text.font.Typeface(regularTf)),
            demibold = FontFamily(androidx.compose.ui.text.font.Typeface(demiboldTf)),
            bold = FontFamily(androidx.compose.ui.text.font.Typeface(boldTf)),
        )

        setContent {
            RhineDatabaseApp(fonts = fonts)
        }
    }

    override fun onResume() {
        super.onResume()
        uiResumed = true
        archiveGlView?.onResume()
    }

    override fun onPause() {
        uiResumed = false
        // 后台不再渲染 3D 机架：GLSurfaceView 暂停渲染线程，回到前台再恢复。
        archiveGlView?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        Log.i("RhineStartup", "onDestroy changing=$isChangingConfigurations")
        if (!isChangingConfigurations) {
            uiLiveInstances = (uiLiveInstances - 1).coerceAtLeast(0)
            uiDestroyedAtMs = System.currentTimeMillis()
            uiDestroyWasConfigChange = false
        } else {
            uiDestroyWasConfigChange = true
        }
        archiveGlView = null
        super.onDestroy()
    }

    internal companion object {
        /** 进程内存活的界面实例数（判断这次算不算「启动」）。 */
        @Volatile
        var uiLiveInstances = 0

        /** 界面最近一次被真正销毁的时刻（毫秒）；与服务的「准备播放」时刻比较。 */
        @Volatile
        var uiDestroyedAtMs = 0L

        /** 最近一次销毁是否只是配置变更（旋转等）：配置变更不算「退出界面」。 */
        @Volatile
        var uiDestroyWasConfigChange = false
    }
}

@Composable
private fun RhineDatabaseApp(fonts: RhineFonts) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    val settingsStore = remember { RhineSettingsStore(context) }
    var settings by remember { mutableStateOf(settingsStore.load()) }
    val systemDark = isSystemInDarkTheme()
    val effectiveDark = remember(settings.themeMode, settings.isDark, systemDark) {
        settings.resolveDark(systemDark)
    }

    val controller = remember {
        OpticalSceneController().apply { setThemeDark(effectiveDark) }
    }
    val audioPlayer = remember { RhineAudioPlayer(context) }
    val sirenClient = remember { SirenApiClient() }
    val neteaseClient = remember {
        NeteaseApiClient().apply {
            if (settings.neteaseCookie.isNotBlank()) setCookieString(settings.neteaseCookie)
        }
    }
    val qqClient = remember {
        QqMusicApiClient().apply {
            if (settings.qqCookie.isNotBlank()) setCredentialCookie(settings.qqCookie)
        }
    }
    val kugouClient = remember {
        KugouApiClient().apply {
            if (settings.kugouCookie.isNotBlank()) setCredentialCookie(settings.kugouCookie)
        }
    }
    val bodianClient = remember {
        BodianApiClient().apply {
            if (settings.bodianCookie.isNotBlank()) setCredentialString(settings.bodianCookie)
        }
    }
    val localScanner = remember { LocalMediaScanner(context) }
    val coverHttp = remember { OkHttpClient() }
    val sessionStore = remember { RhineSessionStore(context) }
    val historyStore = remember { RhineHistoryStore(context) }
    val lyricsCache = remember { LyricsCacheStore(context) }
    val lyricOffsetStore = remember { LyricOffsetStore(context) }
    val uiSounds = remember { UiSoundFeedback(context) }
    val musicSource: MusicSource = when (settings.platform) {
        MusicPlatform.NETEASE -> neteaseClient
        MusicPlatform.QQ -> qqClient
        MusicPlatform.KUGOU -> kugouClient
        MusicPlatform.BODIAN -> bodianClient
        MusicPlatform.SIREN -> sirenClient
        MusicPlatform.LOCAL -> localScanner
    }

    fun updateSettings(transform: (RhineAppSettings) -> RhineAppSettings) {
        val next = transform(settings)
        settings = next
        settingsStore.save(next)
    }

    var neteaseDailyTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var neteaseRadarTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var neteaseMyPlaylistTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var neteaseSubPlaylistTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var neteaseAlbumTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var neteaseLikedTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var neteasePlaylists by remember { mutableStateOf<List<MusicPlaylistSummary>>(emptyList()) }
    var neteaseUserPlaylists by remember { mutableStateOf<List<MusicPlaylistSummary>>(emptyList()) }

    var qqHotTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var qqSurgeTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var qqPlaylists by remember { mutableStateOf<List<MusicPlaylistSummary>>(emptyList()) }

    var kugouHotTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var kugouSurgeTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var kugouPlaylists by remember { mutableStateOf<List<MusicPlaylistSummary>>(emptyList()) }

    var bodianHotTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var bodianNewTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var bodianPlaylists by remember { mutableStateOf<List<MusicPlaylistSummary>>(emptyList()) }

    var onlineSearchResults by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var customPlaylistTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    // 3D 场景栏位：每栏一个歌单，切歌单时选中 CD 移到新栏，旧歌单仍留在原栏
    var customColumnKey by remember { mutableStateOf("") }
    var customColumnTitle by remember { mutableStateOf("") }
    var customColumnSeq by remember { mutableIntStateOf(0) }
    var activeColumnKey by remember { mutableStateOf("") }
    var sirenCatalog by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var localTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }

    val visibleArchiveTabs = remember(settings) { buildArchiveTabs(settings) }
    var activeArchiveKey by remember { mutableStateOf(ArchiveSlotKey.LANE2) }
    val activeArchiveTab = remember(visibleArchiveTabs, activeArchiveKey) {
        visibleArchiveTabs.firstOrNull { it.key == activeArchiveKey } ?: visibleArchiveTabs.first()
    }

    fun newCustomColumnKey(): String = "custom:" + settings.platform.id + ":" + customColumnSeq++

    /** 以指定 key 打开一个自定义歌单栏（同一歌单复用同一栏）。 */
    fun openCustomColumn(tracks: List<MusicTrack>, key: String, title: String) {
        customPlaylistTracks = tracks
        customColumnKey = key
        customColumnTitle = title
    }

    /** 打开临时歌单栏：内容与当前自定义栏相同时复用，否则新建一栏。 */
    fun openAdhocColumn(tracks: List<MusicTrack>, title: String) {
        val same = customColumnKey.isNotBlank() &&
            customPlaylistTracks.size == tracks.size &&
            customPlaylistTracks.firstOrNull()?.cacheKey == tracks.firstOrNull()?.cacheKey
        if (same) {
            customPlaylistTracks = tracks
        } else {
            openCustomColumn(tracks, newCustomColumnKey(), title)
        }
    }

    fun closeCustomColumn() {
        customPlaylistTracks = emptyList()
        customColumnKey = ""
        customColumnTitle = ""
    }

    /** 拖到另一栏时切换到该栏对应的歌单来源。 */
    fun switchToColumn(column: SceneColumn) {
        activeColumnKey = column.key
        if (column.tabKey != null) {
            closeCustomColumn()
            activeArchiveKey = column.tabKey
        } else {
            openCustomColumn(column.tracks, column.key, column.title)
        }
    }

    var activeNavTab by remember { mutableStateOf(MainNavTab.ARCHIVE) }
    var selectedIdx by remember { mutableIntStateOf(0) }
    var isDetail by remember { mutableStateOf(false) }
    var detailTargetPlaying by remember { mutableStateOf(false) }
    var showQueue by remember { mutableStateOf(false) }
    var showLyricsPage by remember { mutableStateOf(false) }
    var showPlatformPicker by remember { mutableStateOf(false) }
    var showLoginOverlay by remember { mutableStateOf(false) }
    var isSearchingOnline by remember { mutableStateOf(false) }

    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var qrSessionKey by remember { mutableStateOf("") }
    var qrStatusText by remember { mutableStateOf("准备生成二维码...") }

    var isPlaying by remember { mutableStateOf(false) }
    var playbackMode by remember { mutableStateOf(PlaybackMode.ORDER) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }

    var eapiOk by remember { mutableStateOf(false) }
    var fps by remember { mutableIntStateOf(0) }
    var renderWidth by remember { mutableIntStateOf(0) }
    var renderHeight by remember { mutableIntStateOf(0) }
    var heroCdCount by remember { mutableIntStateOf(1) }
    var rackCdCount by remember { mutableIntStateOf(0) }
    var settingsBanner by remember { mutableStateOf("") }
    var showInitOverlay by remember { mutableStateOf(settings.startupAnimation) }
    /** GL 上下文重建清空封面纹理后的代数：变化时把可见封面重新预取一遍。 */
    var coverGeneration by remember { mutableIntStateOf(0) }
    var cacheSummaryText by remember { mutableStateOf("统计本地封面与临时缓存中…") }
    var audioCacheBytes by remember { mutableLongStateOf(0L) }
    var updateStatus by remember { mutableStateOf("") }
    var playbackError by remember { mutableStateOf("") }
    var consecutiveErrors by remember { mutableIntStateOf(0) }
    var volume by remember { mutableFloatStateOf(settings.volume) }

    var searchQuery by remember { mutableStateOf("") }
    var searchType by remember { mutableStateOf(SearchType.SONG) }
    var searchResult by remember { mutableStateOf<SearchResult?>(null) }
    var searchHistory by remember { mutableStateOf(historyStore.searchHistory()) }
    var playHistory by remember { mutableStateOf(historyStore.playHistory()) }
    var neteaseLikedIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    var showComments by remember { mutableStateOf(false) }
    var commentsTrack by remember { mutableStateOf<MusicTrack?>(null) }
    var comments by remember { mutableStateOf<List<MusicComment>>(emptyList()) }
    var commentsHot by remember { mutableStateOf(true) }
    var commentsPage by remember { mutableIntStateOf(1) }
    var commentsHasMore by remember { mutableStateOf(false) }
    var commentsLoading by remember { mutableStateOf(false) }

    var playlistPickerTrack by remember { mutableStateOf<MusicTrack?>(null) }
    var showPlaylistManager by remember { mutableStateOf(false) }
    var playlistBusy by remember { mutableStateOf(false) }

    var artistOverlay by remember { mutableStateOf<MusicArtist?>(null) }
    var artistSongs by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var artistAlbums by remember { mutableStateOf<List<MusicAlbum>>(emptyList()) }
    var artistSongsPage by remember { mutableIntStateOf(1) }
    var artistAlbumsPage by remember { mutableIntStateOf(1) }
    var artistHasMoreSongs by remember { mutableStateOf(false) }
    var artistHasMoreAlbums by remember { mutableStateOf(false) }
    var artistLoading by remember { mutableStateOf(false) }

    var albumOverlay by remember { mutableStateOf<MusicAlbum?>(null) }
    var albumTracks by remember { mutableStateOf<List<MusicTrack>>(emptyList()) }
    var albumLoading by remember { mutableStateOf(false) }

    val neteaseLikedKeys = remember(neteaseLikedIds) {
        neteaseLikedIds.map { "${MusicPlatform.NETEASE.id}:$it" }.toSet()
    }
    val supportsLibraryActions = settings.platform == MusicPlatform.NETEASE && neteaseClient.hasLoginCookie()
    val supportsComments = settings.platform.supportsLogin

    var currentPlayingTrack by remember { mutableStateOf<MusicTrack?>(null) }
    var currentTrackKey by remember { mutableStateOf("") }
    var currentTrackTitle by remember { mutableStateOf("等待音轨") }
    var currentTrackSubtitle by remember { mutableStateOf("") }
    var currentAlbumName by remember { mutableStateOf("") }
    var currentQualityTag by remember { mutableStateOf("MEDIA3 + FADE") }
    var currentLyricDoc by remember { mutableStateOf(LyricDocument.EMPTY) }
    var lyricOffsetMs by remember { mutableLongStateOf(0L) }
    /** 歌词页提示文案：非 null 时歌词页底部给出「重新查找歌词」。 */
    var lyricMessage by remember { mutableStateOf<String?>(null) }
    /** 播放请求代数：切歌即递增，旧请求不再改写播放状态与加载指示。 */
    val playSeq = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    /** 歌词请求代数：切歌或重取歌词都会递增，旧异步结果不再改写歌词文档。 */
    val lyricSeq = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    /** 音源解析中（歌词页中央键显示「更多」图标）。 */
    var playbackLoading by remember { mutableStateOf(false) }
    var currentIsCached by remember { mutableStateOf(false) }
    var currentCoverBmp by remember { mutableStateOf<Bitmap?>(null) }
    val displayLyrics = remember(currentLyricDoc, lyricOffsetMs) {
        if (lyricOffsetMs == 0L) currentLyricDoc else currentLyricDoc.withOffset(lyricOffsetMs)
    }

    val coverCache = remember { LruCache<String, Bitmap>(16) }
    var glViewRef by remember { mutableStateOf<OpticalArchiveGlView?>(null) }
    val trackListState = rememberLazyListState()
    val colors = remember(effectiveDark) { RhineColors.of(effectiveDark) }

    fun refreshCacheSummary() {
        val dirBytes = context.cacheDir?.listFiles()
            ?.filter { it.isFile || (it.isDirectory && it.name != "audio" && it.name != "lyrics") }
            ?.sumOf { entry ->
                if (entry.isFile) entry.length() else entry.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            } ?: 0L
        val mb = dirBytes / 1_048_576.0
        val lyricsMb = lyricsCache.sizeBytes() / 1_048_576.0
        cacheSummaryText = "内存封面 ${coverCache.size()} 张 · 临时缓存 %.2f MiB · 歌词缓存 %.2f MiB".format(mb, lyricsMb)
    }

    LaunchedEffect(effectiveDark) {
        controller.setThemeDark(effectiveDark)
    }

    SideEffect {
        controller.detailScope = settings.cdDetailScope
        controller.discRotationEnabled = settings.discRotation
        controller.reducedMotion = settings.motionMode == MotionMode.REDUCED
        controller.animationSpeed = settings.animationSpeed.scale
        controller.cdRotationSpeed = settings.cdRotationSpeed.scale
        glViewRef?.renderer?.let { r ->
            r.renderScalePercent = settings.renderScalePercent
            r.aaMode = settings.aaMode
            r.aaScalePercent = settings.aaScalePercent
            r.fsrSharpnessPercent = settings.fsrSharpnessPercent
            r.profilingEnabled = settings.renderProfiling
            r.archiveMaskAlpha = settings.archiveMaskPercent / 100f
            r.vsyncEnabled = settings.vsyncEnabled
        }
    }

    SideEffect {
        uiSounds.enabled = settings.uiSounds
        uiSounds.musicActive = isPlaying
        audioPlayer.volume = volume
    }

    val audioPermName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_AUDIO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            scope.launch { localTracks = localScanner.scanTracks() }
        }
    }

    val currentFallbackTracks = when (settings.platform) {
        MusicPlatform.NETEASE -> neteaseDailyTracks
        MusicPlatform.QQ -> qqHotTracks
        MusicPlatform.KUGOU -> kugouHotTracks
        MusicPlatform.BODIAN -> bodianHotTracks
        MusicPlatform.SIREN -> sirenCatalog
        MusicPlatform.LOCAL -> localTracks
    }

    // 所有 6 大平台均严格尊重用户「04 资料库显示」各栏选择（每日推荐/雷达歌单等不会因切平台而重置）
    fun tracksForTab(tab: ArchiveTabSlot): List<MusicTrack> {
        if (settings.platform == MusicPlatform.LOCAL) {
            return localTracks.ifEmpty {
                listOf(
                    MusicTrack(
                        id = "local-empty",
                        title = "未发现本地音频文件",
                        artist = "请确认已授予音频读取权限",
                        album = "本地设备",
                        platform = MusicPlatform.LOCAL,
                    ),
                )
            }
        } else {
            return when (settings.platform) {
                MusicPlatform.SIREN -> {
                    val base = sirenCatalog
                    when (tab.key) {
                        ArchiveSlotKey.LANE2 -> base.take(30)
                        ArchiveSlotKey.LANE3 -> sliceLoop(base, 30, 30)
                        ArchiveSlotKey.LIKED -> sliceLoop(base, 60, 30)
                        ArchiveSlotKey.ALBUMS -> sliceLoop(base, 90, 30)
                        ArchiveSlotKey.SEARCH -> sliceLoop(base, 120, 30)
                    }
                }
                MusicPlatform.NETEASE -> {
                    val base = neteaseDailyTracks
                    when (tab.dataSource) {
                        "liked" -> neteaseLikedTracks.ifEmpty { base }
                        "daily" -> base
                        "my_playlists" -> neteaseMyPlaylistTracks.ifEmpty { base }
                        "radar" -> neteaseRadarTracks.ifEmpty { base }
                        "sub_playlists" -> neteaseSubPlaylistTracks.ifEmpty { neteaseRadarTracks.ifEmpty { base } }
                        "albums" -> neteaseAlbumTracks.ifEmpty { base }
                        "search" -> onlineSearchResults.ifEmpty { base }
                        else -> base
                    }
                }
                MusicPlatform.QQ -> {
                    val base = qqHotTracks
                    when (tab.dataSource) {
                        "radar", "sub_playlists" -> qqSurgeTracks.ifEmpty { base }
                        "search" -> onlineSearchResults.ifEmpty { base }
                        else -> base
                    }
                }
                MusicPlatform.KUGOU -> {
                    val base = kugouHotTracks
                    when (tab.dataSource) {
                        "radar", "sub_playlists" -> kugouSurgeTracks.ifEmpty { base }
                        "search" -> onlineSearchResults.ifEmpty { base }
                        else -> base
                    }
                }
                MusicPlatform.BODIAN -> {
                    val base = bodianHotTracks
                    when (tab.dataSource) {
                        "radar", "sub_playlists" -> bodianNewTracks.ifEmpty { base }
                        "search" -> onlineSearchResults.ifEmpty { base }
                        else -> base
                    }
                }
                MusicPlatform.LOCAL -> localTracks
            }
        }
    }

    // 当前列表所属的 3D 栏位：自定义歌单用 custom key，资料库各栏用「平台 + 栏位」
    val isCustomColumn = customPlaylistTracks.isNotEmpty() && activeArchiveTab.key != ArchiveSlotKey.SEARCH
    val currentColumnKey = if (isCustomColumn) {
        customColumnKey.ifBlank { "custom:pending" }
    } else {
        "tab:" + settings.platform.id + ":" + activeArchiveTab.key
    }
    val currentColumnTitle = if (isCustomColumn) {
        customColumnTitle.ifBlank { "当前歌单" }
    } else {
        activeArchiveTab.title + " · " + settings.platform.displayName
    }
    // 列表：本地平台永远显示本地曲目；自定义歌单打开时显示歌单内容，否则显示当前选项的曲目。
    val archiveTracks = if (settings.platform != MusicPlatform.LOCAL && isCustomColumn) {
        customPlaylistTracks
    } else {
        tracksForTab(activeArchiveTab)
    }
    // 3D 场景栏位：资料库每个可见选项固定对应一栏（按 Qt 栏号排序：搜索 0 / 喜欢 1 / 每日 2 / 雷达 3 / 专辑 4），
    // 自定义歌单作为额外一栏追加在末尾。切换选项时镜头移到该选项的栏，不再是「访问过才有栏」。
    val sceneColumns: List<SceneColumn> = buildList {
        visibleArchiveTabs.sortedBy { it.key.archiveLane }.forEach { tab ->
            add(
                SceneColumn(
                    key = "tab:" + settings.platform.id + ":" + tab.key,
                    title = tab.title + " · " + settings.platform.displayName,
                    tracks = tracksForTab(tab),
                    tabKey = tab.key,
                ),
            )
        }
        if (isCustomColumn) {
            add(
                SceneColumn(
                    key = currentColumnKey,
                    title = currentColumnTitle,
                    tracks = customPlaylistTracks,
                    tabKey = null,
                ),
            )
        }
    }
    val columnSpecs = sceneColumns.map { SceneColumnSpec(it.key, it.title, it.tracks.size) }

    val discoverPlaylists = remember(
        settings.platform,
        neteasePlaylists,
        neteaseUserPlaylists,
        qqPlaylists,
        kugouPlaylists,
        bodianPlaylists,
    ) {
        when (settings.platform) {
            MusicPlatform.NETEASE -> neteaseUserPlaylists.ifEmpty { neteasePlaylists }
            MusicPlatform.QQ -> qqPlaylists
            MusicPlatform.KUGOU -> kugouPlaylists
            MusicPlatform.BODIAN -> bodianPlaylists
            else -> emptyList()
        }
    }

    val activeAccountLabel = remember(settings) {
        when (settings.platform) {
            MusicPlatform.NETEASE -> settings.neteaseAccount?.nickname.orEmpty()
            MusicPlatform.QQ -> qqClient.getCredentialSummary().accountLabel
            MusicPlatform.KUGOU -> kugouClient.getCredentialSummary().accountLabel
            MusicPlatform.BODIAN -> bodianClient.getCredentialSummary().accountLabel
            else -> ""
        }
    }
    val isPlatformLoggedIn = remember(settings) {
        when (settings.platform) {
            MusicPlatform.NETEASE -> settings.neteaseAccount != null
            MusicPlatform.QQ -> qqClient.hasCredential()
            MusicPlatform.KUGOU -> kugouClient.hasCredential()
            MusicPlatform.BODIAN -> bodianClient.hasCredential()
            else -> false
        }
    }

    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !effectiveDark
            insetsController.isAppearanceLightNavigationBars = !effectiveDark
        }
    }

    suspend fun downloadScaledCover(url: String, maxDim: Int = 512): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = coverHttp.newCall(Request.Builder().url(url).build()).execute().use { res ->
                res.body?.bytes()
            } ?: return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
                sample *= 2
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    suspend fun fetchTrackCoverBitmap(track: MusicTrack): Bitmap? {
        coverCache.get(track.cacheKey)?.let { if (!it.isRecycled) return it }
        val bmp = when {
            track.platform == MusicPlatform.LOCAL -> localScanner.loadEmbeddedCover(track.localCoverSongId, track.albumId)
            track.coverUrl.isNotEmpty() -> downloadScaledCover(track.coverUrl)
            else -> null
        }
        if (bmp != null) coverCache.put(track.cacheKey, bmp)
        return bmp
    }

    fun prefetchCoverForColumn(columnKey: String, trackIdx: Int, track: MusicTrack) {
        if (track.id == "local-empty") return
        val coverId = controller.coverId(columnKey, trackIdx)
        if (coverId >= 0) {
            glViewRef?.renderer?.setLabelForId(coverId, track.title, track.artist, "MUSIC", track.id)
        }
        if (columnKey == activeColumnKey && trackIdx == selectedIdx) {
            glViewRef?.renderer?.setActiveLabel(track.title, track.artist, "MUSIC", track.id)
        }
        scope.launch {
            val bmp = fetchTrackCoverBitmap(track) ?: return@launch
            if (coverId >= 0) {
                glViewRef?.renderer?.setCoverForId(coverId, bmp)
            }
            if (columnKey == activeColumnKey && trackIdx == selectedIdx) {
                glViewRef?.renderer?.setCoverBitmap(bmp)
                if (track.cacheKey == currentTrackKey) {
                    currentCoverBmp = bmp
                }
            }
        }
    }

    fun prefetchCoverForIndex(songIdx: Int, track: MusicTrack) {
        prefetchCoverForColumn(activeColumnKey, songIdx, track)
    }

    fun loadAndPlayTrack(
        index: Int,
        autoPlay: Boolean,
        overrideList: List<MusicTrack> = archiveTracks,
    ) {
        val track = overrideList.getOrNull(index) ?: return
        if (track.id == "local-empty") return
        if (autoPlay) {
            currentPlayingTrack = track
            currentTrackKey = track.cacheKey
            currentTrackTitle = track.title
            currentTrackSubtitle = track.artist
            currentAlbumName = track.album.ifBlank { track.platform.displayName }
            currentLyricDoc = LyricDocument.EMPTY
            lyricMessage = null
            currentIsCached = false
            playbackError = ""
        }
        if (autoPlay) playbackLoading = true
        val playToken = if (autoPlay) playSeq.incrementAndGet() else -1
        val lyricToken = if (autoPlay) lyricSeq.incrementAndGet() else -1
        glViewRef?.renderer?.setActiveLabel(track.title, track.artist, "MUSIC", track.id)
        val labelCoverId = controller.coverId(activeColumnKey, index)
        if (labelCoverId >= 0) {
            glViewRef?.renderer?.setLabelForId(labelCoverId, track.title, track.artist, "MUSIC", track.id)
        }
        scope.launch {
            // 切歌或重取歌词后，旧请求的结果一律丢弃（对齐 Qt 的 generation 守卫）。
            val stalePlay = { playToken >= 0 && playToken != playSeq.get() }
            val staleLyrics = { lyricToken >= 0 && lyricToken != lyricSeq.get() }
            runCatching {
                var coverBmp = fetchTrackCoverBitmap(track)
                var resolved = when (track.platform) {
                    MusicPlatform.LOCAL -> null
                    MusicPlatform.SIREN -> sirenClient.resolveTrack(track)
                    MusicPlatform.NETEASE -> neteaseClient.resolvePlayback(track, settings.soundQuality)
                    MusicPlatform.QQ -> qqClient.resolvePlayback(track, settings.soundQuality)
                    MusicPlatform.KUGOU -> kugouClient.resolvePlayback(track, settings.soundQuality)
                    MusicPlatform.BODIAN -> bodianClient.resolvePlayback(track, settings.soundQuality)
                }
                if (stalePlay()) return@runCatching

                // 开启「替代音源」且主源未解析到可播流时，跨平台回退检索试听/可播直链
                if (autoPlay && settings.alternateSource && (resolved == null || resolved.streamUrl.isBlank()) &&
                    track.platform != MusicPlatform.LOCAL
                ) {
                    val query = "${track.title} ${track.artist}".trim()
                    val altTracks = runCatching {
                        kugouClient.searchSongs(query, 3) +
                            bodianClient.searchSongs(query, 3) +
                            qqClient.searchSongs(query, 3)
                    }.getOrDefault(emptyList())
                    for (cand in altTracks) {
                        val altResolved = runCatching {
                            when (cand.platform) {
                                MusicPlatform.KUGOU -> kugouClient.resolvePlayback(cand, settings.soundQuality)
                                MusicPlatform.BODIAN -> bodianClient.resolvePlayback(cand, settings.soundQuality)
                                MusicPlatform.QQ -> qqClient.resolvePlayback(cand, settings.soundQuality)
                                else -> null
                            }
                        }.getOrNull()
                        if (altResolved != null && altResolved.streamUrl.isNotBlank()) {
                            resolved = altResolved.copy(
                                qualityTag = "ALT · ${cand.platform.displayName}",
                                albumName = resolved?.albumName?.ifBlank { track.album } ?: track.album,
                                lrcText = resolved?.lrcText?.ifBlank { altResolved.lrcText } ?: altResolved.lrcText,
                            )
                            break
                        }
                    }
                }

                if (coverBmp == null && resolved?.coverUrl?.isNotEmpty() == true) {
                    coverBmp = downloadScaledCover(resolved.coverUrl)
                    if (coverBmp != null) coverCache.put(track.cacheKey, coverBmp)
                }

                if (stalePlay()) return@runCatching
                if (coverBmp != null) {
                    val coverId = controller.coverId(activeColumnKey, index)
                    if (coverId >= 0) glViewRef?.renderer?.setCoverForId(coverId, coverBmp)
                    if (!stalePlay() && index == selectedIdx) glViewRef?.renderer?.setCoverBitmap(coverBmp)
                    if (autoPlay && !stalePlay()) currentCoverBmp = coverBmp
                }

                if (autoPlay && !stalePlay() && resolved != null) {
                    currentAlbumName = resolved.albumName.ifBlank { track.album.ifBlank { track.platform.displayName } }
                    currentQualityTag = resolved.qualityTag
                } else if (autoPlay && !stalePlay() && track.platform == MusicPlatform.LOCAL) {
                    currentQualityTag = "LOCAL · PCM"
                }
                if (autoPlay && !staleLyrics()) {
                    val onlineDoc = resolved?.lyrics
                    val doc = onlineDoc ?: lyricsCache.load(track.cacheKey) ?: LyricDocument.EMPTY
                    currentLyricDoc = doc
                    lyricMessage = if (doc.lines.isEmpty()) "暂无歌词 / 纯音乐" else null
                    lyricOffsetMs = lyricOffsetStore.get(track.cacheKey)
                    if (onlineDoc != null && onlineDoc.lines.isNotEmpty()) {
                        lyricsCache.save(track.cacheKey, onlineDoc)
                    }
                }

                val streamUrl = resolved?.streamUrl?.ifBlank { track.directAudioUrl } ?: track.directAudioUrl
                if (autoPlay && !stalePlay() && streamUrl.isNotEmpty()) {
                    audioPlayer.playTrack(
                        url = streamUrl,
                        title = track.title,
                        artist = track.artist,
                        album = resolved?.albumName?.ifBlank { track.album } ?: track.album,
                        coverUrl = resolved?.coverUrl?.ifBlank { track.coverUrl } ?: track.coverUrl,
                    )
                    consecutiveErrors = 0
                    historyStore.addPlay(track.toSessionTrack())
                    playHistory = historyStore.playHistory()
                } else if (autoPlay && !stalePlay()) {
                    Log.w("RhinePlayback", "Empty streamUrl for ${track.platform}: ${track.title} (${track.id})")
                }
            }.onFailure { err ->
                Log.w("RhinePlayback", "resolvePlayback failed for ${track.platform}: ${track.title}", err)
            }
            if (autoPlay && !stalePlay()) playbackLoading = false
        }
    }

    fun stepPlayback(delta: Int, userInitiated: Boolean = true) {
        if (archiveTracks.isEmpty()) return
        val nextIndex = when (playbackMode) {
            PlaybackMode.SHUFFLE -> {
                if (archiveTracks.size > 1) {
                    var candidate = Random.nextInt(archiveTracks.size)
                    if (candidate == selectedIdx) candidate = (candidate + 1) % archiveTracks.size
                    candidate
                } else {
                    0
                }
            }
            else -> ((selectedIdx + delta) % archiveTracks.size + archiveTracks.size) % archiveTracks.size
        }
        selectedIdx = nextIndex
        controller.selectTrack(nextIndex)
        loadAndPlayTrack(nextIndex, autoPlay = true)
        if (userInitiated && !settings.keepListOnSwitch) {
            detailTargetPlaying = true
            isDetail = true
            controller.targetDetailMode = true
        }
    }

    fun saveSession() {
        val track = currentPlayingTrack ?: return
        val list = archiveTracks
        if (list.isEmpty()) return
        val idx = list.indexOfFirst { it.cacheKey == track.cacheKey }.takeIf { it >= 0 } ?: selectedIdx
        sessionStore.save(
            PlaybackSession(
                tracks = list.take(200).map { it.toSessionTrack() },
                index = idx.coerceIn(0, list.lastIndex),
                positionMs = audioPlayer.currentPositionMs,
                wasPlaying = isPlaying,
                savedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    fun playFromList(track: MusicTrack, list: List<MusicTrack>) {
        val base = list.ifEmpty { listOf(track) }
        if (settings.singlePlayMode == SinglePlayMode.APPEND && archiveTracks.isNotEmpty()) {
            val appended = (archiveTracks.filter { it.cacheKey != track.cacheKey } + track).takeLast(100)
            val idx = appended.lastIndex.coerceAtLeast(0)
            if (customColumnKey.isBlank()) {
                customColumnKey = newCustomColumnKey()
                customColumnTitle = "播放队列"
            }
            customPlaylistTracks = appended
            if (activeArchiveKey == ArchiveSlotKey.SEARCH) activeArchiveKey = ArchiveSlotKey.LANE2
            selectedIdx = idx
            controller.selectTrack(idx)
            loadAndPlayTrack(idx, autoPlay = true, overrideList = appended)
        } else {
            val idx = base.indexOfFirst { it.cacheKey == track.cacheKey }.coerceAtLeast(0)
            openAdhocColumn(base, "播放队列")
            if (activeArchiveKey == ArchiveSlotKey.SEARCH) activeArchiveKey = ArchiveSlotKey.LANE2
            selectedIdx = idx
            controller.selectTrack(idx)
            loadAndPlayTrack(idx, autoPlay = true, overrideList = base)
        }
        activeNavTab = MainNavTab.ARCHIVE
        if (!settings.keepListOnSwitch) {
            detailTargetPlaying = false
            isDetail = true
            controller.targetDetailMode = true
        }
    }

    fun runSearch(keyword: String, type: SearchType, page: Int) {
        if (keyword.isBlank()) return
        scope.launch {
            isSearchingOnline = true
            val res = runCatching { musicSource.search(keyword, type, page, 30) }.getOrNull()
            if (res != null) {
                val previous = searchResult?.takeIf { it.type == type && page > 1 }
                searchResult = if (previous == null) {
                    res
                } else {
                    res.copy(
                        tracks = previous.tracks + res.tracks,
                        albums = previous.albums + res.albums,
                        artists = previous.artists + res.artists,
                        playlists = previous.playlists + res.playlists,
                    )
                }
                if (page <= 1 && res.itemCount > 0) {
                    historyStore.addSearch(keyword)
                    searchHistory = historyStore.searchHistory()
                }
                if (type == SearchType.SONG && page <= 1) {
                    onlineSearchResults = res.tracks
                }
            }
            isSearchingOnline = false
        }
    }

    fun openAlbum(album: MusicAlbum) {
        albumOverlay = album
        albumTracks = emptyList()
        albumLoading = true
        scope.launch {
            albumTracks = runCatching { musicSource.fetchAlbumTracks(album.id) }.getOrDefault(emptyList())
            albumLoading = false
        }
    }

    fun openArtist(artist: MusicArtist) {
        artistOverlay = artist
        artistSongs = emptyList()
        artistAlbums = emptyList()
        artistSongsPage = 1
        artistAlbumsPage = 1
        artistHasMoreSongs = false
        artistHasMoreAlbums = false
        artistLoading = true
        scope.launch {
            val songs = runCatching { musicSource.fetchArtistSongs(artist.id, 1, 30) }.getOrNull()
            val albums = runCatching { musicSource.fetchArtistAlbums(artist.id, 1, 30) }.getOrNull()
            artistSongs = songs?.tracks.orEmpty()
            artistAlbums = albums?.albums.orEmpty()
            artistHasMoreSongs = songs?.hasMore == true
            artistHasMoreAlbums = albums?.hasMore == true
            artistLoading = false
        }
    }

    fun loadMoreArtistSongs() {
        val artist = artistOverlay ?: return
        if (artistLoading) return
        val page = artistSongsPage + 1
        scope.launch {
            artistLoading = true
            val res = runCatching { musicSource.fetchArtistSongs(artist.id, page, 30) }.getOrNull()
            if (res != null) {
                artistSongs = artistSongs + res.tracks
                artistHasMoreSongs = res.hasMore
                artistSongsPage = page
            }
            artistLoading = false
        }
    }

    fun loadMoreArtistAlbums() {
        val artist = artistOverlay ?: return
        if (artistLoading) return
        val page = artistAlbumsPage + 1
        scope.launch {
            artistLoading = true
            val res = runCatching { musicSource.fetchArtistAlbums(artist.id, page, 30) }.getOrNull()
            if (res != null) {
                artistAlbums = artistAlbums + res.albums
                artistHasMoreAlbums = res.hasMore
                artistAlbumsPage = page
            }
            artistLoading = false
        }
    }

    fun openPlaylist(playlist: MusicPlaylistSummary) {
        scope.launch {
            val tracks = runCatching { musicSource.fetchPlaylistTracks(playlist.id) }.getOrDefault(emptyList())
            if (tracks.isNotEmpty()) {
                openCustomColumn(tracks, "custom:" + playlist.platform.id + ":pl:" + playlist.id, playlist.title)
                if (activeArchiveKey == ArchiveSlotKey.SEARCH) activeArchiveKey = ArchiveSlotKey.LANE2
                selectedIdx = 0
                controller.selectTrack(0)
                activeNavTab = MainNavTab.ARCHIVE
                loadAndPlayTrack(0, autoPlay = true, overrideList = tracks)
                settingsBanner = "已载入歌单「${playlist.title}」"
                if (!settings.keepListOnSwitch) {
                    detailTargetPlaying = true
                    isDetail = true
                    controller.targetDetailMode = true
                }
            } else {
                settingsBanner = "歌单「${playlist.title}」暂无可播曲目"
            }
        }
    }

    fun loadComments(page: Int) {
        val track = commentsTrack ?: return
        scope.launch {
            commentsLoading = true
            val list = runCatching { musicSource.fetchComments(track.id, commentsHot, page, 20) }.getOrDefault(emptyList())
            comments = if (page <= 1) list else comments + list
            commentsHasMore = list.size >= 20
            commentsPage = page
            commentsLoading = false
        }
    }

    fun openComments(track: MusicTrack) {
        commentsTrack = track
        comments = emptyList()
        commentsPage = 1
        commentsHasMore = false
        commentsHot = true
        showComments = true
        loadComments(page = 1)
    }

    fun toggleLike(track: MusicTrack) {
        if (track.platform != MusicPlatform.NETEASE) return
        val liked = neteaseLikedIds.contains(track.id)
        scope.launch {
            neteaseClient.setSongLiked(track.id, !liked)
                .onSuccess {
                    neteaseLikedIds = if (liked) neteaseLikedIds - track.id else neteaseLikedIds + track.id
                    settingsBanner = if (liked) "已取消喜欢「${track.title}」" else "已添加到喜欢的歌曲"
                }
                .onFailure { err -> settingsBanner = "操作失败：${err.message ?: "请先登录"}" }
        }
    }

    fun refreshUserPlaylists() {
        val acc = settings.neteaseAccount ?: return
        scope.launch {
            runCatching { neteaseClient.fetchUserPlaylists(acc.uid) }
                .onSuccess { neteaseUserPlaylists = it }
        }
    }

    fun createPlaylist(name: String) {
        if (name.isBlank()) return
        scope.launch {
            playlistBusy = true
            neteaseClient.createPlaylist(name)
                .onSuccess {
                    refreshUserPlaylists()
                    settingsBanner = "已创建歌单「$name」"
                }
                .onFailure { err -> settingsBanner = "创建歌单失败：${err.message ?: "未知错误"}" }
            playlistBusy = false
        }
    }

    fun renamePlaylist(playlist: MusicPlaylistSummary, name: String) {
        if (name.isBlank()) return
        scope.launch {
            playlistBusy = true
            neteaseClient.renamePlaylist(playlist.id, name)
                .onSuccess {
                    refreshUserPlaylists()
                    settingsBanner = "已重命名为「$name」"
                }
                .onFailure { err -> settingsBanner = "重命名失败：${err.message ?: "未知错误"}" }
            playlistBusy = false
        }
    }

    fun deletePlaylist(playlist: MusicPlaylistSummary) {
        scope.launch {
            playlistBusy = true
            neteaseClient.deletePlaylist(playlist.id)
                .onSuccess {
                    refreshUserPlaylists()
                    settingsBanner = "已删除歌单「${playlist.title}」"
                }
                .onFailure { err -> settingsBanner = "删除失败：${err.message ?: "未知错误"}" }
            playlistBusy = false
        }
    }

    fun addTrackToPlaylist(playlist: MusicPlaylistSummary, track: MusicTrack) {
        scope.launch {
            playlistBusy = true
            neteaseClient.addTracksToPlaylist(playlist.id, listOf(track.id))
                .onSuccess { settingsBanner = "已添加到歌单「${playlist.title}」" }
                .onFailure { err -> settingsBanner = "添加失败：${err.message ?: "未知错误"}" }
            playlistBusy = false
        }
    }

    fun adjustLyricOffset(delta: Long) {
        val track = currentPlayingTrack ?: return
        val next = (lyricOffsetMs + delta).coerceIn(-1000L, 1000L)
        lyricOffsetMs = next
        lyricOffsetStore.set(track.cacheKey, next)
    }

    /** 逐平台取歌词文档（本地歌曲返回 null）；只走歌词接口，不触发播放地址解析（避免「重新查找歌词」带副作用）。 */
    suspend fun fetchLyricsForPlatform(track: MusicTrack): LyricDocument? = when (track.platform) {
        MusicPlatform.NETEASE -> neteaseClient.fetchLyrics(track.id)
        MusicPlatform.SIREN -> sirenClient.resolveTrack(track).lyrics
        MusicPlatform.QQ -> qqClient.fetchLyricDocument(track.id)
        MusicPlatform.KUGOU -> {
            val hash = track.id.lowercase()
            val lrc = kugouClient.fetchLyrics(hash, track.title, track.durationMs)
            val karaoke = runCatching { kugouClient.fetchKaraokeLyric(hash, track.title, track.durationMs) }
                .getOrDefault("")
            LyricsParser.parse(raw = lrc, karaokeRaw = karaoke)
        }
        MusicPlatform.BODIAN -> LyricsParser.parse(raw = bodianClient.fetchLyrics(track.id))
        MusicPlatform.LOCAL -> null
    }

    /** 本地歌曲缺词时按「歌名 歌手」跨平台补词，只接受同名、同歌手、时长接近的录音（对齐 Qt sameRecording）。 */
    suspend fun matchLyricsOnline(track: MusicTrack): LyricDocument? {
        val query = "${track.title} ${track.artist}".trim()
        if (query.isBlank()) return null
        val candidates = runCatching {
            kugouClient.searchSongs(query, 3) + bodianClient.searchSongs(query, 3) + qqClient.searchSongs(query, 3)
        }.getOrDefault(emptyList())
        for (candidate in candidates) {
            if (!sameRecordingForLyrics(track, candidate)) continue
            val doc = runCatching { fetchLyricsForPlatform(candidate) }.getOrNull()
            if (doc != null && doc.lines.isNotEmpty()) return doc
        }
        return null
    }

    /** 「重新查找歌词」的取词入口：本地歌曲走跨平台补词，其余平台直接取词。 */
    suspend fun fetchLyricsOnline(track: MusicTrack): LyricDocument? =
        if (track.platform == MusicPlatform.LOCAL) matchLyricsOnline(track) else fetchLyricsForPlatform(track)

    /** 「重新查找歌词」：清空当前显示并回源重取；磁盘缓存不预删，成功后覆盖、失败保留（对齐 Qt）。 */
    fun refetchLyrics() {
        val track = currentPlayingTrack ?: return
        val lyricToken = lyricSeq.incrementAndGet()
        scope.launch {
            lyricMessage = when (track.platform) {
                MusicPlatform.SIREN -> "正在匹配歌词来源…"
                MusicPlatform.LOCAL -> "本地缺少歌词，正在匹配…"
                else -> "正在读取歌词…"
            }
            currentLyricDoc = LyricDocument.EMPTY
            val doc = runCatching { fetchLyricsOnline(track) }.getOrNull()
            if (lyricToken != lyricSeq.get()) return@launch
            if (doc == null) {
                lyricMessage = "歌词暂不可用，点击重试"
                return@launch
            }
            currentLyricDoc = doc
            lyricOffsetMs = lyricOffsetStore.get(track.cacheKey)
            lyricMessage = if (doc.lines.isEmpty()) "暂无歌词 / 纯音乐" else null
            if (doc.lines.isNotEmpty()) lyricsCache.save(track.cacheKey, doc)
        }
    }

    /** 详情页「歌手作品」：用曲目自带的歌手 id 打开歌手浮层。 */
    fun openArtistForTrack(track: MusicTrack) {
        val artistId = track.artistId
        if (artistId.isBlank()) return
        openArtist(
            MusicArtist(
                id = artistId,
                name = track.artist.substringBefore(" / ").trim().ifBlank { track.artist },
                platform = track.platform,
            ),
        )
    }

    /** 详情页「加入队列」/「下一首播放」：不打断当前播放，只改当前播放列表。 */
    fun enqueueTrack(track: MusicTrack, playNext: Boolean) {
        val base = archiveTracks
        if (base.any { it.cacheKey == track.cacheKey }) {
            settingsBanner = "已在播放队列中"
            return
        }
        val list = if (playNext) {
            val at = (selectedIdx + 1).coerceIn(0, base.size)
            base.toMutableList().apply { add(at, track) }
        } else {
            base + track
        }
        if (customColumnKey.isBlank()) {
            customColumnKey = newCustomColumnKey()
            customColumnTitle = "播放队列"
        }
        customPlaylistTracks = list
        if (activeArchiveKey == ArchiveSlotKey.SEARCH) activeArchiveKey = ArchiveSlotKey.LANE2
        settingsBanner = if (playNext) "已设为下一首播放" else "已加入播放队列"
    }

    fun stepVolume(delta: Float) {
        val next = (volume + delta).coerceIn(0f, 1f)
        volume = next
        updateSettings { it.copy(volume = next) }
    }

    fun removeFromQueue(index: Int) {
        if (index !in archiveTracks.indices || index == selectedIdx) return
        val updated = archiveTracks.toMutableList().apply { removeAt(index) }
        if (customColumnKey.isBlank()) {
            customColumnKey = newCustomColumnKey()
            customColumnTitle = "播放队列"
        }
        customPlaylistTracks = updated
        if (activeArchiveKey == ArchiveSlotKey.SEARCH) activeArchiveKey = ArchiveSlotKey.LANE2
        if (index < selectedIdx) {
            selectedIdx -= 1
            controller.selectTrack(selectedIdx)
        }
    }

    fun checkForUpdate(silent: Boolean) {
        scope.launch {
            if (!silent) updateStatus = "正在检查原项目最新版本…"
            val release = runCatching {
                UpdateChecker.fetchLatestRelease("Rhine-Music-Database/Rhine-Music-Database")
            }.getOrNull()
            updateStatus = if (release == null) {
                "无法获取原项目版本信息"
            } else {
                "原项目最新版本 ${release.tagName} · ${release.publishedAt.take(10)}"
            }
        }
    }

    fun loadPlatformData(platform: MusicPlatform) {
        when (platform) {
            MusicPlatform.NETEASE -> scope.launch {
                runCatching {
                    val daily = neteaseClient.fetchDailySongs()
                    if (daily.isNotEmpty()) neteaseDailyTracks = daily
                }
                runCatching {
                    val pls = neteaseClient.fetchPersonalizedPlaylists(18)
                    if (pls.isNotEmpty()) {
                        neteasePlaylists = pls
                        pls.firstOrNull()?.let { radarPl ->
                            val radar = runCatching { neteaseClient.fetchPlaylistTracks(radarPl.id) }.getOrDefault(emptyList())
                            if (radar.isNotEmpty()) neteaseRadarTracks = radar.take(30)
                        }
                    }
                }
                runCatching {
                    val albumTracks = neteaseClient.fetchNewAlbumTracks()
                    if (albumTracks.isNotEmpty()) neteaseAlbumTracks = albumTracks
                }
                val acc = runCatching { neteaseClient.fetchAccount() }.getOrNull()
                if (acc != null) {
                    updateSettings { it.copy(neteaseAccount = acc) }
                    runCatching {
                        val userPls = neteaseClient.fetchUserPlaylists(acc.uid)
                        neteaseUserPlaylists = userPls
                        userPls.firstOrNull { it.creator == acc.nickname || it.creator.isBlank() }?.let { myPl ->
                            neteaseMyPlaylistTracks = runCatching { neteaseClient.fetchPlaylistTracks(myPl.id) }.getOrDefault(emptyList())
                        }
                        userPls.firstOrNull { it.creator != acc.nickname && it.creator.isNotBlank() }?.let { subPl ->
                            neteaseSubPlaylistTracks = runCatching { neteaseClient.fetchPlaylistTracks(subPl.id) }.getOrDefault(emptyList())
                        }
                    }
                    runCatching { neteaseLikedTracks = neteaseClient.fetchLikedSongs(acc.uid) }
                    runCatching { neteaseLikedIds = neteaseClient.fetchLikedSongIds(acc.uid).toSet() }
                }
            }

            MusicPlatform.QQ -> scope.launch {
                val charts = runCatching { qqClient.fetchToplists() }.getOrDefault(emptyList())
                qqPlaylists = charts
                val hotId = charts.pickChartId("巅峰")?.toIntOrNull() ?: 26
                val surgeId = charts.pickChartId("飙升")?.toIntOrNull() ?: 62
                runCatching { qqHotTracks = qqClient.fetchToplistTracks(hotId, 30) }
                runCatching { qqSurgeTracks = qqClient.fetchToplistTracks(surgeId, 30) }
            }

            MusicPlatform.KUGOU -> scope.launch {
                val charts = runCatching { kugouClient.fetchRankCharts() }.getOrDefault(emptyList())
                kugouPlaylists = charts
                val hotId = charts.pickChartId("TOP500", "热歌") ?: "8888"
                val surgeId = charts.pickChartId("飙升") ?: "6666"
                runCatching { kugouHotTracks = kugouClient.fetchRankTracks(hotId, 30) }
                runCatching { kugouSurgeTracks = kugouClient.fetchRankTracks(surgeId, 30) }
            }

            MusicPlatform.BODIAN -> scope.launch {
                val charts = runCatching { bodianClient.fetchCharts() }.getOrDefault(emptyList())
                bodianPlaylists = charts
                val hotId = charts.firstOrNull()?.id ?: "16"
                val newId = charts.getOrNull(1)?.id ?: "17"
                runCatching { bodianHotTracks = bodianClient.fetchChartTracks(hotId, 30) }
                runCatching { bodianNewTracks = bodianClient.fetchChartTracks(newId, 30) }
            }

            MusicPlatform.SIREN -> if (sirenCatalog.isEmpty()) {
                scope.launch {
                    runCatching {
                        val siren = sirenClient.fetchMusicCatalog()
                        if (siren.isNotEmpty()) sirenCatalog = siren
                    }
                }
            }

            MusicPlatform.LOCAL -> {
                val granted = ContextCompat.checkSelfPermission(context, audioPermName) == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    scope.launch { localTracks = localScanner.scanTracks() }
                } else {
                    permissionLauncher.launch(audioPermName)
                }
            }
        }
    }

    fun startQrFlow(platform: MusicPlatform) {
        scope.launch {
            qrBitmap = null
            qrSessionKey = ""
            qrStatusText = "正在生成 ${platform.displayName} 登录二维码..."
            runCatching {
                when (platform) {
                    MusicPlatform.NETEASE -> {
                        val s = neteaseClient.createQrLogin()
                        qrSessionKey = s.unikey
                        qrBitmap = withContext(Dispatchers.Default) { neteaseClient.renderQrBitmap(s.qrUrl) }
                        qrStatusText = "请使用网易云音乐 App 扫码确认"
                    }
                    MusicPlatform.QQ -> {
                        val q = qqClient.createPtloginQr()
                        qrSessionKey = q.qrSig
                        qrBitmap = q.bitmap
                        qrStatusText = "请使用手机 QQ 扫码确认"
                    }
                    MusicPlatform.KUGOU -> {
                        val s = kugouClient.createQrLogin()
                        qrSessionKey = s.unikey
                        qrBitmap = withContext(Dispatchers.Default) { neteaseClient.renderQrBitmap(s.qrUrl) }
                        qrStatusText = "请使用酷狗音乐 App 扫码确认"
                    }
                    MusicPlatform.BODIAN -> {
                        val s = bodianClient.createQrLogin()
                        qrSessionKey = s.unikey
                        qrBitmap = withContext(Dispatchers.Default) { neteaseClient.renderQrBitmap(s.qrUrl) }
                        qrStatusText = "请使用波点音乐 App 扫码确认"
                    }
                    else -> qrStatusText = "当前平台无需扫码"
                }
            }.onFailure { err ->
                qrStatusText = "获取二维码失败: ${err.message}"
            }
        }
    }

    // 统一扫码轮询（支持网易云 / QQ Ptlogin / 酷狗 / 波点）
    LaunchedEffect(showLoginOverlay, qrSessionKey, settings.platform) {
        if (!showLoginOverlay || qrSessionKey.isEmpty()) return@LaunchedEffect
        val targetPlat = settings.platform
        while (showLoginOverlay && qrSessionKey.isNotEmpty() && settings.platform == targetPlat) {
            delay(2200L)
            val status = runCatching {
                when (targetPlat) {
                    MusicPlatform.NETEASE -> neteaseClient.checkQrStatus(qrSessionKey)
                    MusicPlatform.QQ -> qqClient.checkPtloginQr(qrSessionKey)
                    MusicPlatform.KUGOU -> kugouClient.checkQrStatus(qrSessionKey)
                    MusicPlatform.BODIAN -> bodianClient.checkQrStatus(qrSessionKey)
                    else -> break
                }
            }.getOrNull() ?: continue

            when (status.code) {
                800 -> {
                    qrStatusText = "二维码已过期，点击二维码重新获取"
                    qrSessionKey = ""
                }
                801, 802 -> qrStatusText = status.message
                803 -> {
                    val cred = status.cookie
                    when (targetPlat) {
                        MusicPlatform.NETEASE -> {
                            neteaseClient.setCookieString(cred)
                            val acc = runCatching { neteaseClient.fetchAccount() }.getOrNull()
                            updateSettings { it.copy(neteaseCookie = cred, neteaseAccount = acc) }
                        }
                        MusicPlatform.QQ -> updateSettings { it.copy(qqCookie = cred) }
                        MusicPlatform.KUGOU -> updateSettings { it.copy(kugouCookie = cred) }
                        MusicPlatform.BODIAN -> updateSettings { it.copy(bodianCookie = cred) }
                        else -> Unit
                    }
                    qrStatusText = status.message
                    showLoginOverlay = false
                    loadPlatformData(targetPlat)
                }
            }
        }
    }

    val liveArchiveTracks by rememberUpdatedState(archiveTracks)
    val liveSceneColumns by rememberUpdatedState(sceneColumns)

    // 拖动 3D 场景时每跨一格都会回调一次：曲目解析（网络）与封面预取都推迟到停手后，
    // 否则快速划过几栏会连续发起几十次解析与几十轮纹理上传，主线程与 GL 线程都会被拖住。
    val scrollSettleJob = remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var lastSelectionSoundAt by remember { mutableLongStateOf(0L) }

    fun playSelectionThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastSelectionSoundAt < 70L) return
        lastSelectionSoundAt = now
        uiSounds.playSelection()
    }

    fun scheduleScrollSettleLoad() {
        scrollSettleJob.value?.cancel()
        scrollSettleJob.value = scope.launch {
            delay(160L)
            if (controller.isUserScrolling) delay(200L)
            if (controller.isUserScrolling) return@launch
            val column = liveSceneColumns.firstOrNull { it.key == activeColumnKey }
            if (column != null) {
                loadAndPlayTrack(selectedIdx, autoPlay = false, overrideList = column.tracks)
            } else {
                loadAndPlayTrack(selectedIdx, autoPlay = false)
            }
        }
    }

    DisposableEffect(Unit) {
        uiSounds.preload()
        audioPlayer.onStateChanged = { playing ->
            isPlaying = playing
            controller.isPlaying = playing
        }
        audioPlayer.onTrackEnded = {
            when (playbackMode) {
                PlaybackMode.LOOP_ONE -> audioPlayer.replayCurrent()
                PlaybackMode.ORDER -> {
                    if (selectedIdx >= liveArchiveTracks.lastIndex) {
                        isPlaying = false
                        controller.isPlaying = false
                    } else {
                        stepPlayback(1, userInitiated = false)
                    }
                }
                else -> stepPlayback(1, userInitiated = false)
            }
        }
        audioPlayer.onNextRequested = { stepPlayback(1) }
        audioPlayer.onPrevRequested = { stepPlayback(-1) }
        audioPlayer.onPlaybackError = { message ->
            playbackError = message
            consecutiveErrors += 1
            if (consecutiveErrors <= 2 && liveArchiveTracks.size > 1) {
                stepPlayback(1, userInitiated = false)
            } else {
                isPlaying = false
                controller.isPlaying = false
            }
        }
        controller.onCellChanged = { key, idx ->
            val column = liveSceneColumns.firstOrNull { it.key == key }
            if (key != activeColumnKey && column != null) {
                switchToColumn(column)
            }
            selectedIdx = idx
            playSelectionThrottled()
            // 曲目解析推迟到停手后：拖动时每跨一格都解析一次会把网络与主线程都拖住。
            scheduleScrollSettleLoad()
        }
        controller.onCellTapped = { key, idx ->
            val column = liveSceneColumns.firstOrNull { it.key == key }
            if (column != null) {
                scrollSettleJob.value?.cancel()
                if (key != activeColumnKey) switchToColumn(column)
                selectedIdx = idx
                uiSounds.playSelection()
                loadAndPlayTrack(idx, autoPlay = true, overrideList = column.tracks)
            }
        }
        onDispose {
            audioPlayer.release()
            uiSounds.release()
        }
    }

    LaunchedEffect(Unit) {
        eapiOk = runCatching {
            NeteaseCrypto.eapi("/api/song/enhance/player/url/v1", """{"ids":"[1]"}""").isNotEmpty()
        }.getOrDefault(false)
        loadPlatformData(settings.platform)
        if (settings.platform != MusicPlatform.SIREN) {
            scope.launch {
                runCatching {
                    val siren = sirenClient.fetchMusicCatalog()
                    if (siren.isNotEmpty()) sirenCatalog = siren
                }
            }
        }
    }

    LaunchedEffect(settings.audioCacheLimitMb) {
        audioPlayer.configureAudioCache(settings.audioCacheLimitMb)
    }

    // 启动时不续播：媒体服务里若还留着「界面关闭之前就在播」的播放，立即停掉（带淡出）。
    // 界面关闭后由通知栏新起的播放不动。
    LaunchedEffect(Unit) {
        // 「先建后拆」的启动顺序（任务被清掉后重建、系统替换界面）下，旧实例的 onDestroy
        // 发生在本次 onCreate 之后：销毁时刻要等它跑完才写进 uiDestroyedAtMs，所以先等一拍。
        delay(400L)
        val live = MainActivity.uiLiveInstances
        val configChange = MainActivity.uiDestroyWasConfigChange
        Log.i("RhineStartup", "effect live=$live configChange=$configChange destroyedAt=${MainActivity.uiDestroyedAtMs}")
        // 还有别的界面实例在跑（不是启动）；只是旋转 / 配置变更（不算退出界面）。
        if (live > 1 || configChange) return@LaunchedEffect
        if (RhineMediaService.pauseLegacyPlayback(MainActivity.uiDestroyedAtMs)) {
            delay(260L)
            isPlaying = false
            controller.isPlaying = false
        }
    }

    LaunchedEffect(Unit) {
        val restored = sessionStore.load()
        if (restored != null && restored.tracks.isNotEmpty()) {
            val list = restored.tracks.map { it.toMusicTrack() }
            val idx = restored.index.coerceIn(0, list.lastIndex)
            openCustomColumn(list, "custom:session", "上次播放")
            selectedIdx = idx
            controller.selectTrack(idx)
            val track = list[idx]
            currentPlayingTrack = track
            currentTrackKey = track.cacheKey
            currentTrackTitle = track.title
            currentTrackSubtitle = track.artist
            currentAlbumName = track.album.ifBlank { track.platform.displayName }
            currentQualityTag = "RESTORED"
            currentLyricDoc = lyricsCache.load(track.cacheKey) ?: LyricDocument.EMPTY
            lyricMessage = if (currentLyricDoc.lines.isEmpty()) "暂无歌词 / 纯音乐" else null
            lyricOffsetMs = lyricOffsetStore.get(track.cacheKey)
            glViewRef?.renderer?.setActiveLabel(track.title, track.artist, "MUSIC", track.id)
            // 启动时不续播：这里只重建队列、选中项与封面/歌词，播放一律留给用户点播放键。
        }
        if (settings.checkUpdateOnStartup) {
            checkForUpdate(silent = true)
        }
    }

    LaunchedEffect(currentTrackKey, isPlaying) {
        saveSession()
    }

    LaunchedEffect(currentTrackKey) {
        while (currentPlayingTrack != null) {
            delay(5000L)
            saveSession()
        }
    }

    LaunchedEffect(settingsBanner) {
        if (settingsBanner.isNotBlank()) {
            delay(3200L)
            settingsBanner = ""
        }
    }

    LaunchedEffect(playbackError) {
        if (playbackError.isNotBlank()) {
            delay(4000L)
            playbackError = ""
        }
    }

    LaunchedEffect(columnSpecs, currentColumnKey, selectedIdx, coverGeneration) {
        activeColumnKey = currentColumnKey
        controller.syncColumns(columnSpecs, currentColumnKey)
        if (!controller.isUserScrolling) {
            controller.selectTrack(selectedIdx)
        }
        // 预取推迟到选区稳定后：拖动时每跨一格都会重启本 effect，不推迟的话
        // 一次快速划过会连续预取几十轮封面与标签。
        delay(120L)
        // 当前栏：左 4 右 10 邻卡封面
        val active = sceneColumns.firstOrNull { it.key == currentColumnKey }
        if (active != null && active.tracks.isNotEmpty()) {
            for (delta in OpticalSceneController.HERO_MIN..OpticalSceneController.HERO_MAX) {
                val idx = ((selectedIdx + delta) % active.tracks.size + active.tracks.size) % active.tracks.size
                prefetchCoverForColumn(active.key, idx, active.tracks[idx])
            }
        }
        // 其它栏：缩小窗口预取，保证每个选项的栏都有封面
        for (other in sceneColumns) {
            if (other.key == currentColumnKey || other.tracks.isEmpty()) continue
            val focus = selectedIdx.coerceIn(0, other.tracks.lastIndex)
            for (delta in -2..4) {
                val idx = ((focus + delta) % other.tracks.size + other.tracks.size) % other.tracks.size
                prefetchCoverForColumn(other.key, idx, other.tracks[idx])
            }
        }
    }

    LaunchedEffect(showInitOverlay) {
        if (showInitOverlay) {
            // 开屏时间轴由场景控制器持有；BootOverlay 读到 BootTimeline.DURATION 后回调关闭浮层。
            controller.startBoot()
            uiSounds.playStartupVoice()
        }
    }

    LaunchedEffect(activeNavTab) {
        if (activeNavTab == MainNavTab.SETTINGS) {
            refreshCacheSummary()
            audioCacheBytes = audioPlayer.audioCacheBytes()
        }
    }

    LaunchedEffect(isPlaying, isDetail, settings.showPerformanceHud) {
        val activity = context as? MainActivity
        while (true) {
            // 后台不再轮询渲染器与播放进度，省掉无意义的唤醒。
            if (activity?.isUiResumed != false) {
                val renderer = glViewRef?.renderer
                fps = renderer?.currentFps ?: 0
                renderWidth = renderer?.lastRenderWidth ?: 0
                renderHeight = renderer?.lastRenderHeight ?: 0
                heroCdCount = renderer?.lastHeroCount ?: 1
                rackCdCount = renderer?.lastRackCount ?: 0
                positionMs = audioPlayer.currentPositionMs
                durationMs = audioPlayer.durationMs
                currentIsCached = audioPlayer.isCurrentCached()
                // GL 上下文重建后封面纹理全部失效：让预取 effect 重跑一遍。
                if (renderer?.consumeCoverTexturesLost() == true) coverGeneration++
            }
            delay(if (isPlaying || isDetail || settings.showPerformanceHud) 250L else 1000L)
        }
    }

    BackHandler(
        enabled = showLoginOverlay || showPlatformPicker || showQueue || showComments ||
            playlistPickerTrack != null || showPlaylistManager || artistOverlay != null ||
            albumOverlay != null || showLyricsPage || isDetail || activeNavTab != MainNavTab.ARCHIVE,
    ) {
        when {
            showLyricsPage -> showLyricsPage = false
            showLoginOverlay -> showLoginOverlay = false
            showPlatformPicker -> showPlatformPicker = false
            showComments -> {
                showComments = false
                uiSounds.playSurfaceClose()
            }
            playlistPickerTrack != null -> {
                playlistPickerTrack = null
                uiSounds.playSurfaceClose()
            }
            showPlaylistManager -> {
                showPlaylistManager = false
                uiSounds.playSurfaceClose()
            }
            artistOverlay != null -> {
                artistOverlay = null
                uiSounds.playSurfaceClose()
            }
            albumOverlay != null -> {
                albumOverlay = null
                uiSounds.playSurfaceClose()
            }
            showQueue -> showQueue = false
            isDetail -> {
                isDetail = false
                controller.targetDetailMode = false
            }
            activeNavTab != MainNavTab.ARCHIVE -> activeNavTab = MainNavTab.ARCHIVE
        }
    }

    val selectedTrack = archiveTracks.getOrNull(selectedIdx)
    val detailTrack = if (detailTargetPlaying && currentPlayingTrack != null) {
        currentPlayingTrack
    } else {
        selectedTrack ?: currentPlayingTrack
    }
    val detailIsPlayingTrack = detailTrack != null && detailTrack.cacheKey == currentTrackKey
    val detailIdx = detailTrack?.let { dt ->
        archiveTracks.indexOfFirst { it.cacheKey == dt.cacheKey }.takeIf { it >= 0 }
    } ?: selectedIdx

    // 详情页与歌词页按 Qt 安卓端做全屏沉浸：打开期间隐藏系统栏，关闭后恢复。
    val immersivePage = isDetail || showLyricsPage
    LaunchedEffect(immersivePage) {
        val window = (view.context as? Activity)?.window ?: return@LaunchedEffect
        val insetsController = WindowCompat.getInsetsController(window, view)
        if (immersivePage) {
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // 「歌曲操作」面板的百科正文：网易云歌曲百科接口在 weapi / eapi 两侧都探测为 404，
    // 这里与 Qt 取不到百科时一致，直接给占位文案；本地曲目给文件路径。
    val detailBody = remember(detailTrack?.cacheKey) {
        val track = detailTrack
        when {
            track == null -> ""
            track.platform == MusicPlatform.LOCAL -> track.directAudioUrl.ifBlank { "暂无歌曲百科" }
            else -> "暂无歌曲百科"
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.paper),
    ) {
        AndroidView(
            factory = { ctx ->
                OpticalArchiveGlView(ctx, controller).also {
                    glViewRef = it
                    (ctx as? MainActivity)?.attachArchiveGlView(it)
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        if (isDetail) {
            DetailHudHost(
                colors = colors, fonts = fonts, detailTrack = detailTrack, detailIdx = detailIdx, archiveTracks = archiveTracks, currentAlbumName = currentAlbumName,
                currentTrackTitle = currentTrackTitle,
                detailIsPlayingTrack = detailIsPlayingTrack, currentQualityTag = currentQualityTag, isPlaying = isPlaying, playbackLoading = playbackLoading,
                positionMs = positionMs, durationMs = durationMs, playbackMode = playbackMode, neteaseLikedKeys = neteaseLikedKeys,
                supportsLibraryActions = supportsLibraryActions, supportsComments = supportsComments, detailBody = detailBody, settings = settings,
                controller = controller, audioPlayer = audioPlayer, uiSounds = uiSounds, onLoadAndPlayTrack = { idx, autoPlay -> loadAndPlayTrack(idx, autoPlay) },
                onLoadAndPlayTrackIn = { idx, autoPlay, list -> loadAndPlayTrack(idx, autoPlay, overrideList = list) },
                onStepPlayback = { delta -> stepPlayback(delta) }, onToggleLikeTrack = { track -> toggleLike(track) },
                onRefreshUserPlaylists = { refreshUserPlaylists() }, onEnqueueTrack = { track, playNext -> enqueueTrack(track, playNext) },
                onOpenArtistForTrack = { track -> openArtistForTrack(track) }, onOpenCommentsTrack = { track -> openComments(track) },
                onIsDetail = { value -> isDetail = value }, onPlaybackMode = { value -> playbackMode = value }, onPositionMs = { value -> positionMs = value },
                onShowQueue = { showQueue = true }, onShowLyricsPage = { showLyricsPage = true }, onPlaylistPickerTrack = { track -> playlistPickerTrack = track },
            )
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    when (activeNavTab) {
                        MainNavTab.ARCHIVE -> {
                            ArchiveTabHost(
                                colors = colors, fonts = fonts, visibleArchiveTabs = visibleArchiveTabs, activeArchiveTab = activeArchiveTab, archiveTracks = archiveTracks,
                                selectedIdx = selectedIdx, trackListState = trackListState, settings = settings, controller = controller, currentTrackKey = currentTrackKey,
                                onActiveArchiveKey = { key -> activeArchiveKey = key }, onCloseCustomColumn = { closeCustomColumn() }, onSelectedIdx = { idx -> selectedIdx = idx },
                                onDetailTargetPlaying = { value -> detailTargetPlaying = value }, onIsDetail = { value -> isDetail = value },
                                onLoadAndPlayTrack = { idx, autoPlay -> loadAndPlayTrack(idx, autoPlay) },
                            )
                        }

                        MainNavTab.DISCOVER -> {
                            DiscoverTabHost(
                                colors = colors, fonts = fonts, settings = settings, discoverPlaylists = discoverPlaylists, currentFallbackTracks = currentFallbackTracks,
                                scope = scope, neteaseClient = neteaseClient, qqClient = qqClient, kugouClient = kugouClient, bodianClient = bodianClient,
                                activeArchiveKey = activeArchiveKey, controller = controller, localTracks = localTracks, sirenCatalog = sirenCatalog,
                                onActiveArchiveKey = { key -> activeArchiveKey = key }, onSelectedIdx = { idx -> selectedIdx = idx }, onActiveNavTab = { tab -> activeNavTab = tab },
                                onCloseCustomColumn = { closeCustomColumn() }, onOpenCustomColumn = { tracks, key, title -> openCustomColumn(tracks, key, title) },
                                onLoadAndPlayTrackIn = { idx, autoPlay, list -> loadAndPlayTrack(idx, autoPlay, overrideList = list) },
                            )
                        }

                        MainNavTab.SEARCH -> {
                            SearchTabHost(
                                colors = colors, fonts = fonts, settings = settings, searchQuery = searchQuery, searchType = searchType, searchResult = searchResult,
                                isSearchingOnline = isSearchingOnline, searchHistory = searchHistory, historyStore = historyStore, currentFallbackTracks = currentFallbackTracks,
                                neteaseLikedKeys = neteaseLikedKeys, supportsLibraryActions = supportsLibraryActions, supportsComments = supportsComments,
                                onQueryChange = { query -> searchQuery = query }, onSelectType = { type -> searchType = type }, onApplyHistory = { query -> searchQuery = query },
                                onSearchHistory = { list -> searchHistory = list }, onRunSearchPage = { keyword, type, page -> runSearch(keyword, type, page) },
                                onPlayFromList = { track, list -> playFromList(track, list) }, onAlbumOpened = { album -> openAlbum(album) },
                                onPlaylistOpened = { pl -> openPlaylist(pl) }, onArtistOpened = { artist -> openArtist(artist) }, onLikeToggled = { track -> toggleLike(track) },
                                onPlaylistPickerTrack = { track -> playlistPickerTrack = track }, onRefreshUserPlaylists = { refreshUserPlaylists() },
                                onCommentsOpened = { track -> openComments(track) },
                            )
                        }

                        MainNavTab.SETTINGS -> {
                            SettingsTabHost(
                                colors = colors, fonts = fonts, settings = settings, context = context, activeAccountLabel = activeAccountLabel,
                                isPlatformLoggedIn = isPlatformLoggedIn, fps = fps, renderWidth = renderWidth, renderHeight = renderHeight, heroCdCount = heroCdCount,
                                cacheSummaryText = cacheSummaryText, audioCacheBytes = audioCacheBytes, updateStatus = updateStatus, searchHistory = searchHistory,
                                playHistory = playHistory, neteaseUserPlaylists = neteaseUserPlaylists, neteaseLikedIds = neteaseLikedIds, neteaseLikedTracks = neteaseLikedTracks,
                                onlineSearchResults = onlineSearchResults, archiveTracks = archiveTracks, settingsBanner = settingsBanner, eapiOk = eapiOk, scope = scope, controller = controller,
                                audioPlayer = audioPlayer, historyStore = historyStore, coverCache = coverCache, uiSounds = uiSounds, glViewRef = glViewRef,
                                neteaseClient = neteaseClient, qqClient = qqClient, kugouClient = kugouClient, bodianClient = bodianClient, systemDark = systemDark,
                                onSettingsBanner = { text -> settingsBanner = text }, onShowPlatformPicker = { showPlatformPicker = true },
                                onShowLoginOverlay = { showLoginOverlay = true }, onShowPlaylistManager = { showPlaylistManager = true },
                                onShowInitOverlay = { showInitOverlay = true }, onActiveNavTab = { tab -> activeNavTab = tab }, onSearchHistory = { list -> searchHistory = list },
                                onPlayHistory = { list -> playHistory = list }, onAudioCacheBytes = { bytes -> audioCacheBytes = bytes },
                                onOnlineSearchResults = { list -> onlineSearchResults = list }, onNeteaseLikedIds = { ids -> neteaseLikedIds = ids },
                                onNeteaseLikedTracks = { list -> neteaseLikedTracks = list }, onNeteaseUserPlaylists = { list -> neteaseUserPlaylists = list },
                                onUpdateSettings = { transform -> updateSettings(transform) }, onLoadPlatformData = { platform -> loadPlatformData(platform) },
                                onStartQrFlow = { platform -> startQrFlow(platform) }, onStepVolumeAction = { delta -> stepVolume(delta) },
                                onCheckUpdate = { silent -> checkForUpdate(silent) }, onRefreshCacheSummary = { refreshCacheSummary() },
                                onRefreshUserPlaylists = { refreshUserPlaylists() },
                            )
                        }
                    }
                }

                BottomPlayerHost(
                    colors = colors, fonts = fonts, currentTrackTitle = currentTrackTitle, currentTrackSubtitle = currentTrackSubtitle, currentCoverBmp = currentCoverBmp,
                    isPlaying = isPlaying, activeNavTab = activeNavTab, archiveTracks = archiveTracks, currentPlayingTrack = currentPlayingTrack,
                    selectedIdx = selectedIdx, controller = controller, audioPlayer = audioPlayer, durationMs = durationMs, onSelectedIdx = { idx -> selectedIdx = idx },
                    onDetailTargetPlaying = { value -> detailTargetPlaying = value }, onIsDetail = { value -> isDetail = value }, onShowQueue = { showQueue = true },
                    onActiveNavTab = { tab -> activeNavTab = tab }, onLoadAndPlayTrack = { idx, autoPlay -> loadAndPlayTrack(idx, autoPlay) },
                    onStepPlayback = { delta -> stepPlayback(delta) },
                )
            }
        }

        if (showLyricsPage) {
            LyricsPageHost(
                colors = colors, fonts = fonts, currentPlayingTrack = currentPlayingTrack, detailTrack = detailTrack, currentCoverBmp = currentCoverBmp,
                currentTrackTitle = currentTrackTitle,
                displayLyrics = displayLyrics, lyricDocKey = currentLyricDoc, settings = settings, positionMs = positionMs, durationMs = durationMs, isPlaying = isPlaying,
                playbackLoading = playbackLoading, neteaseLikedKeys = neteaseLikedKeys, supportsLibraryActions = supportsLibraryActions,
                currentQualityTag = currentQualityTag, playbackMode = playbackMode, lyricMessage = lyricMessage, lyricOffsetMs = lyricOffsetMs,
                audioPlayer = audioPlayer, detailIdx = detailIdx, uiSounds = uiSounds, onLoadAndPlayTrack = { idx, autoPlay -> loadAndPlayTrack(idx, autoPlay) },
                onStepPlayback = { delta -> stepPlayback(delta) }, onPositionMs = { value -> positionMs = value }, onToggleLikeTrack = { track -> toggleLike(track) },
                onPlaybackMode = { value -> playbackMode = value }, onShowQueue = { showQueue = true }, onAdjustLyricOffset = { delta -> adjustLyricOffset(delta) },
                onRefetchLyrics = { refetchLyrics() }, onShowLyricsPage = { value -> showLyricsPage = value },
            )
        }

        if (showQueue) {
            QueueOverlayHost(
                colors = colors, fonts = fonts, archiveTracks = archiveTracks, selectedIdx = selectedIdx, playbackMode = playbackMode, controller = controller,
                onPlaybackMode = { value -> playbackMode = value }, onSelectedIdx = { idx -> selectedIdx = idx },
                onLoadAndPlayTrack = { idx, autoPlay -> loadAndPlayTrack(idx, autoPlay) }, onShowQueue = { value -> showQueue = value },
                onRemoveFromQueue = { idx -> removeFromQueue(idx) },
            )
        }

        if (showComments) {
            CommentsOverlayHost(
                colors = colors, fonts = fonts, commentsTrack = commentsTrack, comments = comments, commentsLoading = commentsLoading, commentsHot = commentsHot,
                commentsHasMore = commentsHasMore, commentsPage = commentsPage, uiSounds = uiSounds, onCommentsHot = { value -> commentsHot = value },
                onComments = { list -> comments = list }, onLoadComments = { page -> loadComments(page) }, onShowComments = { value -> showComments = value },
            )
        }

        playlistPickerTrack?.let { pickTrack ->
            PlaylistPickerHost(
                colors = colors, fonts = fonts, pickTrack = pickTrack, neteaseUserPlaylists = neteaseUserPlaylists, playlistBusy = playlistBusy, uiSounds = uiSounds,
                onAddTrackToPlaylist = { pl, track -> addTrackToPlaylist(pl, track) }, onPlaylistPickerTrack = { track -> playlistPickerTrack = track },
                onCreatePlaylist = { name -> createPlaylist(name) },
            )
        }

        if (showPlaylistManager) {
            PlaylistManagerHost(
                colors = colors, fonts = fonts, neteaseUserPlaylists = neteaseUserPlaylists, playlistBusy = playlistBusy, uiSounds = uiSounds,
                onShowPlaylistManager = { value -> showPlaylistManager = value }, onOpenPlaylist = { pl -> openPlaylist(pl) },
                onCreatePlaylist = { name -> createPlaylist(name) }, onRenamePlaylist = { pl, name -> renamePlaylist(pl, name) },
                onDeletePlaylist = { pl -> deletePlaylist(pl) },
            )
        }

        artistOverlay?.let { artist ->
            ArtistOverlayHost(
                colors = colors, fonts = fonts, artist = artist, artistSongs = artistSongs, artistAlbums = artistAlbums, artistLoading = artistLoading,
                artistHasMoreSongs = artistHasMoreSongs, artistHasMoreAlbums = artistHasMoreAlbums, uiSounds = uiSounds,
                onPlayFromList = { track, list -> playFromList(track, list) }, onArtistOverlay = { value -> artistOverlay = value },
                onAlbumOpened = { album -> openAlbum(album) }, onLoadMoreArtistSongs = { loadMoreArtistSongs() }, onLoadMoreArtistAlbums = { loadMoreArtistAlbums() },
            )
        }

        albumOverlay?.let { album ->
            AlbumOverlayHost(
                colors = colors, fonts = fonts, album = album, albumTracks = albumTracks, albumLoading = albumLoading, uiSounds = uiSounds,
                onPlayFromList = { track, list -> playFromList(track, list) }, onAlbumOverlay = { value -> albumOverlay = value },
            )
        }

        if (showPlatformPicker) {
            PlatformPickerHost(
                colors = colors, fonts = fonts, settings = settings, activeArchiveKey = activeArchiveKey, controller = controller,
                onShowPlatformPicker = { value -> showPlatformPicker = value }, onCloseCustomColumn = { closeCustomColumn() },
                onOnlineSearchResults = { list -> onlineSearchResults = list }, onActiveArchiveKey = { key -> activeArchiveKey = key },
                onUpdateSettings = { transform -> updateSettings(transform) }, onSelectedIdx = { idx -> selectedIdx = idx },
                onLoadPlatformData = { platform -> loadPlatformData(platform) },
            )
        }

        if (showLoginOverlay) {
            LoginOverlayHost(
                colors = colors, fonts = fonts, settings = settings, qrBitmap = qrBitmap, qrStatusText = qrStatusText, scope = scope, neteaseClient = neteaseClient,
                qqClient = qqClient, kugouClient = kugouClient, bodianClient = bodianClient, onUpdateSettings = { transform -> updateSettings(transform) },
                onShowLoginOverlay = { value -> showLoginOverlay = value }, onLoadPlatformData = { platform -> loadPlatformData(platform) },
                onQrStatusText = { text -> qrStatusText = text }, onStartQrFlow = { platform -> startQrFlow(platform) },
            )
        }

        val bannerText = playbackError.ifBlank {
            if (activeNavTab == MainNavTab.SETTINGS) "" else settingsBanner
        }
        if (bannerText.isNotBlank()) {
            BannerHost(
                colors = colors, fonts = fonts, bannerText = bannerText, playbackError = playbackError, modifier = Modifier.align(Alignment.TopCenter),
            )
        }

        if (settings.showPerformanceHud) {
            PerformanceHudHost(
                colors = colors, fonts = fonts, fps = fps, renderWidth = renderWidth, renderHeight = renderHeight, heroCdCount = heroCdCount,
                rackCdCount = rackCdCount, settings = settings, modifier = Modifier.align(Alignment.TopEnd),
            )
        }

        if (showInitOverlay) {
            InitOverlayHost(
                controller = controller, colors = colors, fonts = fonts, onShowInitOverlay = { value -> showInitOverlay = value },
            )
        }
    }
}

/** 详情页 UI 宿主：承载 DetailSheet 的 UI 树，父级状态经参数与回调读写。 */
@Composable
private fun DetailHudHost(
    colors: RhineColors,
    fonts: RhineFonts,
    detailTrack: MusicTrack?,
    detailIdx: Int,
    archiveTracks: List<MusicTrack>,
    currentAlbumName: String,
    currentTrackTitle: String,
    detailIsPlayingTrack: Boolean,
    currentQualityTag: String,
    isPlaying: Boolean,
    playbackLoading: Boolean,
    positionMs: Long,
    durationMs: Long,
    playbackMode: PlaybackMode,
    neteaseLikedKeys: Set<String>,
    supportsLibraryActions: Boolean,
    supportsComments: Boolean,
    detailBody: String,
    settings: RhineAppSettings,
    controller: OpticalSceneController,
    audioPlayer: RhineAudioPlayer,
    uiSounds: UiSoundFeedback,
    onLoadAndPlayTrack: (Int, Boolean) -> Unit,
    onLoadAndPlayTrackIn: (Int, Boolean, List<MusicTrack>) -> Unit,
    onStepPlayback: (Int) -> Unit,
    onToggleLikeTrack: (MusicTrack) -> Unit,
    onRefreshUserPlaylists: () -> Unit,
    onEnqueueTrack: (MusicTrack, Boolean) -> Unit,
    onOpenArtistForTrack: (MusicTrack) -> Unit,
    onOpenCommentsTrack: (MusicTrack) -> Unit,
    onIsDetail: (Boolean) -> Unit,
    onPlaybackMode: (PlaybackMode) -> Unit,
    onPositionMs: (Long) -> Unit,
    onShowQueue: () -> Unit,
    onShowLyricsPage: () -> Unit,
    onPlaylistPickerTrack: (MusicTrack?) -> Unit,
) {
    DetailSheet(
        colors = colors,
        fonts = fonts,
        track = detailTrack,
        selectedIdx = detailIdx,
        totalCount = archiveTracks.size,
        albumName = if (detailIsPlayingTrack) currentAlbumName else detailTrack?.album.orEmpty(),
        qualityTag = if (detailIsPlayingTrack) currentQualityTag else "",
        isCurrent = detailIsPlayingTrack,
        isPlaying = detailIsPlayingTrack && isPlaying,
        isLoading = detailIsPlayingTrack && playbackLoading,
        positionMs = if (detailIsPlayingTrack) positionMs else 0L,
        durationMs = if (detailIsPlayingTrack) durationMs else (detailTrack?.durationMs ?: 0L),
        idleDurationText = stampDuration(detailTrack?.durationMs ?: 0L),
        playbackMode = playbackMode,
        queueCount = archiveTracks.size,
        isLiked = detailTrack != null &&
            neteaseLikedKeys.contains("${detailTrack.platform.id}:${detailTrack.id}"),
        canLike = supportsLibraryActions,
        supportsComments = supportsComments,
        hasArtist = detailTrack?.artistId?.isNotBlank() == true,
        detailBody = detailBody,
        cdRotationSpeed = settings.cdRotationSpeed.scale,
        onClose = {
            onIsDetail(false)
            controller.targetDetailMode = false
        },
        onTogglePlay = {
            if (detailTrack != null && !detailIsPlayingTrack) {
                onLoadAndPlayTrackIn(detailIdx, true, archiveTracks)
            } else if (audioPlayer.isPlaying) {
                audioPlayer.togglePlayPause()
            } else if (currentTrackTitle == "等待音轨" || durationMs == 0L) {
                onLoadAndPlayTrack(detailIdx, true)
            } else {
                audioPlayer.togglePlayPause()
            }
        },
        onPrev = { onStepPlayback(-1) },
        onNext = { onStepPlayback(1) },
        onSeekTo = { ms ->
            audioPlayer.seekTo(ms)
            onPositionMs(ms)
        },
        onCycleMode = { onPlaybackMode(playbackMode.next()) },
        onOpenQueue = {
            onShowQueue()
            uiSounds.playSurfaceOpen()
        },
        onOpenLyrics = { onShowLyricsPage() },
        onToggleLike = { detailTrack?.let { track -> onToggleLikeTrack(track) } },
        onAddToPlaylist = {
            detailTrack?.let { track ->
                onPlaylistPickerTrack(track)
                onRefreshUserPlaylists()
                uiSounds.playSurfaceOpen()
            }
        },
        onEnqueue = { detailTrack?.let { track -> onEnqueueTrack(track, false) } },
        onPlayNext = { detailTrack?.let { track -> onEnqueueTrack(track, true) } },
        onOpenArtist = { detailTrack?.let { track -> onOpenArtistForTrack(track) } },
        onOpenComments = { detailTrack?.let { track -> onOpenCommentsTrack(track) } },
        onSongPanelTop = { ratio -> controller.panelTopRatio = ratio },
    )
}

/** 资料库页签 UI 宿主。 */
@Composable
private fun ArchiveTabHost(
    colors: RhineColors,
    fonts: RhineFonts,
    visibleArchiveTabs: List<ArchiveTabSlot>,
    activeArchiveTab: ArchiveTabSlot,
    archiveTracks: List<MusicTrack>,
    selectedIdx: Int,
    trackListState: LazyListState,
    settings: RhineAppSettings,
    controller: OpticalSceneController,
    currentTrackKey: String,
    onActiveArchiveKey: (ArchiveSlotKey) -> Unit,
    onCloseCustomColumn: () -> Unit,
    onSelectedIdx: (Int) -> Unit,
    onDetailTargetPlaying: (Boolean) -> Unit,
    onIsDetail: (Boolean) -> Unit,
    onLoadAndPlayTrack: (Int, Boolean) -> Unit,
) {
    ArchiveScreen(
        colors = colors,
        fonts = fonts,
        visibleTabs = visibleArchiveTabs,
        activeTab = activeArchiveTab,
        onSelectTab = { tab ->
            onActiveArchiveKey(tab.key)
            onCloseCustomColumn()
            onSelectedIdx(0)
            controller.selectTrack(0)
        },
        tracks = archiveTracks,
        selectedIdx = selectedIdx,
        listState = trackListState,
        onPlayAll = {
            onSelectedIdx(0)
            controller.selectTrack(0)
            onLoadAndPlayTrack(0, true)
        },
        onSelectTrack = { idx ->
            onSelectedIdx(idx)
            controller.selectTrack(idx)
            onLoadAndPlayTrack(idx, true)
            if (!settings.keepListOnSwitch) {
                onDetailTargetPlaying(true)
                onIsDetail(true)
                controller.targetDetailMode = true
            }
        },
        onOpenDetail = {
            onDetailTargetPlaying(false)
            onIsDetail(true)
            controller.targetDetailMode = true
            val sel = archiveTracks.getOrNull(selectedIdx)
            if (settings.detailAutoplay && sel != null && sel.cacheKey != currentTrackKey) {
                onLoadAndPlayTrack(selectedIdx, true)
            }
        },
        onScrollStep = { delta -> controller.stepTrack(delta) },
        archiveMaskPercent = settings.archiveMaskPercent,
    )
}

/** 发现页签 UI 宿主。 */
@Composable
private fun DiscoverTabHost(
    colors: RhineColors,
    fonts: RhineFonts,
    settings: RhineAppSettings,
    discoverPlaylists: List<MusicPlaylistSummary>,
    currentFallbackTracks: List<MusicTrack>,
    scope: CoroutineScope,
    neteaseClient: NeteaseApiClient,
    qqClient: QqMusicApiClient,
    kugouClient: KugouApiClient,
    bodianClient: BodianApiClient,
    activeArchiveKey: ArchiveSlotKey,
    controller: OpticalSceneController,
    localTracks: List<MusicTrack>,
    sirenCatalog: List<MusicTrack>,
    onActiveArchiveKey: (ArchiveSlotKey) -> Unit,
    onSelectedIdx: (Int) -> Unit,
    onActiveNavTab: (MainNavTab) -> Unit,
    onCloseCustomColumn: () -> Unit,
    onOpenCustomColumn: (List<MusicTrack>, String, String) -> Unit,
    onLoadAndPlayTrackIn: (Int, Boolean, List<MusicTrack>) -> Unit,
) {
    DiscoverScreen(
        colors = colors,
        fonts = fonts,
        platform = settings.platform,
        playlists = discoverPlaylists,
        catalogTracks = currentFallbackTracks,
        onSelectPlaylist = { pl ->
            scope.launch {
                val plTracks = runCatching {
                    when (pl.platform) {
                        MusicPlatform.NETEASE -> neteaseClient.fetchPlaylistTracks(pl.id)
                        MusicPlatform.QQ -> qqClient.fetchToplistTracks(pl.id.toIntOrNull() ?: 26, 30)
                        MusicPlatform.KUGOU -> kugouClient.fetchRankTracks(pl.id, 30)
                        MusicPlatform.BODIAN -> bodianClient.fetchChartTracks(pl.id, 30)
                        else -> emptyList()
                    }
                }.getOrDefault(emptyList())
                if (plTracks.isNotEmpty()) {
                    onOpenCustomColumn(plTracks, "custom:" + pl.platform.id + ":pl:" + pl.id, pl.title)
                    if (activeArchiveKey == ArchiveSlotKey.SEARCH) {
                        onActiveArchiveKey(ArchiveSlotKey.LANE2)
                    }
                    onSelectedIdx(0)
                    controller.selectTrack(0)
                    onActiveNavTab(MainNavTab.ARCHIVE)
                    onLoadAndPlayTrackIn(0, true, plTracks)
                }
            }
        },
        onPlayTrack = { idx ->
            val list = if (settings.platform == MusicPlatform.LOCAL) localTracks else sirenCatalog
            onCloseCustomColumn()
            if (activeArchiveKey == ArchiveSlotKey.SEARCH) {
                onActiveArchiveKey(ArchiveSlotKey.LANE2)
            }
            val target = idx % maxOf(1, list.size.coerceAtMost(30))
            onSelectedIdx(target)
            controller.selectTrack(target)
            onLoadAndPlayTrackIn(idx, true, list)
        },
    )
}

/** 搜索页签 UI 宿主。 */
@Composable
private fun SearchTabHost(
    colors: RhineColors,
    fonts: RhineFonts,
    settings: RhineAppSettings,
    searchQuery: String,
    searchType: SearchType,
    searchResult: SearchResult?,
    isSearchingOnline: Boolean,
    searchHistory: List<String>,
    historyStore: RhineHistoryStore,
    currentFallbackTracks: List<MusicTrack>,
    neteaseLikedKeys: Set<String>,
    supportsLibraryActions: Boolean,
    supportsComments: Boolean,
    onQueryChange: (String) -> Unit,
    onSelectType: (SearchType) -> Unit,
    onApplyHistory: (String) -> Unit,
    onSearchHistory: (List<String>) -> Unit,
    onRunSearchPage: (String, SearchType, Int) -> Unit,
    onPlayFromList: (MusicTrack, List<MusicTrack>) -> Unit,
    onAlbumOpened: (MusicAlbum) -> Unit,
    onPlaylistOpened: (MusicPlaylistSummary) -> Unit,
    onArtistOpened: (MusicArtist) -> Unit,
    onLikeToggled: (MusicTrack) -> Unit,
    onPlaylistPickerTrack: (MusicTrack?) -> Unit,
    onRefreshUserPlaylists: () -> Unit,
    onCommentsOpened: (MusicTrack) -> Unit,
) {
    SearchScreen(
        colors = colors,
        fonts = fonts,
        platform = settings.platform,
        query = searchQuery,
        onQueryChange = { query -> onQueryChange(query) },
        searchType = searchType,
        onSelectType = { type -> onSelectType(type) },
        result = searchResult,
        isSearching = isSearchingOnline,
        history = searchHistory,
        onApplyHistory = { query -> onApplyHistory(query) },
        onClearHistory = {
            historyStore.clearSearch()
            onSearchHistory(historyStore.searchHistory())
        },
        fallbackTracks = currentFallbackTracks,
        likedKeys = neteaseLikedKeys,
        supportsLibraryActions = supportsLibraryActions,
        supportsComments = supportsComments,
        onRunSearch = { keyword, type -> onRunSearchPage(keyword, type, 1) },
        onLoadMore = {
            val q = searchQuery.trim()
            if (q.isNotEmpty()) {
                onRunSearchPage(q, searchType, (searchResult?.page ?: 1) + 1)
            }
        },
        onPlayTrack = { track ->
            val songs = searchResult?.takeIf { it.type == SearchType.SONG }?.tracks.orEmpty()
            val list = when {
                songs.any { it.cacheKey == track.cacheKey } -> songs
                currentFallbackTracks.any { it.cacheKey == track.cacheKey } -> currentFallbackTracks
                else -> listOf(track)
            }
            onPlayFromList(track, list)
        },
        onOpenAlbum = { album -> onAlbumOpened(album) },
        onOpenPlaylist = { pl -> onPlaylistOpened(pl) },
        onOpenArtist = { artist -> onArtistOpened(artist) },
        onToggleLike = { track -> onLikeToggled(track) },
        onAddToPlaylist = { track ->
            onPlaylistPickerTrack(track)
            onRefreshUserPlaylists()
        },
        onOpenComments = { track -> onCommentsOpened(track) },
    )
}

/** 设置页签 UI 宿主。 */
@Composable
private fun SettingsTabHost(
    colors: RhineColors,
    fonts: RhineFonts,
    settings: RhineAppSettings,
    context: Context,
    activeAccountLabel: String,
    isPlatformLoggedIn: Boolean,
    fps: Int,
    renderWidth: Int,
    renderHeight: Int,
    heroCdCount: Int,
    cacheSummaryText: String,
    audioCacheBytes: Long,
    updateStatus: String,
    searchHistory: List<String>,
    playHistory: List<SessionTrack>,
    neteaseUserPlaylists: List<MusicPlaylistSummary>,
    neteaseLikedIds: Set<String>,
    neteaseLikedTracks: List<MusicTrack>,
    onlineSearchResults: List<MusicTrack>,
    archiveTracks: List<MusicTrack>,
    settingsBanner: String,
    eapiOk: Boolean,
    scope: CoroutineScope,
    controller: OpticalSceneController,
    audioPlayer: RhineAudioPlayer,
    historyStore: RhineHistoryStore,
    coverCache: LruCache<String, Bitmap>,
    uiSounds: UiSoundFeedback,
    glViewRef: OpticalArchiveGlView?,
    neteaseClient: NeteaseApiClient,
    qqClient: QqMusicApiClient,
    kugouClient: KugouApiClient,
    bodianClient: BodianApiClient,
    systemDark: Boolean,
    onSettingsBanner: (String) -> Unit,
    onShowPlatformPicker: () -> Unit,
    onShowLoginOverlay: () -> Unit,
    onShowPlaylistManager: () -> Unit,
    onShowInitOverlay: () -> Unit,
    onActiveNavTab: (MainNavTab) -> Unit,
    onSearchHistory: (List<String>) -> Unit,
    onPlayHistory: (List<SessionTrack>) -> Unit,
    onAudioCacheBytes: (Long) -> Unit,
    onOnlineSearchResults: (List<MusicTrack>) -> Unit,
    onNeteaseLikedIds: (Set<String>) -> Unit,
    onNeteaseLikedTracks: (List<MusicTrack>) -> Unit,
    onNeteaseUserPlaylists: (List<MusicPlaylistSummary>) -> Unit,
    onUpdateSettings: ((RhineAppSettings) -> RhineAppSettings) -> Unit,
    onLoadPlatformData: (MusicPlatform) -> Unit,
    onStartQrFlow: (MusicPlatform) -> Unit,
    onStepVolumeAction: (Float) -> Unit,
    onCheckUpdate: (Boolean) -> Unit,
    onRefreshCacheSummary: () -> Unit,
    onRefreshUserPlaylists: () -> Unit,
) {
    val renderScaleSteps = listOf(50, 60, 75, 85, 90, 100)
    val versionName = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "V1.1.4"
    }.getOrDefault("V1.1.4")
    SettingsScreen(
        colors = colors,
        fonts = fonts,
        settings = settings,
        accountDisplayLabel = activeAccountLabel,
        isPlatformLoggedIn = isPlatformLoggedIn,
        fps = fps,
        renderWidth = renderWidth,
        renderHeight = renderHeight,
        heroCdCount = heroCdCount,
        cacheSummaryText = cacheSummaryText,
        audioCacheSummaryText = if (settings.audioCacheLimitMb <= 0) {
            "音频缓存 %.1f MiB · 已关闭".format(audioCacheBytes / 1_048_576.0)
        } else {
            "音频缓存 %.1f MiB / 上限 %d MiB".format(
                audioCacheBytes / 1_048_576.0,
                settings.audioCacheLimitMb,
            )
        },
        updateStatusText = updateStatus,
        searchHistoryCount = searchHistory.size,
        playHistoryCount = playHistory.size,
        playlistCount = neteaseUserPlaylists.size,
        eapiOk = eapiOk,
        loadedTrackCount = archiveTracks.size,
        versionLabel = versionName,
        statusBanner = settingsBanner,
        callbacks = SettingsCallbacks(
            onOpenPlatformPicker = { onShowPlatformPicker() },
            onOpenLogin = {
                onShowLoginOverlay()
                onStartQrFlow(settings.platform)
            },
            onLogout = {
                when (settings.platform) {
                    MusicPlatform.NETEASE -> {
                        neteaseClient.setCookieString("")
                        onUpdateSettings { it.copy(neteaseCookie = "", neteaseAccount = null) }
                        onNeteaseLikedTracks(emptyList())
                        onNeteaseUserPlaylists(emptyList())
                    }
                    MusicPlatform.QQ -> {
                        qqClient.setCredentialCookie("")
                        onUpdateSettings { it.copy(qqCookie = "") }
                    }
                    MusicPlatform.KUGOU -> {
                        kugouClient.setCredentialCookie("")
                        onUpdateSettings { it.copy(kugouCookie = "") }
                    }
                    MusicPlatform.BODIAN -> {
                        bodianClient.setCredentialString("")
                        onUpdateSettings { it.copy(bodianCookie = "") }
                    }
                    else -> Unit
                }
                onNeteaseLikedIds(emptySet())
                onLoadPlatformData(settings.platform)
            },
            onOpenPlaylistManager = {
                onRefreshUserPlaylists()
                onShowPlaylistManager()
                uiSounds.playSurfaceOpen()
            },
            onSelectQuality = { next ->
                onUpdateSettings { it.copy(soundQuality = next) }
            },
            onSelectAudioOutputPolicy = { next ->
                onUpdateSettings { it.copy(audioOutputPolicy = next) }
                onSettingsBanner("输出格式已切换为「${next.label}」，重新启动应用后生效")
            },
            onSelectAlternateSource = { enabled ->
                onUpdateSettings { it.copy(alternateSource = enabled) }
            },
            onSelectSinglePlayMode = { next ->
                onUpdateSettings { it.copy(singlePlayMode = next) }
            },
            onSelectDetailAutoplay = { enabled ->
                onUpdateSettings { it.copy(detailAutoplay = enabled) }
            },
            onSelectKeepListOnSwitch = { enabled ->
                onUpdateSettings { it.copy(keepListOnSwitch = enabled) }
            },
            onStepVolume = { delta -> onStepVolumeAction(delta / 100f) },
            onSelectLyricsTranslation = { enabled ->
                onUpdateSettings { it.copy(lyricsTranslation = enabled) }
            },
            onSelectLyricsWordHighlight = { enabled ->
                onUpdateSettings { it.copy(lyricsWordHighlight = enabled) }
            },
            onSelectUiSounds = { enabled ->
                onUpdateSettings { it.copy(uiSounds = enabled) }
            },
            onSelectShowLiked = { enabled -> onUpdateSettings { it.copy(showLikedTab = enabled) } },
            onSelectLane2 = { next ->
                onUpdateSettings { it.copy(lane2Mode = next) }
            },
            onSelectLane3 = { next ->
                onUpdateSettings { it.copy(lane3Mode = next) }
            },
            onSelectShowAlbums = { enabled -> onUpdateSettings { it.copy(showAlbumsTab = enabled) } },
            onSelectShowSearch = { enabled -> onUpdateSettings { it.copy(showSearchTab = enabled) } },
            onSelectThemeMode = { nextMode ->
                val nextDark = when (nextMode) {
                    ThemeMode.SYSTEM -> systemDark
                    ThemeMode.DARK -> true
                    ThemeMode.LIGHT -> false
                }
                onUpdateSettings { it.copy(themeMode = nextMode, isDark = nextDark) }
            },
            onStepArchiveMask = { delta ->
                val nextVal = (settings.archiveMaskPercent + delta).coerceIn(0, 100)
                onUpdateSettings { it.copy(archiveMaskPercent = nextVal) }
            },
            onSelectStartupAnimation = { enabled ->
                onUpdateSettings { it.copy(startupAnimation = enabled) }
            },
            onReplayInit = {
                onActiveNavTab(MainNavTab.ARCHIVE)
                // 浮层正在播时 showInitOverlay 不变，LaunchedEffect 不会重跑，这里直接重置时间轴。
                controller.startBoot()
                onShowInitOverlay()
            },
            onSelectVsync = { enabled ->
                onUpdateSettings { it.copy(vsyncEnabled = enabled) }
            },
            onStepRenderScale = { dir ->
                val curIdx = renderScaleSteps.indexOfFirst { it == settings.renderScalePercent }
                    .let { if (it >= 0) it else 3 }
                val nextScale = renderScaleSteps[(curIdx + dir).coerceIn(0, renderScaleSteps.lastIndex)]
                onUpdateSettings { it.copy(renderScalePercent = nextScale) }
            },
            onSelectAaMode = { next ->
                onUpdateSettings { it.copy(aaMode = next) }
            },
            onStepAaScale = { delta ->
                val nextScale = (settings.aaScalePercent + delta).coerceIn(100, 200)
                onUpdateSettings { it.copy(aaScalePercent = nextScale) }
            },
            onStepFsrSharpness = { delta ->
                val next = (settings.fsrSharpnessPercent + delta).coerceIn(0, 100)
                onUpdateSettings { it.copy(fsrSharpnessPercent = next) }
            },
            onSelectCdDetailScope = { next ->
                onUpdateSettings { it.copy(cdDetailScope = next) }
                onSettingsBanner("CD 细节视野已切换：${next.label}")
            },
            onSelectMotionMode = { next ->
                onUpdateSettings { it.copy(motionMode = next) }
            },
            onSelectAnimationSpeed = { next ->
                onUpdateSettings { it.copy(animationSpeed = next) }
                onSettingsBanner("其他动画播放速度已切换为 ${next.label}")
            },
            onSelectCdRotationSpeed = { next ->
                onUpdateSettings { it.copy(cdRotationSpeed = next) }
                onSettingsBanner("CD 与暂停键圆圈旋转速度已切换为 ${next.label}")
            },
            onSelectDiscRotation = { enabled ->
                onUpdateSettings { it.copy(discRotation = enabled) }
            },
            onClearCache = {
                coverCache.evictAll()
                glViewRef?.renderer?.clearCoverTextures()
                glViewRef?.renderer?.clearLabelTextures()
                context.cacheDir?.listFiles()
                    ?.filter { it.name != "audio" && it.name != "lyrics" }
                    ?.forEach { it.deleteRecursively() }
                onRefreshCacheSummary()
                onSettingsBanner("已清理封面与标签纹理及磁盘临时缓存")
            },
            onSelectAudioCacheLimit = { next ->
                onUpdateSettings { it.copy(audioCacheLimitMb = next) }
                onSettingsBanner(if (next <= 0) "音频缓存已关闭" else "音频缓存上限 $next MiB")
            },
            onClearAudioCache = {
                scope.launch {
                    audioPlayer.clearAudioCache()
                    onAudioCacheBytes(audioPlayer.audioCacheBytes())
                    onSettingsBanner("已清除音频缓存")
                }
            },
            onClearSearchHistory = {
                historyStore.clearSearch()
                onSearchHistory(historyStore.searchHistory())
                onOnlineSearchResults(emptyList())
                onSettingsBanner("已清空搜索历史")
            },
            onClearPlayHistory = {
                historyStore.clearPlay()
                onPlayHistory(historyStore.playHistory())
                onSettingsBanner("已清空播放历史")
            },
            onSelectPerformanceHud = { enabled ->
                onUpdateSettings { it.copy(showPerformanceHud = enabled) }
            },
            onSelectRenderProfiling = { enabled ->
                onUpdateSettings { it.copy(renderProfiling = enabled) }
            },
            onRestoreDefaults = {
                val restored = settings.restoredDefaults()
                onUpdateSettings { restored }
                onSettingsBanner("已恢复默认终端与渲染设置（登录状态已保留）")
            },
            onSelectCheckUpdate = { enabled ->
                onUpdateSettings { it.copy(checkUpdateOnStartup = enabled) }
            },
            onCheckUpdateNow = { onCheckUpdate(false) },
        ),
    )
}

/** 底部播放条与导航栏 UI 宿主。 */
@Composable
private fun BottomPlayerHost(
    colors: RhineColors,
    fonts: RhineFonts,
    currentTrackTitle: String,
    currentTrackSubtitle: String,
    currentCoverBmp: Bitmap?,
    isPlaying: Boolean,
    activeNavTab: MainNavTab,
    archiveTracks: List<MusicTrack>,
    currentPlayingTrack: MusicTrack?,
    selectedIdx: Int,
    controller: OpticalSceneController,
    audioPlayer: RhineAudioPlayer,
    durationMs: Long,
    onSelectedIdx: (Int) -> Unit,
    onDetailTargetPlaying: (Boolean) -> Unit,
    onIsDetail: (Boolean) -> Unit,
    onShowQueue: () -> Unit,
    onActiveNavTab: (MainNavTab) -> Unit,
    onLoadAndPlayTrack: (Int, Boolean) -> Unit,
    onStepPlayback: (Int) -> Unit,
) {
    BottomPlayerAndNav(
        colors = colors,
        fonts = fonts,
        currentTitle = currentTrackTitle,
        currentSubtitle = currentTrackSubtitle,
        currentCover = currentCoverBmp,
        isPlaying = isPlaying,
        activeNavTab = activeNavTab,
        onOpenDetail = {
            onDetailTargetPlaying(true)
            currentPlayingTrack?.let { playing ->
                val idx = archiveTracks.indexOfFirst { it.cacheKey == playing.cacheKey }
                if (idx >= 0) {
                    onSelectedIdx(idx)
                    controller.selectTrack(idx)
                }
            }
            onIsDetail(true)
            controller.targetDetailMode = true
        },
        onTogglePlay = {
            if (audioPlayer.isPlaying) {
                audioPlayer.togglePlayPause()
            } else if (currentTrackTitle == "等待音轨" || durationMs == 0L) {
                onLoadAndPlayTrack(selectedIdx, true)
            } else {
                audioPlayer.togglePlayPause()
            }
        },
        onNext = { onStepPlayback(1) },
        onOpenQueue = { onShowQueue() },
        onSelectNavTab = { navTab -> onActiveNavTab(navTab) },
    )
}

/** 歌词页 UI 宿主。 */
@Composable
private fun LyricsPageHost(
    colors: RhineColors,
    fonts: RhineFonts,
    currentPlayingTrack: MusicTrack?,
    detailTrack: MusicTrack?,
    currentCoverBmp: Bitmap?,
    currentTrackTitle: String,
    displayLyrics: LyricDocument,
    lyricDocKey: Any?,
    settings: RhineAppSettings,
    positionMs: Long,
    durationMs: Long,
    isPlaying: Boolean,
    playbackLoading: Boolean,
    neteaseLikedKeys: Set<String>,
    supportsLibraryActions: Boolean,
    currentQualityTag: String,
    playbackMode: PlaybackMode,
    lyricMessage: String?,
    lyricOffsetMs: Long,
    audioPlayer: RhineAudioPlayer,
    detailIdx: Int,
    uiSounds: UiSoundFeedback,
    onLoadAndPlayTrack: (Int, Boolean) -> Unit,
    onStepPlayback: (Int) -> Unit,
    onPositionMs: (Long) -> Unit,
    onToggleLikeTrack: (MusicTrack) -> Unit,
    onPlaybackMode: (PlaybackMode) -> Unit,
    onShowQueue: () -> Unit,
    onAdjustLyricOffset: (Long) -> Unit,
    onRefetchLyrics: () -> Unit,
    onShowLyricsPage: (Boolean) -> Unit,
) {
    val lyricsTrack = currentPlayingTrack ?: detailTrack
    LyricsPage(
        colors = colors,
        fonts = fonts,
        track = lyricsTrack,
        cover = currentCoverBmp,
        lyrics = displayLyrics,
        documentKey = lyricDocKey,
        showTranslation = settings.lyricsTranslation,
        showWordHighlight = settings.lyricsWordHighlight,
        positionMs = positionMs,
        durationMs = durationMs,
        isPlaying = isPlaying,
        isLoading = playbackLoading,
        isLiked = lyricsTrack != null &&
            neteaseLikedKeys.contains("${lyricsTrack.platform.id}:${lyricsTrack.id}"),
        canLike = supportsLibraryActions,
        qualityTag = currentQualityTag,
        playbackMode = playbackMode,
        lyricMessage = lyricMessage,
        lyricSourceLabel = null,
        onClose = { onShowLyricsPage(false) },
        onTogglePlay = {
            if (audioPlayer.isPlaying) {
                audioPlayer.togglePlayPause()
            } else if (currentTrackTitle == "等待音轨" || durationMs == 0L) {
                onLoadAndPlayTrack(detailIdx, true)
            } else {
                audioPlayer.togglePlayPause()
            }
        },
        onPrev = { onStepPlayback(-1) },
        onNext = { onStepPlayback(1) },
        onSeekTo = { ms ->
            audioPlayer.seekTo(ms)
            onPositionMs(ms)
        },
        onToggleLike = { lyricsTrack?.let { track -> onToggleLikeTrack(track) } },
        onCycleMode = { onPlaybackMode(playbackMode.next()) },
        onOpenQueue = {
            onShowQueue()
            uiSounds.playSurfaceOpen()
        },
        onAdjustOffset = { delta -> onAdjustLyricOffset(delta) },
        onResetOffset = { onAdjustLyricOffset(-lyricOffsetMs) },
        onRefetchLyrics = { onRefetchLyrics() },
        onCycleLyricSource = {},
    )
}

/** 播放队列浮层 UI 宿主。 */
@Composable
private fun QueueOverlayHost(
    colors: RhineColors,
    fonts: RhineFonts,
    archiveTracks: List<MusicTrack>,
    selectedIdx: Int,
    playbackMode: PlaybackMode,
    controller: OpticalSceneController,
    onPlaybackMode: (PlaybackMode) -> Unit,
    onSelectedIdx: (Int) -> Unit,
    onLoadAndPlayTrack: (Int, Boolean) -> Unit,
    onShowQueue: (Boolean) -> Unit,
    onRemoveFromQueue: (Int) -> Unit,
) {
    QueueOverlay(
        colors = colors,
        fonts = fonts,
        tracks = archiveTracks,
        selectedIdx = selectedIdx,
        playbackMode = playbackMode,
        onCycleMode = { onPlaybackMode(playbackMode.next()) },
        onJumpToTrack = { idx ->
            onSelectedIdx(idx)
            controller.selectTrack(idx)
            onLoadAndPlayTrack(idx, true)
            onShowQueue(false)
        },
        onRemoveTrack = { idx -> onRemoveFromQueue(idx) },
        onClose = { onShowQueue(false) },
    )
}

/** 评论浮层 UI 宿主。 */
@Composable
private fun CommentsOverlayHost(
    colors: RhineColors,
    fonts: RhineFonts,
    commentsTrack: MusicTrack?,
    comments: List<MusicComment>,
    commentsLoading: Boolean,
    commentsHot: Boolean,
    commentsHasMore: Boolean,
    commentsPage: Int,
    uiSounds: UiSoundFeedback,
    onCommentsHot: (Boolean) -> Unit,
    onComments: (List<MusicComment>) -> Unit,
    onLoadComments: (Int) -> Unit,
    onShowComments: (Boolean) -> Unit,
) {
    CommentsOverlay(
        colors = colors,
        fonts = fonts,
        trackTitle = commentsTrack?.title.orEmpty(),
        comments = comments,
        isLoading = commentsLoading,
        hotSort = commentsHot,
        hasMore = commentsHasMore,
        onToggleSort = {
            onCommentsHot(!commentsHot)
            onComments(emptyList())
            onLoadComments(1)
        },
        onLoadMore = { onLoadComments(commentsPage + 1) },
        onClose = {
            onShowComments(false)
            uiSounds.playSurfaceClose()
        },
    )
}

/** 歌单选择浮层 UI 宿主。 */
@Composable
private fun PlaylistPickerHost(
    colors: RhineColors,
    fonts: RhineFonts,
    pickTrack: MusicTrack,
    neteaseUserPlaylists: List<MusicPlaylistSummary>,
    playlistBusy: Boolean,
    uiSounds: UiSoundFeedback,
    onAddTrackToPlaylist: (MusicPlaylistSummary, MusicTrack) -> Unit,
    onPlaylistPickerTrack: (MusicTrack?) -> Unit,
    onCreatePlaylist: (String) -> Unit,
) {
    PlaylistPickerOverlay(
        colors = colors,
        fonts = fonts,
        trackTitle = pickTrack.title,
        playlists = neteaseUserPlaylists,
        isBusy = playlistBusy,
        onSelect = { pl ->
            onAddTrackToPlaylist(pl, pickTrack)
            onPlaylistPickerTrack(null)
        },
        onCreate = { name -> onCreatePlaylist(name) },
        onClose = {
            onPlaylistPickerTrack(null)
            uiSounds.playSurfaceClose()
        },
    )
}

/** 歌单管理浮层 UI 宿主。 */
@Composable
private fun PlaylistManagerHost(
    colors: RhineColors,
    fonts: RhineFonts,
    neteaseUserPlaylists: List<MusicPlaylistSummary>,
    playlistBusy: Boolean,
    uiSounds: UiSoundFeedback,
    onShowPlaylistManager: (Boolean) -> Unit,
    onOpenPlaylist: (MusicPlaylistSummary) -> Unit,
    onCreatePlaylist: (String) -> Unit,
    onRenamePlaylist: (MusicPlaylistSummary, String) -> Unit,
    onDeletePlaylist: (MusicPlaylistSummary) -> Unit,
) {
    PlaylistManagerOverlay(
        colors = colors,
        fonts = fonts,
        playlists = neteaseUserPlaylists,
        isBusy = playlistBusy,
        onOpen = { pl ->
            onShowPlaylistManager(false)
            onOpenPlaylist(pl)
        },
        onCreate = { name -> onCreatePlaylist(name) },
        onRename = { pl, name -> onRenamePlaylist(pl, name) },
        onDelete = { pl -> onDeletePlaylist(pl) },
        onClose = {
            onShowPlaylistManager(false)
            uiSounds.playSurfaceClose()
        },
    )
}

/** 歌手浮层 UI 宿主。 */
@Composable
private fun ArtistOverlayHost(
    colors: RhineColors,
    fonts: RhineFonts,
    artist: MusicArtist,
    artistSongs: List<MusicTrack>,
    artistAlbums: List<MusicAlbum>,
    artistLoading: Boolean,
    artistHasMoreSongs: Boolean,
    artistHasMoreAlbums: Boolean,
    uiSounds: UiSoundFeedback,
    onPlayFromList: (MusicTrack, List<MusicTrack>) -> Unit,
    onArtistOverlay: (MusicArtist?) -> Unit,
    onAlbumOpened: (MusicAlbum) -> Unit,
    onLoadMoreArtistSongs: () -> Unit,
    onLoadMoreArtistAlbums: () -> Unit,
) {
    ArtistOverlay(
        colors = colors,
        fonts = fonts,
        artist = artist,
        songs = artistSongs,
        albums = artistAlbums,
        isLoading = artistLoading,
        hasMoreSongs = artistHasMoreSongs,
        hasMoreAlbums = artistHasMoreAlbums,
        onPlayAll = {
            artistSongs.firstOrNull()?.let { track -> onPlayFromList(track, artistSongs) }
        },
        onPlayTrack = { idx ->
            artistSongs.getOrNull(idx)?.let { track -> onPlayFromList(track, artistSongs) }
        },
        onOpenAlbum = { album ->
            onArtistOverlay(null)
            onAlbumOpened(album)
        },
        onLoadMoreSongs = { onLoadMoreArtistSongs() },
        onLoadMoreAlbums = { onLoadMoreArtistAlbums() },
        onClose = {
            onArtistOverlay(null)
            uiSounds.playSurfaceClose()
        },
    )
}

/** 专辑浮层 UI 宿主。 */
@Composable
private fun AlbumOverlayHost(
    colors: RhineColors,
    fonts: RhineFonts,
    album: MusicAlbum,
    albumTracks: List<MusicTrack>,
    albumLoading: Boolean,
    uiSounds: UiSoundFeedback,
    onPlayFromList: (MusicTrack, List<MusicTrack>) -> Unit,
    onAlbumOverlay: (MusicAlbum?) -> Unit,
) {
    AlbumOverlay(
        colors = colors,
        fonts = fonts,
        album = album,
        tracks = albumTracks,
        isLoading = albumLoading,
        onPlayAll = {
            albumTracks.firstOrNull()?.let { track -> onPlayFromList(track, albumTracks) }
        },
        onPlayTrack = { idx ->
            albumTracks.getOrNull(idx)?.let { track -> onPlayFromList(track, albumTracks) }
        },
        onClose = {
            onAlbumOverlay(null)
            uiSounds.playSurfaceClose()
        },
    )
}

/** 平台切换浮层 UI 宿主。 */
@Composable
private fun PlatformPickerHost(
    colors: RhineColors,
    fonts: RhineFonts,
    settings: RhineAppSettings,
    activeArchiveKey: ArchiveSlotKey,
    controller: OpticalSceneController,
    onShowPlatformPicker: (Boolean) -> Unit,
    onCloseCustomColumn: () -> Unit,
    onOnlineSearchResults: (List<MusicTrack>) -> Unit,
    onActiveArchiveKey: (ArchiveSlotKey) -> Unit,
    onUpdateSettings: ((RhineAppSettings) -> RhineAppSettings) -> Unit,
    onSelectedIdx: (Int) -> Unit,
    onLoadPlatformData: (MusicPlatform) -> Unit,
) {
    PlatformPickerOverlay(
        colors = colors,
        fonts = fonts,
        currentPlatform = settings.platform,
        onSelectPlatform = { targetPlatform ->
            onShowPlatformPicker(false)
            if (targetPlatform != settings.platform) {
                onCloseCustomColumn()
                onOnlineSearchResults(emptyList())
                if (activeArchiveKey == ArchiveSlotKey.SEARCH) {
                    onActiveArchiveKey(ArchiveSlotKey.LANE2)
                }
                onUpdateSettings { it.copy(platform = targetPlatform) }
                onSelectedIdx(0)
                controller.selectTrack(0)
                onLoadPlatformData(targetPlatform)
            }
        },
        onClose = { onShowPlatformPicker(false) },
    )
}

/** 平台登录浮层 UI 宿主。 */
@Composable
private fun LoginOverlayHost(
    colors: RhineColors,
    fonts: RhineFonts,
    settings: RhineAppSettings,
    qrBitmap: Bitmap?,
    qrStatusText: String,
    scope: CoroutineScope,
    neteaseClient: NeteaseApiClient,
    qqClient: QqMusicApiClient,
    kugouClient: KugouApiClient,
    bodianClient: BodianApiClient,
    onUpdateSettings: ((RhineAppSettings) -> RhineAppSettings) -> Unit,
    onShowLoginOverlay: (Boolean) -> Unit,
    onLoadPlatformData: (MusicPlatform) -> Unit,
    onQrStatusText: (String) -> Unit,
    onStartQrFlow: (MusicPlatform) -> Unit,
) {
    PlatformLoginOverlay(
        colors = colors,
        fonts = fonts,
        platform = settings.platform,
        qrBitmap = qrBitmap,
        statusText = qrStatusText,
        onRefreshQr = { onStartQrFlow(settings.platform) },
        onImportCookie = { rawCookie ->
            scope.launch {
                val plat = settings.platform
                when (plat) {
                    MusicPlatform.NETEASE -> {
                        neteaseClient.setCookieString(rawCookie)
                        val acc = runCatching { neteaseClient.fetchAccount() }.getOrNull()
                        if (acc != null) {
                            onUpdateSettings { it.copy(neteaseCookie = rawCookie, neteaseAccount = acc) }
                            onShowLoginOverlay(false)
                            onLoadPlatformData(plat)
                        } else {
                            onQrStatusText("Cookie 校验失败，请检查 MUSIC_U")
                        }
                    }
                    MusicPlatform.QQ -> {
                        qqClient.setCredentialCookie(rawCookie)
                        if (qqClient.hasCredential()) {
                            onUpdateSettings { it.copy(qqCookie = rawCookie) }
                            onShowLoginOverlay(false)
                            onLoadPlatformData(plat)
                        } else {
                            onQrStatusText("请包含 uin 与 qm_keyst")
                        }
                    }
                    MusicPlatform.KUGOU -> {
                        kugouClient.setCredentialCookie(rawCookie)
                        if (kugouClient.hasCredential()) {
                            onUpdateSettings { it.copy(kugouCookie = rawCookie) }
                            onShowLoginOverlay(false)
                            onLoadPlatformData(plat)
                        } else {
                            onQrStatusText("请包含 userid 与 token")
                        }
                    }
                    MusicPlatform.BODIAN -> {
                        bodianClient.setCredentialString(rawCookie)
                        if (bodianClient.hasCredential()) {
                            onUpdateSettings { it.copy(bodianCookie = rawCookie) }
                            onShowLoginOverlay(false)
                            onLoadPlatformData(plat)
                        } else {
                            onQrStatusText("请包含 bodian_uid 与 bodian_token")
                        }
                    }
                    else -> Unit
                }
            }
        },
        onClose = { onShowLoginOverlay(false) },
    )
}

/** 顶部横幅提示 UI 宿主。 */
@Composable
private fun BannerHost(
    colors: RhineColors,
    fonts: RhineFonts,
    bannerText: String,
    playbackError: String,
    modifier: Modifier,
) {
    Box(
        modifier = modifier
            .statusBarsPadding()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .background(colors.surface)
            .border(0.8.dp, if (playbackError.isNotBlank()) colors.amber else colors.line)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text = bannerText,
            color = colors.ink,
            fontFamily = fonts.regular,
            fontSize = 11.sp,
        )
    }
}

/** 性能 HUD 卡片 UI 宿主。 */
@Composable
private fun PerformanceHudHost(
    colors: RhineColors,
    fonts: RhineFonts,
    fps: Int,
    renderWidth: Int,
    renderHeight: Int,
    heroCdCount: Int,
    rackCdCount: Int,
    settings: RhineAppSettings,
    modifier: Modifier,
) {
    PerformanceHudCard(
        colors = colors,
        fonts = fonts,
        fps = fps,
        renderWidth = renderWidth,
        renderHeight = renderHeight,
        heroCount = heroCdCount,
        rackCount = rackCdCount,
        aaLabel = if (settings.aaMode == AaMode.SSAA) "SSAA ${settings.aaScalePercent}%" else settings.aaMode.label,
        scopeLabel = settings.cdDetailScope.label,
        modifier = modifier,
    )
}

/** 开屏浮层 UI 宿主。 */
@Composable
private fun InitOverlayHost(
    controller: OpticalSceneController,
    colors: RhineColors,
    fonts: RhineFonts,
    onShowInitOverlay: (Boolean) -> Unit,
) {
    BootOverlay(
        bootElapsed = { controller.bootElapsed },
        bootActive = { controller.bootActive },
        colors = colors,
        fonts = fonts,
        onSkip = {
            controller.skipBoot()
            onShowInitOverlay(false)
        },
        onFinished = { onShowInitOverlay(false) },
    )
}

/** 3D 场景的一栏：一个歌单及其来源（资料库栏位或自定义歌单）。 */
private data class SceneColumn(
    val key: String,
    val title: String,
    val tracks: List<MusicTrack>,
    val tabKey: ArchiveSlotKey?,
)

/** 按标题关键字从已拉取的榜单列表里挑出榜单 ID，避免在界面层写死各平台榜单 ID。 */
private fun List<MusicPlaylistSummary>.pickChartId(vararg keywords: String): String? =
    firstOrNull { chart -> keywords.any { chart.title.contains(it, ignoreCase = true) } }?.id

/** mm:ss（详情页非当前曲目的时长文本）。 */
/** 跨平台补词时的同录音判定：标题一致、歌手有交集、时长差不超过 2 秒（对齐 Qt sameRecording）。 */
private fun sameRecordingForLyrics(track: MusicTrack, candidate: MusicTrack): Boolean {
    fun norm(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }
    if (norm(track.title) != norm(candidate.title)) return false
    val sourceArtists = track.artist.split('/', '&', ',', '、').map { norm(it) }.filter { it.isNotEmpty() }
    val candidateArtists = candidate.artist.split('/', '&', ',', '、').map { norm(it) }.filter { it.isNotEmpty() }
    if (sourceArtists.isNotEmpty() && candidateArtists.isNotEmpty() &&
        sourceArtists.none { it in candidateArtists } && candidateArtists.none { it in sourceArtists }
    ) {
        return false
    }
    if (track.durationMs > 0L && candidate.durationMs > 0L &&
        kotlin.math.abs(track.durationMs - candidate.durationMs) > 2000L
    ) {
        return false
    }
    return true
}

private fun stampDuration(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    return "%02d:%02d".format(totalSec / 60, totalSec % 60)
}

private fun sliceLoop(source: List<MusicTrack>, start: Int, count: Int): List<MusicTrack> {
    if (source.isEmpty()) return emptyList()
    return List(minOf(count, source.size)) { offset ->
        source[(start + offset) % source.size]
    }
}
