package com.relaybell.mbcast;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Mbcast 教室大螢幕 / Android TV 學生端主介面
 * 支援：待命時鐘看板、全螢幕影音/YouTube/教師畫面串流、圖片推播、跑馬燈、重要公告彈窗、AI 卡片、鎖屏與遠端截圖
 */
public class MainActivity extends Activity {

    private AgentConfig config;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    // 待命看板元件
    private TextView tvStatusBadge;
    private TextView tvClockTime;
    private TextView tvClockDate;
    private TextView tvDeviceInfo;

    // WebView 層
    private FrameLayout webViewContainer;
    private WebView webView;
    private Button btnCloseWeb;
    private boolean currentWebAllowClose = true;

    // 全螢幕圖片推播層
    private FrameLayout imageOverlay;
    private ImageView ivFullscreenMedia;
    private TextView tvImageTitle;
    private Button btnCloseImage;
    private boolean currentImageAllowClose = true;

    // 鎖定螢幕層
    private LinearLayout lockOverlay;
    private TextView tvLockMessage;
    private int lockEscapeTaps = 0;
    private long lastLockTapMs = 0L;

    // 純黑省電休眠層
    private FrameLayout sleepOverlay;

    // 重要通知彈窗層
    private FrameLayout popupOverlay;
    private TextView tvPopupTitle;
    private TextView tvPopupBody;
    private TextView tvPopupCountdown;
    private Runnable popupCountdownTask;

    // AI 智慧卡片層
    private LinearLayout smartCardOverlay;
    private TextView tvSmartCardTitle;
    private TextView tvSmartCardContent;
    private Runnable smartCardDismissTask;

    // 跑馬燈層
    private LinearLayout marqueeContainer;
    private TextView tvMarqueeTag;
    private TextView tvMarqueeText;
    private Runnable marqueeDismissTask;

    // 媒體自動關閉計時器
    private Runnable mediaAutoCloseTask;

    // 當前連線狀態快取
    private static volatile boolean foregroundActive = false;
    private String activeServerTarget = "";

    public static boolean isForegroundActive() {
        return foregroundActive;
    }
    private boolean receiverRegistered = false;
    private boolean autoUpdateChecked = false;
    private Button btnCheckUpdate;

    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.TAIWAN);
    private final SimpleDateFormat dateFmt = new SimpleDateFormat("yyyy年MM月dd日 EEEE", Locale.TAIWAN);

    private final Runnable clockTicker = new Runnable() {
        @Override
        public void run() {
            Date now = new Date();
            if (tvClockTime != null)
                tvClockTime.setText(timeFmt.format(now));
            if (tvClockDate != null)
                tvClockDate.setText(dateFmt.format(now));
            uiHandler.postDelayed(this, 1000);
        }
    };

    private final BroadcastReceiver agentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null)
                return;
            String action = intent.getAction();
            if (AgentService.ACTION_STATUS_CHANGED.equals(action)) {
                String stText = intent.getStringExtra("status_text");
                String stColor = intent.getStringExtra("status_color");
                int rtt = intent.getIntExtra("rtt_ms", 0);
                String srv = intent.getStringExtra("server_target");
                String cid = intent.getStringExtra("client_id");
                String grp = intent.getStringExtra("group");
                String localIp = intent.getStringExtra("local_ip");

                if (srv != null)
                    activeServerTarget = srv;
                updateStandbyStatus(stText, stColor, rtt, cid, grp, localIp);
                boolean isConn = intent.getBooleanExtra("connected", false);
                if (isConn && !autoUpdateChecked) {
                    autoUpdateChecked = true;
                    uiHandler.postDelayed(() -> runApkUpdate(false), 6000);
                }
            } else if (AgentService.ACTION_COMMAND.equals(action)) {
                String cmd = intent.getStringExtra("cmd");
                String args = intent.getStringExtra("args");
                String srv = intent.getStringExtra("server_target");
                if (srv != null && !srv.isEmpty())
                    activeServerTarget = srv;
                handleUiCommand(cmd != null ? cmd : "", args != null ? args : "");
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUI();

        setContentView(R.layout.activity_main);
        config = new AgentConfig(this);
        activeServerTarget = config.getServerTarget();

        bindViews();
        setupWebView();
        refreshDeviceInfoLabel();

        // 啟動背景雙網連線前景服務
        startAgentService();

        // 開始時鐘更新
        uiHandler.post(clockTicker);
    }

    private void bindViews() {
        tvStatusBadge = findViewById(R.id.tvStatusBadge);
        tvClockTime = findViewById(R.id.tvClockTime);
        tvClockDate = findViewById(R.id.tvClockDate);
        tvDeviceInfo = findViewById(R.id.tvDeviceInfo);

        TextView tvBrand = findViewById(R.id.tvBrandTitle);
        if (tvBrand != null) {
            tvBrand.setText("📡 Mbcast 教室大螢幕廣播端  " + AgentConfig.AGENT_FULL_VERSION);
        }

        Button btnOpenMedia = findViewById(R.id.btnOpenMedia);
        Button btnReconnect = findViewById(R.id.btnReconnect);
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate);
        Button btnBackgroundMode = findViewById(R.id.btnBackgroundMode);
        Button btnSettings = findViewById(R.id.btnSettings);

        btnOpenMedia.setOnClickListener(v -> openDefaultMediaPage());
        btnReconnect.setOnClickListener(v -> {
            Toast.makeText(this, "正在重新搜尋並連線至主控端...", Toast.LENGTH_SHORT).show();
            Intent i = new Intent(this, AgentService.class);
            i.setAction(AgentService.ACTION_FORCE_RECONNECT);
            startServiceCompat(i);
        });
        btnCheckUpdate.setOnClickListener(v -> runApkUpdate(true));
        if (btnBackgroundMode != null) {
            btnBackgroundMode.setOnClickListener(v -> {
                if (!OverlayManager.canDrawOverlays(this)) {
                    promptOverlayPermission();
                } else {
                    Toast.makeText(this, "已切換至背景常駐，廣播/跑馬燈仍會自動浮現於最上層", Toast.LENGTH_SHORT).show();
                    moveTaskToBack(true);
                }
            });
        }
        btnSettings.setOnClickListener(v -> showSettingsDialog());

        webViewContainer = findViewById(R.id.webViewContainer);
        webView = findViewById(R.id.webView);
        btnCloseWeb = findViewById(R.id.btnCloseWeb);
        btnCloseWeb.setOnClickListener(v -> closeFullscreenMedia());

        imageOverlay = findViewById(R.id.imageOverlay);
        ivFullscreenMedia = findViewById(R.id.ivFullscreenMedia);
        tvImageTitle = findViewById(R.id.tvImageTitle);
        btnCloseImage = findViewById(R.id.btnCloseImage);
        btnCloseImage.setOnClickListener(v -> closeFullscreenMedia());

        lockOverlay = findViewById(R.id.lockOverlay);
        tvLockMessage = findViewById(R.id.tvLockMessage);
        sleepOverlay = findViewById(R.id.sleepOverlay);
        if (sleepOverlay != null) {
            sleepOverlay.setOnClickListener(v -> exitSleepBlackout());
        }
        TextView tvLockIcon = findViewById(R.id.tvLockIcon);
        // 管理員緊急解鎖：連續點擊鎖頭圖示 5 下可強制解除鎖屏
        tvLockIcon.setOnClickListener(v -> {
            long now = System.currentTimeMillis();
            if (now - lastLockTapMs > 1800)
                lockEscapeTaps = 0;
            lastLockTapMs = now;
            lockEscapeTaps++;
            if (lockEscapeTaps >= 5) {
                lockEscapeTaps = 0;
                lockOverlay.setVisibility(View.GONE);
                Toast.makeText(this, "已由管理員手勢解除鎖屏", Toast.LENGTH_SHORT).show();
            }
        });

        popupOverlay = findViewById(R.id.popupOverlay);
        tvPopupTitle = findViewById(R.id.tvPopupTitle);
        tvPopupBody = findViewById(R.id.tvPopupBody);
        tvPopupCountdown = findViewById(R.id.tvPopupCountdown);
        Button btnPopupDismiss = findViewById(R.id.btnPopupDismiss);
        btnPopupDismiss.setOnClickListener(v -> dismissPopup());

        smartCardOverlay = findViewById(R.id.smartCardOverlay);
        tvSmartCardTitle = findViewById(R.id.tvSmartCardTitle);
        tvSmartCardContent = findViewById(R.id.tvSmartCardContent);

        marqueeContainer = findViewById(R.id.marqueeContainer);
        tvMarqueeTag = findViewById(R.id.tvMarqueeTag);
        tvMarqueeText = findViewById(R.id.tvMarqueeText);
    }

    private void setupWebView() {
        webView.setBackgroundColor(Color.BLACK);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setSupportZoom(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                view.loadUrl(url);
                return true;
            }
        });
        webView.setWebChromeClient(new WebChromeClient());
    }

    private void startAgentService() {
        Intent svc = new Intent(this, AgentService.class);
        startServiceCompat(svc);
    }

    private void startServiceCompat(Intent intent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        } catch (Exception e) {
            try {
                startService(intent);
            } catch (Exception ignored) {
            }
        }
    }

    private void registerAgentReceiver() {
        if (receiverRegistered)
            return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(AgentService.ACTION_STATUS_CHANGED);
        filter.addAction(AgentService.ACTION_COMMAND);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(agentReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(agentReceiver, filter);
        }
        receiverRegistered = true;
    }

    private void refreshDeviceInfoLabel() {
        String cid = config.getClientId(this);
        String grp = config.getGroup();
        String ip = NetworkUtils.getLocalIpAddress(this);
        String modeLabel = getModeLabel(config.getNetworkMode());
        String overlayLabel = OverlayManager.canDrawOverlays(this) ? "懸浮✔" : "懸浮未開";
        String sleepLabel = ScreenSleepService.isEnabled() ? "熄屏✔" : "熄屏未開";
        String autoOff = config.isAutoShutdownEnabled() ? (" | 自動關機:" + config.getAutoShutdownTime()) : "";
        tvDeviceInfo.setText("機台: " + cid + "  |  群組: " + grp + "  |  " + modeLabel + "  |  " + overlayLabel + "/"
                + sleepLabel + autoOff + "  |  IP: " + ip);
    }

    private String getModeLabel(String mode) {
        if (AgentConfig.MODE_LAN.equals(mode))
            return "校內直連";
        if (AgentConfig.MODE_CLOUD.equals(mode))
            return "雲端穿透";
        return "智慧雙網";
    }

    private void updateStandbyStatus(String text, String colorHex, int rtt, String cid, String grp, String localIp) {
        if (text != null && !text.isEmpty()) {
            String display = (rtt > 0 && text.contains("已連線")) ? (text + " (" + rtt + "ms)") : text;
            tvStatusBadge.setText(display);
        }
        if (colorHex != null) {
            try {
                tvStatusBadge.setTextColor(Color.parseColor(colorHex));
            } catch (Exception ignored) {
            }
        }
        refreshDeviceInfoLabel();
    }

    private void notifyPlayingState(boolean playing) {
        Intent i = new Intent(this, AgentService.class);
        i.setAction(AgentService.ACTION_UPDATE_PLAYING_STATE);
        i.putExtra("playing", playing);
        startServiceCompat(i);
    }

    private void openDefaultMediaPage() {
        String base = NetworkUtils.buildHttpBaseUrl(activeServerTarget);
        if (base.isEmpty())
            base = NetworkUtils.buildHttpBaseUrl(config.getCloudRelayUrl());
        if (base.isEmpty()) {
            Toast.makeText(this, "尚未設定主控伺服器位址，請先按設定", Toast.LENGTH_LONG).show();
            showSettingsDialog();
            return;
        }
        openWebFullscreen(base + "/media", true, 0);
    }

    // ==================== 指令分派與大螢幕渲染 ====================
    private void handleUiCommand(String cmd, String args) {
        if (!"sleep_blackout".equals(cmd) && !"screenshot".equals(cmd) && sleepOverlay != null
                && sleepOverlay.getVisibility() == View.VISIBLE) {
            exitSleepBlackout();
        }
        switch (cmd) {
            case "open_url": {
                String url = NetworkUtils.translateUrl(args, activeServerTarget);
                if (!url.isEmpty()) {
                    openWebFullscreen(url, true, 0);
                }
                break;
            }
            case "fullscreen_media":
                showFullscreenMedia(args);
                break;

            case "close_fullscreen_media":
            case "close_window":
                closeFullscreenMedia();
                break;

            case "marquee":
                showMarquee(args);
                break;

            case "popup":
            case "native_msg":
            case "show_message":
            case "alert":
            case "msg":
                showSystemPopup(args);
                break;

            case "smart_card":
                showSmartCard(args);
                break;

            case "lock_screen":
                lockOverlay.setVisibility(View.VISIBLE);
                tvLockMessage.setText(args.isEmpty() ? "🔔 老師正在講解，請專注聽講 🔔" : args);
                break;

            case "unlock_screen":
                lockOverlay.setVisibility(View.GONE);
                break;

            case "unmute":
                injectWebVolume(100);
                break;

            case "set_volume":
                try {
                    int pct = Integer.parseInt(args.trim());
                    injectWebVolume(pct);
                } catch (Exception ignored) {
                }
                break;

            case "screenshot":
                captureAndUploadScreenshot();
                break;

            case "update_apk":
                runApkUpdate(true);
                break;

            case "sleep_blackout":
                enterSleepBlackout();
                break;

            case "wake_blackout":
                exitSleepBlackout();
                break;

            default:
                break;
        }
    }

    private void enterSleepBlackout() {
        closeFullscreenMedia();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 0.01f;
        getWindow().setAttributes(lp);
        if (sleepOverlay != null) {
            sleepOverlay.setVisibility(View.VISIBLE);
        }
    }

    private void exitSleepBlackout() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
        if (sleepOverlay != null) {
            sleepOverlay.setVisibility(View.GONE);
        }
    }

    private void runApkUpdate(boolean manualOrForce) {
        if (manualOrForce && btnCheckUpdate != null) {
            btnCheckUpdate.setText("⏳ 檢查中...");
        }
        ApkUpdater.checkAndUpdate(this, activeServerTarget, manualOrForce, new ApkUpdater.UpdateCallback() {
            @Override
            public void onProgress(String message) {
                if (btnCheckUpdate != null) {
                    btnCheckUpdate.setText(message);
                }
                if (manualOrForce) {
                    Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
                }
            }

            @Override
            public void onComplete(boolean launchedInstaller, String message) {
                if (btnCheckUpdate != null) {
                    btnCheckUpdate.setText("⬆️ 檢查更新");
                }
                if (message != null && !message.isEmpty()) {
                    Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    private void openWebFullscreen(String url, boolean allowClose, int durationSec) {
        cancelMediaAutoClose();
        imageOverlay.setVisibility(View.GONE);
        webViewContainer.setVisibility(View.VISIBLE);
        currentWebAllowClose = allowClose;
        btnCloseWeb.setVisibility(allowClose ? View.VISIBLE : View.GONE);
        webView.loadUrl(url);
        notifyPlayingState(true);

        if (durationSec > 0) {
            mediaAutoCloseTask = this::closeFullscreenMedia;
            uiHandler.postDelayed(mediaAutoCloseTask, (durationSec + 1) * 1000L);
        }
    }

    private void showFullscreenMedia(String payload) {
        try {
            JSONObject data = payload.trim().startsWith("{")
                    ? new JSONObject(payload)
                    : new JSONObject().put("url", payload).put("media_type", "image");

            String mediaType = data.optString("media_type", "image").trim().toLowerCase(Locale.US);
            String rawUrl = data.optString("url", "").trim();
            String title = data.optString("title", "📢 全校即時廣播推播").trim();
            int duration = data.optInt("duration", 20);
            boolean allowClose = data.optBoolean("allow_close", true);
            int volume = data.optInt("volume", 100);
            boolean isExam = data.optBoolean("is_exam", false);
            boolean showVideo = data.optBoolean("show_video", false);

            if (rawUrl.isEmpty())
                return;

            String lowerUrl = rawUrl.toLowerCase(Locale.US);
            String cleanPath = lowerUrl.split("\\?")[0];
            boolean isYt = lowerUrl.contains("youtube.com") || lowerUrl.contains("youtu.be");
            boolean isVidExt = cleanPath.endsWith(".mp4") || cleanPath.endsWith(".webm")
                    || cleanPath.endsWith(".mkv") || cleanPath.endsWith(".mov") || cleanPath.endsWith(".m3u8");
            boolean isAudExt = cleanPath.endsWith(".mp3") || cleanPath.endsWith(".wav")
                    || cleanPath.endsWith(".m4a") || cleanPath.endsWith(".aac") || cleanPath.endsWith(".ogg");
            boolean isStream = lowerUrl.contains("/stream/") || lowerUrl.contains(".mjpg")
                    || lowerUrl.contains("teacher_screen");

            if (isYt || isVidExt || isAudExt || isStream || "video".equals(mediaType) || "stream".equals(mediaType)) {
                mediaType = "video";
            }

            String targetUrl = NetworkUtils.translateUrl(rawUrl, activeServerTarget);
            playNotificationBeep();

            if ("image".equals(mediaType)) {
                cancelMediaAutoClose();
                webViewContainer.setVisibility(View.GONE);
                webView.loadUrl("about:blank");
                imageOverlay.setVisibility(View.VISIBLE);
                tvImageTitle.setText(title);
                currentImageAllowClose = allowClose;
                btnCloseImage.setVisibility(allowClose ? View.VISIBLE : View.GONE);
                notifyPlayingState(true);

                loadImageAsync(targetUrl);

                if (duration > 0) {
                    mediaAutoCloseTask = this::closeFullscreenMedia;
                    uiHandler.postDelayed(mediaAutoCloseTask, duration * 1000L);
                }
            } else {
                // 影音 / 聽力考場 / YouTube / 教師即時教學畫面 -> 透過主控端 /player 滿版播放器呈現
                int examFlag = (isExam || isAudExt) ? 1 : 0;
                int showVidFlag = showVideo ? 1 : 0;
                String playerRel = "/player?src=" + URLEncoder.encode(targetUrl, "UTF-8")
                        + "&title=" + URLEncoder.encode(title, "UTF-8")
                        + "&duration=" + duration
                        + "&volume=" + volume
                        + "&allow_close=" + (allowClose ? 1 : 0)
                        + "&group=" + URLEncoder.encode(config.getGroup(), "UTF-8")
                        + "&is_exam=" + examFlag
                        + "&show_video=" + showVidFlag;

                String base = NetworkUtils.buildHttpBaseUrl(activeServerTarget);
                if (base.isEmpty())
                    base = NetworkUtils.buildHttpBaseUrl(config.getCloudRelayUrl());
                String playerUrl = base.isEmpty() ? targetUrl : (base + playerRel);
                openWebFullscreen(playerUrl, allowClose, duration);
            }
        } catch (Exception e) {
            Toast.makeText(this, "媒體推播解析失敗: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void loadImageAsync(String imageUrl) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(imageUrl).openConnection();
                NetworkUtils.applyCompatSsl(conn);
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent", "Mbcast-AndroidTV/" + AgentConfig.AGENT_VERSION);
                try (InputStream is = conn.getInputStream()) {
                    Bitmap bmp = BitmapFactory.decodeStream(is);
                    if (bmp != null) {
                        uiHandler.post(() -> ivFullscreenMedia.setImageBitmap(bmp));
                    }
                }
            } catch (Exception e) {
                uiHandler.post(() -> Toast.makeText(this, "圖片載入失敗: " + e.getMessage(), Toast.LENGTH_SHORT).show());
            } finally {
                if (conn != null)
                    conn.disconnect();
            }
        }).start();
    }

    private void closeFullscreenMedia() {
        cancelMediaAutoClose();
        imageOverlay.setVisibility(View.GONE);
        ivFullscreenMedia.setImageDrawable(null);
        webViewContainer.setVisibility(View.GONE);
        webView.loadUrl("about:blank");
        notifyPlayingState(false);
    }

    private void cancelMediaAutoClose() {
        if (mediaAutoCloseTask != null) {
            uiHandler.removeCallbacks(mediaAutoCloseTask);
            mediaAutoCloseTask = null;
        }
    }

    private void injectWebVolume(int pct) {
        if (webViewContainer.getVisibility() != View.VISIBLE)
            return;
        float vol = Math.max(0f, Math.min(1f, pct / 100f));
        String js = "javascript:(function(){"
                + "var m = document.getElementById('m') || document.querySelector('video') || document.querySelector('audio');"
                + "if(m){ m.volume=" + vol + "; if(" + vol + ">0) m.muted=false; }"
                + "if(window.studentYTPlayer && typeof window.studentYTPlayer.setVolume==='function'){"
                + "  window.studentYTPlayer.setVolume(" + pct + "); if(" + pct + ">0) window.studentYTPlayer.unMute();"
                + "}"
                + "})();";
        webView.evaluateJavascript(js, null);
    }

    // ==================== 跑馬燈 / 彈窗 / AI 卡片 ====================
    private void showMarquee(String payload) {
        String text = payload;
        String tagTitle = "📢 全校即時廣播";
        String bgColor = "#E6181825";
        String fgColor = "#FEF08A";
        String position = "top";
        int duration = 20;
        int fontSize = 26;
        boolean playSound = true;

        try {
            if (payload.trim().startsWith("{")) {
                JSONObject obj = new JSONObject(payload);
                text = obj.optString("text", "全校即時廣播通知").trim();
                tagTitle = obj.optString("title", tagTitle);
                bgColor = obj.optString("bg_color", obj.optString("bg", bgColor));
                fgColor = obj.optString("fg_color", obj.optString("fg", fgColor));
                position = obj.optString("position", "top").toLowerCase(Locale.US);
                duration = obj.optInt("duration", 20);
                fontSize = Math.max(20, obj.optInt("font_size", 24) + 6);
                playSound = obj.optBoolean("sound", true);
            }
        } catch (Exception ignored) {
        }

        if (text.isEmpty())
            return;

        boolean urgent = text.contains("緊急") || text.contains("警報") || text.contains("火災")
                || text.contains("地震") || text.contains("避難") || text.contains("疏散") || text.contains("演練");
        if (urgent && ("#E6181825".equalsIgnoreCase(bgColor) || "#181825".equalsIgnoreCase(bgColor))) {
            bgColor = "#EE991B1B";
            tagTitle = "🚨 緊急廣播";
        }

        if (playSound)
            playNotificationBeep();

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) marqueeContainer.getLayoutParams();
        lp.gravity = "bottom".equals(position) ? Gravity.BOTTOM : Gravity.TOP;
        marqueeContainer.setLayoutParams(lp);

        try {
            marqueeContainer.setBackgroundColor(Color.parseColor(bgColor));
        } catch (Exception ignored) {
            marqueeContainer.setBackgroundColor(Color.parseColor("#E6181825"));
        }
        try {
            tvMarqueeText.setTextColor(Color.parseColor(fgColor));
        } catch (Exception ignored) {
            tvMarqueeText.setTextColor(Color.parseColor("#FEF08A"));
        }

        tvMarqueeTag.setText(tagTitle);
        tvMarqueeText.setTextSize(fontSize);
        tvMarqueeText.setText(text);
        marqueeContainer.setVisibility(View.VISIBLE);

        // 強制使用 ObjectAnimator 平滑右向左滾動 (不因大螢幕太寬或無焦點而靜止)
        final String finalText = text;
        tvMarqueeText.post(() -> {
            Object existing = tvMarqueeText.getTag();
            if (existing instanceof android.animation.ObjectAnimator) {
                ((android.animation.ObjectAnimator) existing).cancel();
            }
            float cw = marqueeContainer.getWidth() - tvMarqueeTag.getWidth();
            if (cw <= 0) cw = getResources().getDisplayMetrics().widthPixels;
            float tw = tvMarqueeText.getPaint().measureText(finalText) + 80f;
            long durMs = Math.max(4000L, Math.round(((cw + tw) / 260f) * 1000f));
            android.animation.ObjectAnimator anim = android.animation.ObjectAnimator.ofFloat(tvMarqueeText, "translationX", cw, -tw);
            anim.setDuration(durMs);
            anim.setInterpolator(new android.view.animation.LinearInterpolator());
            anim.setRepeatCount(android.animation.ValueAnimator.INFINITE);
            anim.setRepeatMode(android.animation.ValueAnimator.RESTART);
            tvMarqueeText.setTag(anim);
            anim.start();
        });

        if (marqueeDismissTask != null)
            uiHandler.removeCallbacks(marqueeDismissTask);
        if (duration > 0) {
            marqueeDismissTask = () -> {
                Object existing = tvMarqueeText.getTag();
                if (existing instanceof android.animation.ObjectAnimator) {
                    ((android.animation.ObjectAnimator) existing).cancel();
                }
                marqueeContainer.setVisibility(View.GONE);
            };
            uiHandler.postDelayed(marqueeDismissTask, duration * 1000L);
        }
    }

    private void showSystemPopup(String payload) {
        String title = "📢【校園即時通知】";
        String msg = payload;
        int sec = 30;
        try {
            if (payload.trim().startsWith("{")) {
                JSONObject obj = new JSONObject(payload);
                title = obj.optString("title", title);
                msg = obj.optString("message", obj.optString("text", "請全體同學注意！"));
                sec = obj.optInt("timeout_sec", obj.optInt("timeout", 30));
            }
        } catch (Exception ignored) {
        }

        playNotificationBeep();
        tvPopupTitle.setText(title);
        tvPopupBody.setText(msg);
        popupOverlay.setVisibility(View.VISIBLE);

        if (popupCountdownTask != null)
            uiHandler.removeCallbacks(popupCountdownTask);
        final int[] remain = new int[] { Math.max(5, sec) };
        popupCountdownTask = new Runnable() {
            @Override
            public void run() {
                if (popupOverlay.getVisibility() != View.VISIBLE)
                    return;
                if (remain[0] <= 0) {
                    dismissPopup();
                    return;
                }
                tvPopupCountdown.setText("將於 " + remain[0] + " 秒後自動關閉");
                remain[0]--;
                uiHandler.postDelayed(this, 1000);
            }
        };
        uiHandler.post(popupCountdownTask);
    }

    private void dismissPopup() {
        if (popupCountdownTask != null)
            uiHandler.removeCallbacks(popupCountdownTask);
        popupOverlay.setVisibility(View.GONE);
    }

    private void showSmartCard(String payload) {
        String title = "✨ 校園 AI 精選";
        String content = payload;
        int sec = 12;
        try {
            if (payload.trim().startsWith("{")) {
                JSONObject obj = new JSONObject(payload);
                title = "✨ " + obj.optString("title", "校園 AI 精選");
                content = obj.optString("content", "");
                sec = obj.optInt("display_sec", 12);
            }
        } catch (Exception ignored) {
        }

        tvSmartCardTitle.setText(title);
        tvSmartCardContent.setText(content);
        smartCardOverlay.setVisibility(View.VISIBLE);

        if (smartCardDismissTask != null)
            uiHandler.removeCallbacks(smartCardDismissTask);
        smartCardDismissTask = () -> smartCardOverlay.setVisibility(View.GONE);
        uiHandler.postDelayed(smartCardDismissTask, Math.max(3, sec) * 1000L);
    }

    // ==================== 遠端監看截圖 (硬體縮放 PixelCopy + 零 IPC 直傳) ====================
    private volatile boolean screenshotInFlight = false;
    private volatile long lastScreenshotMs = 0L;

    private void captureAndUploadScreenshot() {
        long now = System.currentTimeMillis();
        if (screenshotInFlight || (now - lastScreenshotMs < 350L)) {
            return;
        }
        View root = findViewById(R.id.rootContainer);
        if (root == null || root.getWidth() <= 0 || root.getHeight() <= 0)
            return;

        screenshotInFlight = true;
        lastScreenshotMs = now;

        int w = root.getWidth();
        int h = root.getHeight();
        // 直接以 640px 寬度等比例建立小圖 (僅 ~0.9MB，比 4K 原圖省 36 倍記憶體，徹底消除卡頓與掉幀！)
        int targetW = Math.min(640, w);
        int targetH = Math.max(180, Math.round(h * ((float) targetW / w)));

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Bitmap scaledBmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565);
                PixelCopy.request(getWindow(), scaledBmp, copyResult -> {
                    if (copyResult == PixelCopy.SUCCESS) {
                        encodeAndSendScreenshot(scaledBmp);
                    } else {
                        scaledBmp.recycle();
                        fallbackCanvasScreenshot(root, targetW, targetH);
                    }
                }, uiHandler);
                return;
            } catch (Exception ignored) {
            }
        }
        fallbackCanvasScreenshot(root, targetW, targetH);
    }

    private void fallbackCanvasScreenshot(View root, int targetW, int targetH) {
        try {
            Bitmap bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565);
            Canvas c = new Canvas(bmp);
            float scaleX = (float) targetW / root.getWidth();
            float scaleY = (float) targetH / root.getHeight();
            c.scale(scaleX, scaleY);
            root.draw(c);
            encodeAndSendScreenshot(bmp);
        } catch (Exception ignored) {
            screenshotInFlight = false;
        }
    }

    private void encodeAndSendScreenshot(Bitmap scaledBmp) {
        new Thread(() -> {
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                scaledBmp.compress(Bitmap.CompressFormat.JPEG, 58, baos);
                scaledBmp.recycle();

                String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                // 直接呼叫 AgentService 記憶體直傳，零 Intent/Binder 開銷
                AgentService.uploadScreenshotDirect(b64);
            } catch (Exception ignored) {
            } finally {
                screenshotInFlight = false;
            }
        }, "Mbcast-SS-Encode").start();
    }

    private void playNotificationBeep() {
        new Thread(() -> {
            ToneGenerator tg = null;
            try {
                tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90);
                tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 350);
                Thread.sleep(400);
            } catch (Exception ignored) {
            } finally {
                if (tg != null)
                    tg.release();
            }
        }).start();
    }

    private void promptOverlayPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !android.provider.Settings.canDrawOverlays(this)) {
            new AlertDialog.Builder(this)
                    .setTitle("🪟 開啟系統懸浮視窗權限")
                    .setMessage("開啟「顯示在其他應用程式上層」權限後：\n\n"
                            + "1. 跑馬燈與重要公告可直接浮在 BenQ / ViewSonic 電子白板與簡報最上層，不打斷上課！\n"
                            + "2. 回到桌面後，全螢幕廣播與鎖屏仍可 100% 強制喚醒跳回全螢幕！\n\n"
                            + "是否立即前往開啟？")
                    .setPositiveButton("前往開啟", (d, w) -> {
                        try {
                            Intent intent = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    android.net.Uri.parse("package:" + getPackageName()));
                            startActivity(intent);
                        } catch (Exception e) {
                            Toast.makeText(this, "請手動至系統設定開啟懸浮視窗權限", Toast.LENGTH_LONG).show();
                        }
                    })
                    .setNegativeButton("稍後", null)
                    .show();
        }
    }

    // ==================== 設定對話框 (支援觸控與電視遙控器) ====================
    private void showSettingsDialog() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("⚙️ Mbcast 教室大螢幕端設定");

        android.widget.ScrollView scrollView = new android.widget.ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(48, 24, 48, 12);
        scrollView.addView(form);

        TextView lblServer = new TextView(this);
        lblServer.setText("主控端伺服器 IP 或雲端隧道網址：");
        form.addView(lblServer);

        final EditText etServer = new EditText(this);
        etServer.setHint("例如 163.26.41.139 或 https://xxx.trycloudflare.com");
        etServer.setText(config.getServerTarget());
        etServer.setSingleLine(true);
        form.addView(etServer);

        TextView lblId = new TextView(this);
        lblId.setText("教室/大螢幕名稱 (Client ID)：");
        lblId.setPadding(0, 14, 0, 0);
        form.addView(lblId);

        final EditText etId = new EditText(this);
        etId.setHint("例如 301教室大螢幕");
        etId.setText(config.getClientId(this));
        etId.setSingleLine(true);
        form.addView(etId);

        TextView lblGroup = new TextView(this);
        lblGroup.setText("所屬群組 / 考場 (Group)：");
        lblGroup.setPadding(0, 14, 0, 0);
        form.addView(lblGroup);

        final EditText etGroup = new EditText(this);
        etGroup.setHint("例如 class1 或 大電視");
        etGroup.setText(config.getGroup());
        etGroup.setSingleLine(true);
        form.addView(etGroup);

        TextView lblMode = new TextView(this);
        lblMode.setText("連線模式：");
        lblMode.setPadding(0, 14, 0, 0);
        form.addView(lblMode);

        final Spinner spMode = new Spinner(this);
        String[] modeLabels = new String[] {
                "智慧雙網 (auto - 優先校內，斷線切雲端)",
                "校內直連 (lan - 僅限區網/校園網)",
                "雲端穿透 (cloud - 強制走 Cloudflare 隧道)"
        };
        final String[] modeValues = new String[] { AgentConfig.MODE_AUTO, AgentConfig.MODE_LAN,
                AgentConfig.MODE_CLOUD };
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                modeLabels);
        spMode.setAdapter(adapter);
        String curMode = config.getNetworkMode();
        for (int i = 0; i < modeValues.length; i++) {
            if (modeValues[i].equals(curMode)) {
                spMode.setSelection(i);
                break;
            }
        }
        form.addView(spMode);

        // BenQ / ViewSonic 定時自動關機設定
        final android.widget.CheckBox cbAutoOff = new android.widget.CheckBox(this);
        cbAutoOff.setText("啟用每日定時自動關機 (BenQ / ViewSonic LAN 控制)");
        cbAutoOff.setChecked(config.isAutoShutdownEnabled());
        cbAutoOff.setPadding(0, 18, 0, 0);
        form.addView(cbAutoOff);

        final EditText etAutoOffTime = new EditText(this);
        etAutoOffTime.setHint("自動關機時間 (24小時制，例如 17:30)");
        etAutoOffTime.setText(config.getAutoShutdownTime());
        etAutoOffTime.setSingleLine(true);
        form.addView(etAutoOffTime);

        if (!OverlayManager.canDrawOverlays(this)) {
            Button btnGrantOverlay = new Button(this);
            btnGrantOverlay.setText("🪟 開啟跨 App 懸浮跑馬燈與背景喚醒權限");
            btnGrantOverlay.setOnClickListener(v -> promptOverlayPermission());
            form.addView(btnGrantOverlay);
        }

        if (!ScreenSleepService.isEnabled()) {
            Button btnGrantSleep = new Button(this);
            btnGrantSleep.setText("🌙 開啟系統級熄屏休眠輔助 (免 Root 遠端關螢幕)");
            btnGrantSleep.setOnClickListener(v -> {
                try {
                    Toast.makeText(this, "請在清單中找到並開啟「Mbcast 大螢幕熄屏休眠輔助」", Toast.LENGTH_LONG).show();
                    startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Exception e) {
                    Toast.makeText(this, "請手動至系統設定 ➔ 無障礙開啟", Toast.LENGTH_LONG).show();
                }
            });
            form.addView(btnGrantSleep);
        }

        builder.setView(scrollView);

        builder.setPositiveButton("儲存並套用", (dialog, which) -> {
            String newServer = etServer.getText().toString().trim();
            String newId = etId.getText().toString().trim();
            String newGroup = etGroup.getText().toString().trim();
            String newMode = modeValues[spMode.getSelectedItemPosition()];

            if (!newServer.isEmpty())
                config.setServerTarget(newServer);
            if (!newId.isEmpty())
                config.setClientId(newId);
            if (!newGroup.isEmpty())
                config.setGroup(newGroup);
            config.setNetworkMode(newMode);
            config.setAutoShutdownEnabled(cbAutoOff.isChecked());
            config.setAutoShutdownTime(etAutoOffTime.getText().toString().trim());

            activeServerTarget = config.getServerTarget();
            refreshDeviceInfoLabel();

            Intent i = new Intent(this, AgentService.class);
            i.setAction(AgentService.ACTION_FORCE_RECONNECT);
            startServiceCompat(i);

            Toast.makeText(this, "設定已儲存並重新連線", Toast.LENGTH_SHORT).show();
        });

        builder.setNegativeButton("取消", (dialog, which) -> dialog.cancel());
        builder.show();
    }

    // ==================== 電視遙控器按鍵與全螢幕沉浸模式 ====================
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (sleepOverlay != null && sleepOverlay.getVisibility() == View.VISIBLE) {
            exitSleepBlackout();
            return true;
        }
        if (lockOverlay.getVisibility() == View.VISIBLE) {
            return true; // 鎖屏狀態下攔截遙控器按鍵
        }
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS
                || keyCode == KeyEvent.KEYCODE_INFO) {
            showSettingsDialog();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (popupOverlay.getVisibility() == View.VISIBLE) {
                dismissPopup();
                return true;
            }
            if (imageOverlay.getVisibility() == View.VISIBLE && currentImageAllowClose) {
                closeFullscreenMedia();
                return true;
            }
            if (webViewContainer.getVisibility() == View.VISIBLE && currentWebAllowClose) {
                closeFullscreenMedia();
                return true;
            }
            // 在待命看板不退出程式，防止誤觸離開廣播常駐
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void hideSystemUI() {
        View decorView = getWindow().getDecorView();
        decorView.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    protected void onResume() {
        super.onResume();
        foregroundActive = true;
        hideSystemUI();
        registerAgentReceiver();
        refreshDeviceInfoLabel();
    }

    @Override
    protected void onPause() {
        foregroundActive = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(clockTicker);
        cancelMediaAutoClose();
        if (receiverRegistered) {
            try {
                unregisterReceiver(agentReceiver);
            } catch (Exception ignored) {
            }
            receiverRegistered = false;
        }
        super.onDestroy();
    }
}
