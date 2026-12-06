package rhine.music.database;

import com.kenny.rmd4a.app.R;

import android.app.Activity;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 系统媒体控件的后端：MediaSession + MediaStyle 通知 + 音频焦点。
 *
 * 只用 framework API（minSdk 28 起全部可用），不引 androidx——Qt 生成的 Gradle 工程里
 * 加第三方依赖要走另一条路，没必要为一个通知引一串传递依赖。
 *
 * 线程约定：C++ 侧（Qt 主线程 qtMainLoopThread）通过 start/update/stop 三个静态方法驱动，
 * MediaSession 回调、通知按钮与音频焦点回调跑在 Android 主 Looper；共享状态由 focusLock 保护。
 * 回到 C++ 用 native mediaAction()，由 C++ 侧队列到 Qt 事件循环。
 *
 * 通知按钮的命令通过 PendingIntent.getService 发回本服务，在 onStartCommand 里
 * 转成与 iOS MPRemoteCommandCenter 相同的动作字符串（resume/pause/next/prev），
 * 经 native mediaAction() 交给 Host::mediaAction，最终走与桌面快捷键完全相同的通路。
 */
public class RhineMediaService extends Service {
    private static final String CHANNEL_ID = "playback";
    private static final int NOTIFICATION_ID = 1;
    private static final ExecutorService coverDecodeExecutor = Executors.newSingleThreadExecutor();
    private static final AtomicLong coverDecodeGeneration = new AtomicLong(0L);
    private static final String ACTION_PLAY = "rhine.media.PLAY";
    private static final String ACTION_PAUSE = "rhine.media.PAUSE";
    private static final String ACTION_NEXT = "rhine.media.NEXT";
    private static final String ACTION_PREV = "rhine.media.PREV";
    private static final String ACTION_SEEK = "rhine.media.SEEK";

    /** 由 C++ 实现（AndroidMediaSession.cpp），把动作队列回 Qt 事件循环。 */
    private static native void mediaAction(String action);

    private static final String TAG = "RhineMedia";
    private static final int INTERRUPT_NONE = 0;
    private static final int INTERRUPT_TRANSIENT = 1;
    private static final int INTERRUPT_LOSS = 2;
    /** 外部音视频暂停/退出后再等一拍确认音频总线空闲，避免切集、缓冲或拖动进度条时抢回焦点闪烁。 */
    private static final long LOSS_RESUME_DEBOUNCE_MS = 1200L;
    private static final long FOREGROUND_RESUME_DELAY_MS = 350L;
    private static final long LOSS_WATCH_INTERVAL_MS = 600L;
    private static final long CALL_MODE_RETRY_MS = 1500L;
    private static final long PAUSE_ACK_GRACE_MS = 450L;
    /** 自身暂停后 AudioFlinger 混音尾部有短暂残留，满该窗口才把 isMusicActive() 视为外部播放器所开。 */
    private static final long AUDIO_TAIL_SETTLE_MS = 450L;
    private static final long MAX_LOSS_WATCH_MS = 30L * 60L * 1000L;

    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final Object focusLock = new Object();
    private static RhineMediaService instance;
    private static MediaSession session;
    private static AudioManager audioManager;
    private static AudioFocusRequest focusRequest;
    private static BroadcastReceiver noisyReceiver;
    private static boolean playing;
    /** 被外部打断后的待恢复状态：TRANSIENT 等系统 AUDIOFOCUS_GAIN；LOSS 监听外部播放结束再主动恢复。 */
    private static int interruptMode = INTERRUPT_NONE;
    private static String focusTrackKey = "";
    private static boolean sawExternalPlayback;
    private static boolean pauseConfirmed;
    private static boolean foregroundResumePending;
    private static long interruptGeneration;
    private static long ignorePlayingUpdatesUntilMs;
    private static long musicActiveTrustAtMs;
    private static long lossStartedAtMs;
    private static long quietSinceMs;
    private static boolean playbackCallbackRegistered;
    private static Runnable pendingLossCheck;
    private static Application registeredApp;
    private static Application.ActivityLifecycleCallbacks activityCallbacks;
    private static final AudioManager.AudioPlaybackCallback playbackCallback =
            new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                    onPlaybackConfigsUpdated(configs);
                }
            };
    private static String title = "";
    private static String artist = "";
    private static String album = "";
    private static long positionMs;
    private static long durationMs;
    /** 封面由 C++ 下载到应用私有目录后传路径过来；路径变化才重新解码位图。 */
    private static String coverPath = "";
    private static String coverBitmapPath = "";
    private static android.graphics.Bitmap coverBitmap;
    private static long coverBitmapGeneration = 0L;
    /** 通知内容只在变化时重建；进度走 PlaybackState，锁屏/手环会自己读，不必每秒 notify。 */
    private static String notifiedKey = "";

    /** C++ 侧入口：确保前台服务已启动。重复调用无害。 */
    public static void start(Context context) {
        if (instance != null) {
            return;
        }
        Intent intent = new Intent(context, RhineMediaService.class);
        context.startForegroundService(intent);
    }

    private static String trackKeyLocked(String t, String a, String al) {
        return (t == null ? "" : t) + "\0" + (a == null ? "" : a) + "\0" + (al == null ? "" : al);
    }

    /** C++ 侧入口：上报播放状态与元数据。title 为空或时长为 0 表示播放已清空（转待机）。 */
    public static void update(boolean playingNow, long position, long duration, String mediaTitle,
            String mediaArtist, String mediaAlbum, String mediaCoverPath) {
        String nextTitle = mediaTitle == null ? "" : mediaTitle;
        String nextArtist = mediaArtist == null ? "" : mediaArtist;
        String nextAlbum = mediaAlbum == null ? "" : mediaAlbum;
        boolean delayedPauseNeeded = false;
        synchronized (focusLock) {
            String nextKey = trackKeyLocked(nextTitle, nextArtist, nextAlbum);
            boolean stalePlayingAfterFocusPause = playingNow
                    && interruptMode != INTERRUPT_NONE
                    && nextKey.equals(focusTrackKey)
                    && !pauseConfirmed
                    && SystemClock.elapsedRealtime() < ignorePlayingUpdatesUntilMs;
            positionMs = position;
            durationMs = duration;
            title = nextTitle;
            artist = nextArtist;
            album = nextAlbum;
            if (!stalePlayingAfterFocusPause) {
                if (!nextKey.equals(focusTrackKey) || nextTitle.isEmpty() || duration <= 0) {
                    clearInterruptionLocked();
                }
                playing = playingNow;
                if (playing) {
                    clearInterruptionLocked();
                    ignorePlayingUpdatesUntilMs = 0L;
                    if (acquireFocusLocked() == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
                        armInterruptionLocked(INTERRUPT_TRANSIENT);
                        delayedPauseNeeded = true;
                    }
                } else {
                    ignorePlayingUpdatesUntilMs = 0L;
                    pauseConfirmed = true;
                }
            }
        }
        if (delayedPauseNeeded) {
            mediaAction("pause");
        }
        // 只在路径变化时把位图解码丢到后台单线程执行；位图替换与旧图回收统一推回 Android 主线程。
        String nextCover = mediaCoverPath == null ? "" : mediaCoverPath;
        boolean coverChanged = false;
        long generation = coverDecodeGeneration.get();
        synchronized (focusLock) {
            if (!nextCover.equals(coverPath)) {
                coverPath = nextCover;
                coverChanged = true;
                generation = coverDecodeGeneration.incrementAndGet();
            }
        }
        if (coverChanged) {
            final long taskGeneration = generation;
            final String decodePath = nextCover;
            mainHandler.post(() -> {
                if (coverDecodeGeneration.get() != taskGeneration) {
                    return;
                }
                if (decodePath.isEmpty() || !decodePath.equals(coverBitmapPath)) {
                    if (coverBitmap != null || !coverBitmapPath.isEmpty()) {
                        coverBitmap = null;
                        coverBitmapPath = "";
                        ++coverBitmapGeneration;
                    }
                    RhineMediaService service = instance;
                    if (service != null) {
                        service.publish();
                    }
                }
            });
            if (!decodePath.isEmpty()) {
                coverDecodeExecutor.execute(() -> {
                    final android.graphics.Bitmap decoded = android.graphics.BitmapFactory.decodeFile(decodePath);
                    mainHandler.post(() -> {
                        if (coverDecodeGeneration.get() != taskGeneration) {
                            return;
                        }
                        coverBitmap = decoded;
                        coverBitmapPath = decodePath;
                        ++coverBitmapGeneration;
                        RhineMediaService service = instance;
                        if (service != null) {
                            service.publish();
                        }
                    });
                });
            }
            return;
        }
        mainHandler.post(() -> {
            RhineMediaService service = instance;
            if (service != null) {
                service.publish();
            }
        });
    }

    /**
     * C++ 侧入口：播放被清空（切页/停止）。服务与通知保持前台待机——这是应用保活的根：
     * 前台服务 + mediaPlayback 类型让系统在无播放时也不回收进程，下次打开立即可续播。
     * 只释放音频焦点（暂停/空闲时占着焦点会拦住其它应用出声）。
     */
    public static void stop() {
        synchronized (focusLock) {
            playing = false;
            positionMs = 0;
            ignorePlayingUpdatesUntilMs = 0L;
            clearInterruptionLocked();
            releaseFocusLocked();
        }
        RhineMediaService service = instance;
        if (service != null) {
            mainHandler.post(service::publish);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        session = new MediaSession(this, "RHINE MUSIC DATABASE");
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                commandByUser("resume");
            }

            @Override
            public void onPause() {
                pauseByUser();
            }

            @Override
            public void onSkipToNext() {
                commandByUser("next");
            }

            @Override
            public void onSkipToPrevious() {
                commandByUser("prev");
            }

            @Override
            public void onSeekTo(long pos) {
                // 进度条拖动（锁屏/通知栏/穿戴设备）：毫秒经动作字符串直达播放器。
                mediaAction(ACTION_SEEK + ":" + Math.max(0, pos));
            }
        });
        // 耳机/蓝牙按键的媒体按钮由会话接管。
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setActive(true);

        noisyReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // 拔掉耳机/断开蓝牙：外放突然响起很扰人，直接暂停并清除自动恢复标记。
                pauseByUser();
            }
        };
        registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));

        Application app = getApplication();
        if (app != null && activityCallbacks == null) {
            Application.ActivityLifecycleCallbacks callbacks = new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

                @Override
                public void onActivityStarted(Activity activity) {}

                @Override
                public void onActivityResumed(Activity activity) {
                    onAppForeground();
                }

                @Override
                public void onActivityPaused(Activity activity) {}

                @Override
                public void onActivityStopped(Activity activity) {}

                @Override
                public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

                @Override
                public void onActivityDestroyed(Activity activity) {}
            };
            app.registerActivityLifecycleCallbacks(callbacks);
            synchronized (focusLock) {
                registeredApp = app;
                activityCallbacks = callbacks;
            }
        }

        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "播放",
                NotificationManager.IMPORTANCE_LOW));

        // startForeground 的权限缺失会让 onCreate 直接抛 SecurityException 并杀掉整个
        // 应用（真机已实测）。媒体控件是锦上添花的能力：失败只降级为无通知，播放与会话
        // 控制不受影响。
        try {
            boolean initPlaying;
            String initTitle;
            String initArtist;
            String initAlbum;
            synchronized (focusLock) {
                initPlaying = playing;
                initTitle = title;
                initArtist = artist;
                initAlbum = album;
            }
            startForeground(NOTIFICATION_ID, buildNotification(initPlaying, initTitle, initArtist, initAlbum));
        } catch (Exception e) {
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACTION_PLAY:
                    commandByUser("resume");
                    break;
                case ACTION_PAUSE:
                    pauseByUser();
                    break;
                case ACTION_NEXT:
                    commandByUser("next");
                    break;
                case ACTION_PREV:
                    commandByUser("prev");
                    break;
                case ACTION_SEEK:
                    mediaAction(ACTION_SEEK + ":" + intent.getLongExtra("position", 0));
                    break;
                default:
                    break;
            }
        }
        // START_STICKY：被系统/厂商管控击杀后自动复活（intent 为 null，仅恢复待机态）。
        // 配合 START_NOT_STICKY 的旧语义变化：复活后的服务没有可播放内容，publish 待机。
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (noisyReceiver != null) {
            unregisterReceiver(noisyReceiver);
            noisyReceiver = null;
        }
        synchronized (focusLock) {
            clearInterruptionLocked();
            ignorePlayingUpdatesUntilMs = 0L;
            if (registeredApp != null && activityCallbacks != null) {
                registeredApp.unregisterActivityLifecycleCallbacks(activityCallbacks);
                registeredApp = null;
                activityCallbacks = null;
            }
        }
        releaseFocus();
        if (session != null) {
            session.release();
            session = null;
        }
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static void commandByUser(String action) {
        synchronized (focusLock) {
            clearInterruptionLocked();
            ignorePlayingUpdatesUntilMs = 0L;
            if ("pause".equals(action)) {
                playing = false;
                releaseFocusLocked();
            }
        }
        mediaAction(action);
    }

    private static void pauseByUser() {
        commandByUser("pause");
    }

    private static void onAppForeground() {
        synchronized (focusLock) {
            if (interruptMode == INTERRUPT_LOSS && canAutoResumeLocked()) {
                Log.i(TAG, "app foregrounded while interrupted; scheduling resume check");
                foregroundResumePending = true;
                scheduleLossCheckLocked(FOREGROUND_RESUME_DELAY_MS);
            }
        }
    }

    /** 播放时申请独占焦点；返回值供中断恢复逻辑判断立即获焦、延迟获焦或被拒。 */
    private static int acquireFocusLocked() {
        if (focusRequest != null) {
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
        if (audioManager == null) {
            return AudioManager.AUDIOFOCUS_REQUEST_FAILED;
        }
        AudioFocusRequest request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(RhineMediaService::onFocusChange, mainHandler)
                .build();
        int granted = audioManager.requestAudioFocus(request);
        if (granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                || granted == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            focusRequest = request;
        }
        return granted;
    }

    private static void releaseFocusLocked() {
        if (focusRequest != null && audioManager != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
            focusRequest = null;
        }
    }

    private static void releaseFocus() {
        synchronized (focusLock) {
            releaseFocusLocked();
        }
    }

    private static boolean canAutoResumeLocked() {
        return interruptMode != INTERRUPT_NONE
                && !playing
                && !title.isEmpty()
                && durationMs > 0
                && trackKeyLocked(title, artist, album).equals(focusTrackKey);
    }

    private static boolean isMixerSettledLocked(long now) {
        return pauseConfirmed && now >= musicActiveTrustAtMs;
    }

    private static boolean isCallActiveLocked() {
        return audioManager != null && audioManager.getMode() != AudioManager.MODE_NORMAL;
    }

    private static boolean isNonMusicInterruptingUsage(int usage) {
        switch (usage) {
            case AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE:
            case AudioAttributes.USAGE_ASSISTANT:
            case AudioAttributes.USAGE_VOICE_COMMUNICATION:
            case AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING:
            case AudioAttributes.USAGE_ALARM:
                return true;
            default:
                // 跳过 USAGE_MEDIA / USAGE_GAME / USAGE_UNKNOWN：Bilibili 等播放器视频内暂停后
                // 会保留 state:paused 的配置在列表中导致公开 API 无法区分；活跃媒体流统一由 isMusicActive() 判定。
                return false;
        }
    }

    private static boolean hasNonMusicConfigLocked(List<AudioPlaybackConfiguration> configs) {
        if (configs == null) {
            return false;
        }
        for (AudioPlaybackConfiguration cfg : configs) {
            if (cfg == null) {
                continue;
            }
            AudioAttributes attrs = cfg.getAudioAttributes();
            if (attrs != null && isNonMusicInterruptingUsage(attrs.getUsage())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExternalAudioBusyNowLocked(List<AudioPlaybackConfiguration> configs, long now) {
        return isCallActiveLocked()
                || hasNonMusicConfigLocked(configs)
                || (isMixerSettledLocked(now) && audioManager != null && audioManager.isMusicActive());
    }

    private static void cancelLossCheckLocked() {
        if (pendingLossCheck != null) {
            mainHandler.removeCallbacks(pendingLossCheck);
            pendingLossCheck = null;
        }
    }

    private static void scheduleLossCheckLocked(long delayMs) {
        cancelLossCheckLocked();
        final long expectedGen = interruptGeneration;
        Runnable check = () -> evaluateLossResume(expectedGen);
        pendingLossCheck = check;
        mainHandler.postDelayed(check, delayMs);
    }

    private static void registerPlaybackCallbackLocked() {
        if (!playbackCallbackRegistered && audioManager != null) {
            audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler);
            playbackCallbackRegistered = true;
        }
    }

    private static void unregisterPlaybackCallbackLocked() {
        if (playbackCallbackRegistered && audioManager != null) {
            audioManager.unregisterAudioPlaybackCallback(playbackCallback);
            playbackCallbackRegistered = false;
        }
    }

    private static void clearInterruptionLocked() {
        interruptMode = INTERRUPT_NONE;
        focusTrackKey = "";
        sawExternalPlayback = false;
        pauseConfirmed = false;
        foregroundResumePending = false;
        ignorePlayingUpdatesUntilMs = 0L;
        musicActiveTrustAtMs = 0L;
        lossStartedAtMs = 0L;
        quietSinceMs = 0L;
        ++interruptGeneration;
        cancelLossCheckLocked();
        unregisterPlaybackCallbackLocked();
    }

    private static void armInterruptionLocked(int mode) {
        long now = SystemClock.elapsedRealtime();
        interruptMode = mode;
        focusTrackKey = trackKeyLocked(title, artist, album);
        playing = false;
        ignorePlayingUpdatesUntilMs = now + PAUSE_ACK_GRACE_MS;
        musicActiveTrustAtMs = now + AUDIO_TAIL_SETTLE_MS;
        pauseConfirmed = false;
        foregroundResumePending = false;
        sawExternalPlayback = false;
        lossStartedAtMs = now;
        quietSinceMs = 0L;
        ++interruptGeneration;
        cancelLossCheckLocked();
        if (mode == INTERRUPT_LOSS) {
            registerPlaybackCallbackLocked();
            scheduleLossCheckLocked(LOSS_WATCH_INTERVAL_MS);
        } else {
            unregisterPlaybackCallbackLocked();
        }
    }

    private static boolean updateLossWatchLocked(List<AudioPlaybackConfiguration> configs) {
        if (interruptMode != INTERRUPT_LOSS || playing) {
            unregisterPlaybackCallbackLocked();
            return false;
        }
        if (!canAutoResumeLocked()) {
            clearInterruptionLocked();
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        if (!isMixerSettledLocked(now)) {
            scheduleLossCheckLocked(Math.max(50L, musicActiveTrustAtMs - now + 20L));
            return false;
        }
        if (isExternalAudioBusyNowLocked(configs, now)) {
            if (!sawExternalPlayback) {
                Log.i(TAG, "external audio playback active after focus loss");
            }
            sawExternalPlayback = true;
            foregroundResumePending = false;
            quietSinceMs = 0L;
            if (now - lossStartedAtMs < MAX_LOSS_WATCH_MS) {
                scheduleLossCheckLocked(isCallActiveLocked() ? CALL_MODE_RETRY_MS : LOSS_WATCH_INTERVAL_MS);
            }
            return false;
        }
        if (!foregroundResumePending) {
            if (!sawExternalPlayback) {
                if (now - lossStartedAtMs < MAX_LOSS_WATCH_MS) {
                    scheduleLossCheckLocked(LOSS_WATCH_INTERVAL_MS);
                }
                return false;
            }
            if (quietSinceMs == 0L) {
                quietSinceMs = now;
                Log.i(TAG, "external audio playback ended; scheduling resume check");
                scheduleLossCheckLocked(LOSS_RESUME_DEBOUNCE_MS);
                return false;
            }
            long elapsedQuiet = now - quietSinceMs;
            if (elapsedQuiet < LOSS_RESUME_DEBOUNCE_MS) {
                scheduleLossCheckLocked(LOSS_RESUME_DEBOUNCE_MS - elapsedQuiet);
                return false;
            }
        }
        int granted = acquireFocusLocked();
        if (granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            clearInterruptionLocked();
            Log.i(TAG, "focus re-acquired after external playback ended; resuming");
            return true;
        }
        if (granted == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            interruptMode = INTERRUPT_TRANSIENT;
            sawExternalPlayback = false;
            foregroundResumePending = false;
            pauseConfirmed = true;
            quietSinceMs = 0L;
            ++interruptGeneration;
            cancelLossCheckLocked();
            unregisterPlaybackCallbackLocked();
            Log.i(TAG, "delayed focus granted on resume attempt; waiting AUDIOFOCUS_GAIN");
            return false;
        }
        clearInterruptionLocked();
        Log.i(TAG, "focus re-acquire failed; cancelling auto-resume");
        return false;
    }

    private static void onPlaybackConfigsUpdated(List<AudioPlaybackConfiguration> configs) {
        boolean shouldResume;
        synchronized (focusLock) {
            shouldResume = updateLossWatchLocked(configs);
        }
        if (shouldResume) {
            mediaAction("resume");
        }
    }

    private static void evaluateLossResume(long expectedGen) {
        boolean shouldResume;
        synchronized (focusLock) {
            if (expectedGen != interruptGeneration || interruptMode != INTERRUPT_LOSS) {
                return;
            }
            pendingLossCheck = null;
            List<AudioPlaybackConfiguration> configs =
                    audioManager != null ? audioManager.getActivePlaybackConfigurations() : null;
            shouldResume = updateLossWatchLocked(configs);
        }
        if (shouldResume) {
            mediaAction("resume");
        }
    }

    private static void onFocusChange(int change) {
        String actionToSend = null;
        synchronized (focusLock) {
            if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                if (playing || interruptMode != INTERRUPT_NONE) {
                    armInterruptionLocked(INTERRUPT_TRANSIENT);
                    actionToSend = "pause";
                    Log.i(TAG, "AUDIOFOCUS_LOSS_TRANSIENT -> pause");
                }
            } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                boolean canResume = canAutoResumeLocked();
                clearInterruptionLocked();
                ignorePlayingUpdatesUntilMs = 0L;
                if (canResume) {
                    actionToSend = "resume";
                    Log.i(TAG, "AUDIOFOCUS_GAIN -> resume");
                }
            } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
                // Bilibili 等视频/短视频应用经常以 AUDIOFOCUS_GAIN（-1）抢焦点并移除监听，之后不再回调 GAIN。
                // 仅在正在播放或已处于等待恢复状态时记录目标曲目，监听外部播放结束后自动申请夺回焦点续播；
                // 手动暂停后再被抢焦点则绝不触发误续播。
                boolean trackValid = !title.isEmpty() && durationMs > 0;
                if ((playing || interruptMode != INTERRUPT_NONE) && trackValid) {
                    armInterruptionLocked(INTERRUPT_LOSS);
                    actionToSend = "pause";
                    Log.i(TAG, "AUDIOFOCUS_LOSS while playing -> pause & watch playback (sawActive="
                            + sawExternalPlayback + ")");
                } else {
                    clearInterruptionLocked();
                    playing = false;
                    Log.i(TAG, "AUDIOFOCUS_LOSS while manually paused/idle -> release focus only");
                }
                releaseFocusLocked();
            }
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK 不暂停：音乐应用被语音导航压低音量即可。
        }
        if (actionToSend != null) {
            mediaAction(actionToSend);
        }
    }

    /** 同步 PlaybackState、MediaMetadata 与通知；仅在 Android 主 Looper 执行，通过快照锁读取状态。 */
    private void publish() {
        if (session == null) {
            return;
        }
        boolean isPlaying;
        long pos;
        long dur;
        String currentTitle;
        String currentArtist;
        String currentAlbum;
        String currentCoverPath;
        synchronized (focusLock) {
            isPlaying = playing;
            pos = positionMs;
            dur = durationMs;
            currentTitle = title;
            currentArtist = artist;
            currentAlbum = album;
            currentCoverPath = coverPath;
        }
        android.media.MediaMetadata.Builder metadata = new android.media.MediaMetadata.Builder()
                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE,
                        currentTitle.isEmpty() ? "未在播放" : currentTitle)
                .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, currentArtist)
                .putString(android.media.MediaMetadata.METADATA_KEY_ALBUM, currentAlbum)
                .putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, dur);
        if (coverBitmap != null && !coverBitmap.isRecycled()) {
            // 同步写入 ALBUM_ART / ART / DISPLAY_ICON，兼容各版本 Android 通知栏与锁屏卡片背景提取。
            metadata.putBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART, coverBitmap);
            metadata.putBitmap(android.media.MediaMetadata.METADATA_KEY_ART, coverBitmap);
            metadata.putBitmap(android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON, coverBitmap);
        }
        session.setMetadata(metadata.build());

        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(isPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        pos, isPlaying ? 1f : 0f)
                .build());

        // 通知内容（标题/歌手/实际解码封面代数/播放态）变化才重建，避免解码前用同一路径提前锁死 notifiedKey。
        String key = (isPlaying ? "1" : "0") + "|" + currentTitle + "|" + currentArtist + "|" + currentAlbum + "|"
                + coverBitmapGeneration;
        if (!key.equals(notifiedKey)) {
            notifiedKey = key;
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                    .notify(NOTIFICATION_ID, buildNotification(isPlaying, currentTitle, currentArtist, currentAlbum));
        }
    }

    private Notification buildNotification(boolean isPlaying, String currentTitle, String currentArtist,
            String currentAlbum) {
        // 跳转回应用本体：QtActivity 是 manifest 里的入口，点通知回到面板。
        Intent contentIntent = getPackageManager().getLaunchIntentForPackage(getPackageName());
        PendingIntent contentPending = contentIntent == null
                ? null
                : PendingIntent.getActivity(this, 0, contentIntent,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        // 待机（title 空）时保持前台通知，ongoing 恒为 true：可滑掉的通知会被系统视为
        // 用户不再需要前台服务，随即将进程降级回收——与保活目标相反。
        // 通知与锁屏/息屏小图标只能用纯白透明底单色剪影，若传彩色不透明的启动器图标，
        // 系统按 alpha 遮罩着色后会变成实心白块或不可见。
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_rhine)
                .setColor(0xFF777B60)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentTitle(currentTitle.isEmpty() ? "未在播放" : currentTitle)
                .setContentText(currentTitle.isEmpty()
                        ? "点按回到面板"
                        : (currentArtist.isEmpty() ? currentAlbum
                                                   : currentArtist + (currentAlbum.isEmpty() ? "" : " · " + currentAlbum)))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(actionNotification(ACTION_PREV, "上一曲", android.R.drawable.ic_media_previous))
                .addAction(isPlaying
                        ? actionNotification(ACTION_PAUSE, "暂停", android.R.drawable.ic_media_pause)
                        : actionNotification(ACTION_PLAY, "播放", android.R.drawable.ic_media_play))
                .addAction(actionNotification(ACTION_NEXT, "下一曲", android.R.drawable.ic_media_next))
                .setStyle(new Notification.MediaStyle()
                        .setShowActionsInCompactView(0, 1, 2)
                        .setMediaSession(session.getSessionToken()));
        if (contentPending != null) {
            builder.setContentIntent(contentPending);
        }
        if (coverBitmap != null && !coverBitmap.isRecycled()) {
            builder.setLargeIcon(coverBitmap);
        } else {
            builder.setLargeIcon(Icon.createWithResource(this, getApplicationInfo().icon));
        }
        return builder.build();
    }

    private Notification.Action actionNotification(String action, String label, int icon) {
        Intent intent = new Intent(this, RhineMediaService.class).setAction(action);
        PendingIntent pending = PendingIntent.getService(this, action.hashCode(), intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        // Icon 版构造器替代了 API 23 起过时的资源 id 版本。
        return new Notification.Action.Builder(Icon.createWithResource(this, icon), label, pending)
                .build();
    }
}
