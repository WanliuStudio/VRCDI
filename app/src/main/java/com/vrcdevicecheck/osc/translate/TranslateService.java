package com.vrcdevicecheck.osc.translate;

import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.widget.Toast;

import com.vrcdevicecheck.osc.R;
import com.vrcdevicecheck.osc.TranslateSettingsActivity;
import com.vrcdevicecheck.osc.data.AppSettings;
import com.vrcdevicecheck.osc.osc.ChatboxArbiter;
import com.vrcdevicecheck.osc.osc.ChatboxFormatter;
import com.vrcdevicecheck.osc.osc.OscSender;
import com.vrcdevicecheck.osc.util.LocaleHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 语音翻译前台服务（microphone 类型）+ 会话状态机。
 *
 * 职责：
 *  - 承载悬浮麦克风球（OverlayMicBall）与常驻通知；
 *  - 管理麦克风会话：正向（点按自动断句 / 按住说话）与反向监听（外放拾音，可同时常驻）；
 *  - 把录到的 WAV 交给单线程 executor 调 DeepSeek ASR + 翻译；
 *  - 正向译文按格式整理后经 ChatboxArbiter 发到 VRChat，反向译文只更新悬浮窗（可选同步 Chatbox）；
 *  - 通过 isReportSuppressed() 告诉 ReporterService：翻译进行中先别往 Chatbox 发设备状态/歌词。
 *
 * 重要：服务必须由可见的 Activity（语音翻译设置页）调用 start() 启动，
 * 这样 microphone 前台服务才拿得到「使用时」麦克风权限；悬浮球只做开关，不会从后台另起服务。
 */
public class TranslateService extends Service implements OverlayMicBall.Callback {

    public static final String ACTION_START = "com.vrcdevicecheck.osc.translate.action.START";
    public static final String ACTION_STOP = "com.vrcdevicecheck.osc.translate.action.STOP";

    private static final String CHANNEL_ID = "vrcdi_translate";
    private static final int NOTIF_ID = 1002;
    /** 译文发出后保持不被设备上报覆盖的时间窗 */
    private static final long HOLD_MS = 6000L;

    private static volatile TranslateService instance;
    private static volatile boolean running;
    private static volatile long holdUntilMs = 0L;

    // ---- 界面线程读写、上层可读的状态 ----
    private volatile boolean forwardRecording;
    private volatile boolean forwardProcessing;
    private volatile boolean reverseActive;

    private TranslateSettings settings;
    private AppSettings appSettings;
    private OverlayMicBall overlay;
    private ExecutorService executor;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger reversePending = new AtomicInteger(0);

    private MicSession session;
    private boolean forwardFinishPending;
    private boolean destroyed;
    private PowerManager.WakeLock wakeLock;

    // ---------------- 静态查询 ----------------

    public static boolean isRunning() {
        return running;
    }

    /**
     * 设备状态 / 歌词上报是否需要暂停上屏。
     * 仅当：服务在跑 + 用户开了开关 + （正在录正向 / 正在翻译 / 刚发完译文 6 秒内）。
     * 反向监听只在真的发 Chatbox 时才会经 holdUntil 影响到上报；只看悬浮字幕不抢 Chatbox。
     */
    public static boolean isReportSuppressed() {
        TranslateService s = instance;
        if (s == null || !running) return false;
        TranslateSettings ts = s.settings;
        if (ts != null && !ts.isPauseReportDuringTranslate()) return false;
        return s.forwardRecording || s.forwardProcessing
                || System.currentTimeMillis() < holdUntilMs;
    }

    public static void start(Context context) {
        Intent intent = new Intent(context, TranslateService.class).setAction(ACTION_START);
        context.startForegroundService(intent);
    }

    public static void stop(Context context) {
        try {
            context.startService(new Intent(context, TranslateService.class).setAction(ACTION_STOP));
        } catch (Throwable t) {
            try {
                context.stopService(new Intent(context, TranslateService.class));
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------- 生命周期 ----------------

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        settings = new TranslateSettings(this);
        appSettings = new AppSettings(this);
        executor = Executors.newSingleThreadExecutor();
        createChannel();
        TranslateLog.init(this);
        TranslateLog.i("Svc", "onCreate sdk=" + Build.VERSION.SDK_INT
                + " device=" + Build.MANUFACTURER + " " + Build.MODEL
                + " targetSdk=" + getApplicationInfo().targetSdkVersion);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        TranslateLog.i("Svc", "onStartCommand action=" + action + " running=" + running);
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startAsForeground();
        if (!running) {
            running = true;
            destroyed = false;
            // 不在这里长持唤醒锁：只在真正录音/翻译/反向监听时持有，空闲时释放（见 updateWakeLock）
            if (overlay == null) {
                overlay = new OverlayMicBall(this, settings, this);
            }
            boolean shown = overlay.show();
            TranslateLog.i("Svc", "overlay.show=" + shown + " canDrawOverlays="
                    + android.provider.Settings.canDrawOverlays(this));
            if (!shown) {
                Toast.makeText(this, R.string.translate_err_overlay_permission, Toast.LENGTH_LONG).show();
                stopSelf();
                return START_NOT_STICKY;
            }
            overlay.setTriggerMode(settings.getTriggerMode());
            updateOverlayIdle();
            overlay.setReverseChecked(false);
            if (settings.isReverseOn()) {
                if (settings.hasApiKey() && hasMicPermission()) {
                    startReverse();
                } else {
                    TranslateLog.w("Svc", "restore reverse failed: hasKey=" + settings.hasApiKey()
                            + " micPerm=" + hasMicPermission());
                    settings.setReverseOn(false);
                    overlay.setReverseChecked(false);
                }
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        TranslateLog.i("Svc", "onDestroy");
        destroyed = true;
        running = false;
        holdUntilMs = 0L;
        forwardRecording = false;
        forwardProcessing = false;
        reverseActive = false;
        if (session != null) {
            session.stop();
            session = null;
        }
        if (executor != null) {
            executor.shutdownNow();
        }
        if (overlay != null) {
            overlay.hide();
            overlay = null;
        }
        releaseWakeLock();
        if (instance == this) instance = null;
        stopForeground(true);
        super.onDestroy();
    }

    // ---------------- 悬浮球回调（主线程） ----------------

    @Override
    public void onForwardTap() {
        TranslateLog.i("Svc", "onForwardTap rec=" + forwardRecording + " proc=" + forwardProcessing
                + " rev=" + reverseActive + " screenOn=" + isScreenInteractive());
        if (!running || destroyed) return;
        if (forwardProcessing) {
            TranslateLog.i("Svc", "onForwardTap ignored: still processing previous segment");
            return;
        }
        if (forwardRecording) {
            // 再点一次：手动结束当前段
            TranslateLog.i("Svc", "onForwardTap -> finishNow");
            if (session != null) {
                session.finishNow();
            } else {
                forwardFinishPending = true;
            }
            return;
        }
        if (!ensureReady()) return;
        startForward(MicSession.MODE_FORWARD_AUTO);
    }

    @Override
    public void onHoldStart() {
        TranslateLog.i("Svc", "onHoldStart rec=" + forwardRecording + " proc=" + forwardProcessing);
        if (!running || destroyed) return;
        if (forwardProcessing || forwardRecording) return;
        if (!ensureReady()) return;
        startForward(MicSession.MODE_FORWARD_HOLD);
    }

    @Override
    public void onHoldEnd() {
        TranslateLog.i("Svc", "onHoldEnd rec=" + forwardRecording);
        if (!running || destroyed) return;
        if (!forwardRecording) return;
        if (session != null && session.getMode() == MicSession.MODE_FORWARD_HOLD) {
            session.finishNow();
        } else if (session == null) {
            forwardFinishPending = true;
        }
    }

    @Override
    public void onHoldCancel() {
        TranslateLog.i("Svc", "onHoldCancel rec=" + forwardRecording);
        if (!running || destroyed) return;
        if (!forwardRecording) return;
        if (session != null && session.getMode() == MicSession.MODE_FORWARD_HOLD) {
            session.stop();
            session = null;
            forwardRecording = false;
            forwardFinishPending = false;
            updateWakeLock();
            restoreAfterCancel();
        }
    }

    @Override
    public void onReverseToggle(final boolean on) {
        TranslateLog.i("Svc", "onReverseToggle on=" + on);
        if (!running || destroyed) return;
        if (on) {
            if (!ensureReady()) {
                settings.setReverseOn(false);
                if (overlay != null) overlay.setReverseChecked(false);
                return;
            }
            settings.setReverseOn(true);
            if (!forwardRecording && !forwardProcessing) {
                startReverse();
            }
            // 正在正向时：等正向结束后的 afterForwardEnd() 会自动启动反向
        } else {
            settings.setReverseOn(false);
            if (reverseActive) {
                stopReverseSession();
                if (!forwardRecording && !forwardProcessing) {
                    updateOverlayIdle();
                }
            }
        }
    }

    // ---------------- 正向流程 ----------------

    private void startForward(final int mode) {
        TranslateLog.i("Svc", "startForward mode=" + (mode == MicSession.MODE_FORWARD_HOLD ? "HOLD" : "AUTO")
                + " sens=" + settings.getSensitivity() + " revActive=" + reverseActive);
        logEnv("startForward");
        forwardRecording = true;
        forwardFinishPending = false;
        updateWakeLock();
        // 反向监听和正向共用麦克风：先停掉反向，等正向结束后自动恢复
        boolean hadReverse = reverseActive || session != null;
        if (hadReverse) {
            if (session != null) {
                session.stop();
                session = null;
            }
            reverseActive = false;
        }
        renderState(OverlayMicBall.STATE_RECORDING,
                str(mode == MicSession.MODE_FORWARD_HOLD
                        ? R.string.translate_status_hold_recording
                        : R.string.translate_status_recording));
        if (hadReverse) {
            // 给旧 AudioRecord 一点释放时间，避免两个采集会话打架
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    createForwardSession(mode);
                }
            }, 140L);
        } else {
            createForwardSession(mode);
        }
    }

    private void createForwardSession(int mode) {
        if (destroyed || !running || !forwardRecording) return;
        MicSession s = new MicSession(this, mode, settings.getSensitivity(), micListener);
        session = s;
        s.start();
        if (forwardFinishPending) {
            forwardFinishPending = false;
            s.finishNow();
        }
    }

    private final MicSession.Listener micListener = new MicSession.Listener() {
        @Override
        public void onSegment(final byte[] wav, final int mode) {
            TranslateLog.i("Svc", "onSegment received bytes=" + wav.length + " mode=" + mode);
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (destroyed || !running) return;
                    if (mode == MicSession.MODE_REVERSE) {
                        submitReverse(wav);
                    } else {
                        submitForward(wav);
                    }
                }
            });
        }

        @Override
        public void onError(final int code, final int mode) {
            TranslateLog.w("Svc", "onError code=" + code + " mode=" + mode);
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (destroyed || !running) return;
                    if (mode == MicSession.MODE_REVERSE) {
                        reverseActive = false;
                        session = null;
                        updateWakeLock();
                        // 麦克风出错（被占用/权限没了）就别继续反向监听了，避免死循环报错
                        settings.setReverseOn(false);
                        if (overlay != null) overlay.setReverseChecked(false);
                        showErrorTemporarily(mapMicError(code));
                    } else {
                        forwardRecording = false;
                        forwardFinishPending = false;
                        session = null;
                        updateWakeLock();
                        showErrorTemporarily(mapMicError(code));
                        afterForwardEnd(true);
                    }
                }
            });
        }
    };

    private void submitForward(final byte[] wav) {
        if (executor == null || executor.isShutdown()) return;
        TranslateLog.i("Svc", "submitForward wavBytes=" + wav.length);
        forwardRecording = false;
        forwardFinishPending = false;
        session = null;
        forwardProcessing = true;
        updateWakeLock();
        renderState(OverlayMicBall.STATE_PROCESSING, str(R.string.translate_status_processing));
        executor.execute(new Runnable() {
            @Override
            public void run() {
                doForward(wav);
            }
        });
    }

    private void doForward(byte[] wav) {
        final TranslateProvider asrProvider = settings.getAsrProvider();
        final TranslateProvider mtProvider = settings.getMtProvider();
        final String asrBase = settings.effectiveBaseUrl(asrProvider);
        final String asrModel = settings.effectiveModel(asrProvider);
        final String asrKey = settings.getKeyFor(asrProvider);
        final String mtBase = settings.effectiveBaseUrl(mtProvider);
        final String mtModel = settings.effectiveModel(mtProvider);
        final String mtKey = settings.getKeyFor(mtProvider);
        final String ip = appSettings.getTargetIp();
        final int port = appSettings.getTargetPort();
        final boolean sound = appSettings.isNotificationSound();

        final int mode = settings.getOutputMode();
        TranslateLog.i("Svc", "doForward start wavBytes=" + wav.length + " target=" + ip + ":" + port
                + " asr=" + asrProvider.id + " mt=" + mtProvider.id + " mtModel=" + mtModel
                + " mode=" + mode + " multi=" + settings.getMultiLangs()
                + " think=" + (settings.isThinkingEnabled() ? settings.getThinkingEffort() : "off")
                + " prompt=" + (settings.getForwardPrompt().isEmpty() ? "default" : "custom")
                + " quotaUsed=" + settings.getUsedToday()
                + "/" + settings.getDailyLimit());
        long tStart = SystemClock.uptimeMillis();
        long tAsr = 0;
        long tTrans = 0;

        boolean typing = false;
        boolean failed = false;
        String error = null;
        String doneText = null;
        try {
            if (!settings.tryConsumeQuota()) {
                failed = true;
                error = str(R.string.translate_err_quota, settings.getDailyLimit());
                TranslateLog.w("Svc", "quota exceeded, abort forward");
            } else {
                if (ip != null && !ip.trim().isEmpty()) {
                    ChatboxArbiter.sendTyping(this, ip, port, true);
                    typing = true;
                }
                TranslateLog.i("Svc", "ASR request start provider=" + asrProvider.id);
                String src = transcribeWithFallback(asrProvider, asrBase, asrModel, asrKey, wav);
                tAsr = SystemClock.uptimeMillis();
                // 隐私：日志只记长度，不写识别原文（调试日志会落入文件并可被分享）
                TranslateLog.i("Svc", "ASR ok in " + (tAsr - tStart) + "ms, textLen=" + src.length());

                List<String> dstLangCodes = new ArrayList<String>();
                if (mode == TranslateSettings.MODE_MULTILINGUAL) {
                    dstLangCodes.addAll(settings.getMultiLangs());
                } else {
                    dstLangCodes.add(settings.getForwardDst());
                }
                List<String> translations = new ArrayList<String>();
                for (String dstCode : dstLangCodes) {
                    String t = translateWithFallback(mtProvider, mtBase, mtModel, mtKey, src,
                            settings.getForwardSrc(), dstCode, true);
                    translations.add(t);
                    TranslateLog.i("Svc", "translate ok lang=" + dstCode + " textLen=" + t.length());
                }
                tTrans = SystemClock.uptimeMillis();
                TranslateLog.i("Svc", "translate ok in " + (tTrans - tAsr) + "ms, langs=" + dstLangCodes.size());

                String formatted;
                if (mode == TranslateSettings.MODE_MULTILINGUAL) {
                    formatted = ChatboxFormatter.formatMultilingual(src, translations);
                } else {
                    formatted = ChatboxFormatter.format(src, translations.get(0),
                            mode == TranslateSettings.MODE_BILINGUAL);
                }
                String joined = joinTranslations(translations);
                TranslateLog.i("Svc", "chatbox formatted len="
                        + ChatboxFormatter.codePointLength(formatted));
                TranslateHistory.add(false, src, joined);

                if (ip == null || ip.trim().isEmpty()) {
                    failed = true;
                    error = str(R.string.translate_err_no_target);
                    TranslateLog.w("Svc", "forward failed: target ip empty");
                } else {
                    OscSender.Result r = ChatboxArbiter.sendText(this, ip, port, formatted, sound);
                    TranslateLog.i("Svc", "chatbox send ok=" + r.ok + " bytes=" + r.bytes
                            + " msg=" + r.message + " total=" + (SystemClock.uptimeMillis() - tStart) + "ms");
                    if (!r.ok) {
                        failed = true;
                        error = str(R.string.translate_err_send, r.message == null ? "" : r.message);
                    } else {
                        holdUntilMs = System.currentTimeMillis() + HOLD_MS;
                        doneText = joined;
                    }
                }
            }
        } catch (DeepSeekClient.ApiException e) {
            failed = true;
            error = mapApiError(e);
            TranslateLog.e("Svc", "forward ApiException kind=" + DeepSeekClient.kindName(e.kind)
                    + " http=" + e.httpCode + " detail=" + e.detail, e);
        } catch (Throwable t) {
            failed = true;
            error = str(R.string.translate_err_unknown, t.getClass().getSimpleName());
            TranslateLog.e("Svc", "forward unexpected error", t);
        } finally {
            if (typing && ip != null && !ip.trim().isEmpty()) {
                ChatboxArbiter.sendTyping(this, ip, port, false);
            }
        }

        final boolean fFailed = failed;
        final String fError = error;
        final String fDone = doneText;
        main.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                forwardProcessing = false;
                updateWakeLock();
                if (fFailed) {
                    showErrorTemporarily(fError);
                    afterForwardEnd(true);
                } else {
                    if (reverseActive) {
                        renderState(OverlayMicBall.STATE_REVERSE_ON,
                                str(R.string.translate_status_sent, fDone));
                    } else {
                        renderState(OverlayMicBall.STATE_IDLE,
                                str(R.string.translate_status_sent, fDone));
                    }
                    if (overlay != null) overlay.renderHistory();
                    try {
                        Toast.makeText(TranslateService.this,
                                str(R.string.translate_status_sent, fDone), Toast.LENGTH_SHORT).show();
                    } catch (Throwable ignored) {
                    }
                    afterForwardEnd(false);
                }
            }
        });
    }

    private void afterForwardEnd(boolean delayForError) {
        if (destroyed || !running) return;
        if (settings.isReverseOn()) {
            long delay = delayForError ? 1500L : 900L;
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (destroyed || !running) return;
                    if (forwardRecording || forwardProcessing || reverseActive) return;
                    if (settings.isReverseOn()) startReverse();
                }
            }, delay);
        } else if (!delayForError) {
            // 状态已由调用方设置，这里不用动
        }
    }

    private void restoreAfterCancel() {
        if (destroyed || !running) return;
        if (settings.isReverseOn()) {
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed && running && !forwardRecording && !forwardProcessing && !reverseActive) {
                        startReverse();
                    }
                }
            }, 160L);
        } else {
            updateOverlayIdle();
        }
    }

    // ---------------- 反向流程 ----------------

    private void startReverse() {
        if (destroyed || !running || reverseActive) return;
        if (!settings.isReverseOn()) return;
        if (forwardRecording || forwardProcessing) return;
        if (!settings.hasAsrKey() || !settings.hasMtKey() || !hasMicPermission()) {
            TranslateLog.w("Svc", "startReverse aborted: hasAsrKey=" + settings.hasAsrKey()
                    + " hasMtKey=" + settings.hasMtKey()
                    + " micPerm=" + hasMicPermission());
            settings.setReverseOn(false);
            if (overlay != null) overlay.setReverseChecked(false);
            return;
        }
        if (!settings.isAsrConfigured() || !settings.isMtConfigured()) {
            TranslateLog.w("Svc", "startReverse aborted: provider config incomplete asr="
                    + settings.getAsrProviderId() + " mt=" + settings.getMtProviderId());
            settings.setReverseOn(false);
            if (overlay != null) overlay.setReverseChecked(false);
            showErrorTemporarily(str(R.string.translate_err_provider_incomplete));
            return;
        }
        if (!settings.hasQuota()) {
            TranslateLog.w("Svc", "startReverse aborted: daily quota reached");
            settings.setReverseOn(false);
            if (overlay != null) overlay.setReverseChecked(false);
            showErrorTemporarily(str(R.string.translate_err_quota, settings.getDailyLimit()));
            return;
        }
        if (session != null) {
            session.stop();
            session = null;
        }
        TranslateLog.i("Svc", "startReverse sens=" + settings.getSensitivity()
                + " dst=" + settings.getReverseDst() + " toChatbox=" + settings.isReverseToChatbox());
        logEnv("startReverse");
        MicSession s = new MicSession(this, MicSession.MODE_REVERSE, settings.getSensitivity(), micListener);
        session = s;
        reverseActive = true;
        updateWakeLock();
        s.start();
        if (overlay != null) overlay.setReverseChecked(true);
        renderState(OverlayMicBall.STATE_REVERSE_ON, str(R.string.translate_status_reverse_listening));
    }

    private void stopReverseSession() {
        TranslateLog.i("Svc", "stopReverseSession reverseActive=" + reverseActive);
        reverseActive = false;
        if (session != null) {
            session.stop();
            session = null;
        }
        updateWakeLock();
    }

    private void submitReverse(final byte[] wav) {
        if (executor == null || executor.isShutdown()) return;
        if (!settings.isReverseOn()) return;
        if (reversePending.incrementAndGet() > 2) {
            reversePending.decrementAndGet();
            TranslateLog.w("Svc", "reverse backlog > 2, drop segment");
            return;
        }
        TranslateLog.i("Svc", "submitReverse wavBytes=" + wav.length + " pending=" + reversePending.get());
        executor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    doReverse(wav);
                } finally {
                    reversePending.decrementAndGet();
                }
            }
        });
    }

    private void doReverse(byte[] wav) {
        final TranslateProvider asrProvider = settings.getAsrProvider();
        final TranslateProvider mtProvider = settings.getMtProvider();
        final String asrBase = settings.effectiveBaseUrl(asrProvider);
        final String asrModel = settings.effectiveModel(asrProvider);
        final String asrKey = settings.getKeyFor(asrProvider);
        final String mtBase = settings.effectiveBaseUrl(mtProvider);
        final String mtModel = settings.effectiveModel(mtProvider);
        final String mtKey = settings.getKeyFor(mtProvider);
        final String ip = appSettings.getTargetIp();
        final int port = appSettings.getTargetPort();
        final boolean sound = appSettings.isNotificationSound();
        boolean failed = false;
        boolean quotaExceeded = false;
        String error = null;
        String srcResult = null;
        String transResult = null;
        long tStart = SystemClock.uptimeMillis();
        try {
            if (!settings.tryConsumeQuota()) {
                failed = true;
                quotaExceeded = true;
                error = str(R.string.translate_err_quota, settings.getDailyLimit());
                TranslateLog.w("Svc", "reverse quota exceeded");
            } else {
                TranslateLog.i("Svc", "reverse ASR start wavBytes=" + wav.length
                        + " provider=" + asrProvider.id + " mt=" + mtProvider.id);
                String src = transcribeWithFallback(asrProvider, asrBase, asrModel, asrKey, wav);
                long tAsr = SystemClock.uptimeMillis();
                String trans = translateWithFallback(mtProvider, mtBase, mtModel, mtKey, src,
                        "auto", settings.getReverseDst(), false);
                long tTrans = SystemClock.uptimeMillis();
                TranslateLog.i("Svc", "reverse ok asr=" + (tAsr - tStart) + "ms srcLen="
                        + (src == null ? 0 : src.length()) + " trans=" + (tTrans - tAsr)
                        + "ms dstLen=" + (trans == null ? 0 : trans.length())
                        + " dstCode=" + settings.getReverseDst());
                TranslateHistory.add(true, src, trans);
                srcResult = src;
                transResult = trans;
                if (settings.isReverseToChatbox()) {
                    if (ip == null || ip.trim().isEmpty()) {
                        failed = true;
                        error = str(R.string.translate_err_no_target);
                        TranslateLog.w("Svc", "reverse->chatbox failed: target ip empty");
                    } else {
                        String formatted = ChatboxFormatter.format(src, trans,
                                settings.getOutputMode() != TranslateSettings.MODE_TRANSLATION_ONLY);
                        OscSender.Result r = ChatboxArbiter.sendText(this, ip, port, formatted, sound);
                        TranslateLog.i("Svc", "reverse chatbox send ok=" + r.ok + " msg=" + r.message);
                        if (!r.ok) {
                            failed = true;
                            error = str(R.string.translate_err_send, r.message == null ? "" : r.message);
                        } else {
                            holdUntilMs = System.currentTimeMillis() + HOLD_MS;
                        }
                    }
                }
            }
        } catch (DeepSeekClient.ApiException e) {
            failed = true;
            error = mapApiError(e);
            TranslateLog.e("Svc", "reverse ApiException kind=" + DeepSeekClient.kindName(e.kind)
                    + " http=" + e.httpCode + " detail=" + e.detail, e);
        } catch (Throwable t) {
            failed = true;
            error = str(R.string.translate_err_unknown, t.getClass().getSimpleName());
            TranslateLog.e("Svc", "reverse unexpected error", t);
        }

        final boolean fFailed = failed;
        final boolean fQuota = quotaExceeded;
        final String fError = error;
        final String fTrans = transResult;
        main.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                if (overlay != null) overlay.renderHistory();
                if (fQuota) {
                    // 额度用尽：关掉反向监听并记住开关状态，别让麦克风一直开着重复报错
                    settings.setReverseOn(false);
                    if (overlay != null) overlay.setReverseChecked(false);
                    stopReverseSession();
                }
                if (forwardRecording || forwardProcessing) return; // 正向优先，不抢状态
                if (fQuota) {
                    updateOverlayIdle();
                    showErrorTemporarily(fError);
                } else if (fFailed) {
                    showErrorTemporarily(fError);
                } else if (reverseActive) {
                    renderState(OverlayMicBall.STATE_REVERSE_ON,
                            str(R.string.translate_status_reverse_heard, fTrans));
                }
            }
        });
    }

    // ---------------- 状态与错误 ----------------

    private boolean ensureReady() {
        if (!settings.hasAsrKey() || !settings.hasMtKey()) {
            TranslateLog.w("Svc", "ensureReady: missing api key asr=" + settings.hasAsrKey()
                    + " mt=" + settings.hasMtKey());
            showErrorTemporarily(str(R.string.translate_err_no_key));
            return false;
        }
        if (!settings.isAsrConfigured() || !settings.isMtConfigured()) {
            TranslateLog.w("Svc", "ensureReady: provider config incomplete asr=" + settings.getAsrProviderId()
                    + " mt=" + settings.getMtProviderId());
            showErrorTemporarily(str(R.string.translate_err_provider_incomplete));
            return false;
        }
        if (!hasMicPermission()) {
            TranslateLog.w("Svc", "ensureReady: no RECORD_AUDIO permission");
            showErrorTemporarily(str(R.string.translate_err_no_mic_permission));
            return false;
        }
        if (appSettings.getTargetIp().trim().isEmpty()) {
            TranslateLog.w("Svc", "ensureReady: target ip empty");
            showErrorTemporarily(str(R.string.translate_err_no_target));
            return false;
        }
        if (!settings.hasQuota()) {
            TranslateLog.w("Svc", "ensureReady: quota exceeded used=" + settings.getUsedToday()
                    + " limit=" + settings.getDailyLimit());
            showErrorTemporarily(str(R.string.translate_err_quota, settings.getDailyLimit()));
            return false;
        }
        return true;
    }

    private boolean hasMicPermission() {
        return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void renderState(int state, String text) {
        if (overlay != null) overlay.setBallState(state, text);
    }

    private void updateOverlayIdle() {
        if (overlay == null) return;
        if (reverseActive) {
            renderState(OverlayMicBall.STATE_REVERSE_ON, str(R.string.translate_status_reverse_listening));
        } else {
            int idleRes = settings.getTriggerMode() == TranslateSettings.TRIGGER_HOLD
                    ? R.string.translate_status_idle_hold : R.string.translate_status_idle;
            renderState(OverlayMicBall.STATE_IDLE, str(idleRes));
        }
    }

    private void showErrorTemporarily(final String msg) {
        if (overlay == null) return;
        final String text = msg == null ? str(R.string.translate_err_unknown, "") : msg;
        TranslateLog.w("Svc", "ERROR shown: " + text);
        renderState(OverlayMicBall.STATE_ERROR, text);
        // 面板收着的时候也要能看见错误原因（Key/权限/目标地址/限流/没听清……）
        try {
            Toast.makeText(this, text, Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) {
        }
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (destroyed || !running) return;
                if (forwardRecording || forwardProcessing) return;
                if (reverseActive) {
                    renderState(OverlayMicBall.STATE_REVERSE_ON, str(R.string.translate_status_reverse_listening));
                } else if (!settings.isReverseOn()) {
                    updateOverlayIdle();
                } else if (!forwardProcessing && !forwardRecording) {
                    // 反向想开着但没跑起来（Key/额度/权限问题），回到空闲
                    updateOverlayIdle();
                }
            }
        }, 2800L);
    }

    private String mapMicError(int code) {
        return TranslateErrors.micError(this, code);
    }

    // ---------------- 备用方案（DeepSeek，默认关闭） ----------------

    private boolean canFallbackAsr(TranslateProvider primary) {
        if (primary == null || !settings.isAsrFallbackEnabled()) return false;
        if (TranslateProvider.FALLBACK_ASR_ID.equals(primary.id)) return false;
        TranslateProvider fb = TranslateProvider.findAsr(TranslateProvider.FALLBACK_ASR_ID);
        return settings.isProviderConfigured(fb);
    }

    private String transcribeWithFallback(TranslateProvider primary, String base, String model,
                                          String key, byte[] wav) throws DeepSeekClient.ApiException {
        try {
            return DeepSeekClient.transcribe(primary, base, model, key, wav);
        } catch (DeepSeekClient.ApiException e) {
            // 空识别（没人说话/没听清）不触发备用，避免白花一次调用
            if (e.kind == DeepSeekClient.ERR_EMPTY || !canFallbackAsr(primary)) throw e;
            TranslateProvider fb = TranslateProvider.findAsr(TranslateProvider.FALLBACK_ASR_ID);
            TranslateLog.w("Svc", "ASR fallback: primary=" + primary.id + " failed kind="
                    + DeepSeekClient.kindName(e.kind) + " http=" + e.httpCode
                    + " detail=" + e.detail + " -> " + fb.id);
            return DeepSeekClient.transcribe(fb, settings.effectiveBaseUrl(fb), settings.effectiveModel(fb),
                    settings.getKeyFor(fb), wav);
        }
    }

    private boolean canFallbackMt(TranslateProvider primary) {
        if (primary == null || !settings.isMtFallbackEnabled()) return false;
        if (TranslateProvider.FALLBACK_MT_ID.equals(primary.id)) return false;
        TranslateProvider fb = TranslateProvider.findMt(TranslateProvider.FALLBACK_MT_ID);
        return settings.isProviderConfigured(fb);
    }

    private String translateWithFallback(TranslateProvider primary, String base, String model,
                                         String key, String src, String srcCode, String dstCode,
                                         boolean forward) throws DeepSeekClient.ApiException {
        boolean thinking = settings.isThinkingEnabled();
        String effort = settings.getThinkingEffort();
        String prompt = forward ? settings.getForwardPrompt() : settings.getReversePrompt();
        try {
            return DeepSeekClient.translate(primary, base, model, key, src, srcCode, dstCode, forward,
                    thinking, effort, prompt);
        } catch (DeepSeekClient.ApiException e) {
            if (!canFallbackMt(primary)) throw e;
            TranslateProvider fb = TranslateProvider.findMt(TranslateProvider.FALLBACK_MT_ID);
            TranslateLog.w("Svc", "MT fallback: primary=" + primary.id + " lang=" + dstCode
                    + " failed kind=" + DeepSeekClient.kindName(e.kind) + " http=" + e.httpCode
                    + " detail=" + e.detail + " -> " + fb.id);
            return DeepSeekClient.translate(fb, settings.effectiveBaseUrl(fb), settings.effectiveModel(fb),
                    settings.getKeyFor(fb), src, srcCode, dstCode, forward, thinking, effort, prompt);
        }
    }

    private static String joinTranslations(List<String> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(" / ");
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private String mapApiError(DeepSeekClient.ApiException e) {
        return TranslateErrors.apiError(this, e);
    }

    /** 设置页改了触发方式 / 反向开关等之后，让正在运行的悬浮球立刻同步 */
    public static void onSettingsChanged() {
        final TranslateService s = instance;
        if (s == null || !running || s.overlay == null || s.destroyed) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed || s.overlay == null) return;
                s.overlay.setTriggerMode(s.settings.getTriggerMode());
                if (!s.forwardRecording && !s.forwardProcessing) {
                    if (s.settings.isReverseOn()) {
                        if (!s.reverseActive) {
                            s.startReverse();
                        } else {
                            s.overlay.setReverseChecked(true);
                        }
                    } else {
                        if (s.reverseActive) {
                            s.stopReverseSession();
                            s.updateOverlayIdle();
                        } else if (s.overlay != null) {
                            s.overlay.setReverseChecked(false);
                            s.updateOverlayIdle();
                        }
                    }
                }
            }
        });
    }

    private String str(int resId, Object... args) {
        return LocaleHelper.str(this, resId, args);
    }

    // ---------------- 通知 ----------------

    private void createChannel() {
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                str(R.string.translate_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(str(R.string.translate_notif_channel_desc));
        manager.createNotificationChannel(channel);
    }

    private void startAsForeground() {
        try {
            startForeground(NOTIF_ID, buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            TranslateLog.i("Svc", "startForeground ok type=MICROPHONE(128)");
        } catch (Throwable t) {
            TranslateLog.e("Svc", "startForeground with MICROPHONE type failed, fallback to 2-arg", t);
            try {
                startForeground(NOTIF_ID, buildNotification());
                TranslateLog.w("Svc", "startForeground fallback (2-arg) ok — note: background mic access may be limited");
            } catch (Throwable t2) {
                TranslateLog.e("Svc", "startForeground fallback also failed", t2);
                stopSelf();
            }
        }
    }

    // ---------------- 保活与环境日志 ----------------

    /**
     * 按当前状态申请/释放 PARTIAL_WAKE_LOCK：
     * 只在正向录音、正向识别处理中或反向监听中持锁；空闲时立刻释放，避免悬浮球挂着就整夜不睡。
     * 必须由持有这些状态字段的同一线程（主线程）调用。
     */
    private void updateWakeLock() {
        boolean need = running && (forwardRecording || forwardProcessing || reverseActive);
        if (need) acquireWakeLock();
        else releaseWakeLock();
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vrcdi:translate");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) {
                wakeLock.acquire();
                TranslateLog.i("Svc", "PARTIAL_WAKE_LOCK acquired (keep CPU awake while service runs)");
            }
        } catch (Throwable t) {
            TranslateLog.e("Svc", "acquireWakeLock failed", t);
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
                TranslateLog.i("Svc", "PARTIAL_WAKE_LOCK released");
            }
        } catch (Throwable ignored) {
        }
        wakeLock = null;
    }

    private boolean isScreenInteractive() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }

    /** 把当时的手机会话环境打进日志：息屏/锁屏/前后台、音频模式、麦克风静音、其他应用录音、输入设备 */
    private void logEnv(String where) {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            boolean interactive = pm != null && pm.isInteractive();
            boolean locked = km != null && km.isKeyguardLocked();

            String importance = "?";
            try {
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
                ActivityManager.getMyMemoryState(info);
                importance = String.valueOf(info.importance);
            } catch (Throwable ignored) {
            }

            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            StringBuilder sb = new StringBuilder();
            sb.append("env[").append(where).append("] screenOn=").append(interactive)
                    .append(" keyguardLocked=").append(locked)
                    .append(" importance=").append(importance);
            if (am != null) {
                sb.append(" audioMode=").append(am.getMode())
                        .append(" micMute=").append(am.isMicrophoneMute())
                        .append(" speaker=").append(am.isSpeakerphoneOn())
                        .append(" sco=").append(am.isBluetoothScoOn());
                try {
                    List<AudioRecordingConfiguration> cfgs = am.getActiveRecordingConfigurations();
                    sb.append(" activeRecordings=").append(cfgs == null ? 0 : cfgs.size());
                    if (cfgs != null) {
                        for (int i = 0; i < cfgs.size(); i++) {
                            sb.append(" {").append(i).append(":").append(cfgs.get(i))
                                    .append(MicSession.extraConfig(cfgs.get(i))).append("}");
                        }
                    }
                } catch (Throwable t) {
                    sb.append(" activeRecordings=?");
                }
                try {
                    AudioDeviceInfo[] inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
                    sb.append(" inputs=");
                    if (inputs != null) {
                        for (AudioDeviceInfo d : inputs) {
                            sb.append(d.getType()).append(":").append(d.getProductName()).append(";");
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            TranslateLog.i("Svc", sb.toString());
        } catch (Throwable t) {
            TranslateLog.e("Svc", "logEnv failed", t);
        }
    }

    private Notification buildNotification() {
        Intent contentIntent = new Intent(this, TranslateSettingsActivity.class);
        PendingIntent content = PendingIntent.getActivity(this, 0, contentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, TranslateService.class).setAction(ACTION_STOP);
        PendingIntent stop = PendingIntent.getService(this, 3, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(str(R.string.translate_notif_title))
                .setContentText(str(R.string.translate_notif_text))
                .setContentIntent(content)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_notification),
                        str(R.string.translate_notif_stop),
                        stop).build())
                .build();
    }
}
