package com.relaybell.mbcast;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * 教室大螢幕背景常駐服務：
 * 1. 前景服務保活 (Notification + WakeLock + MulticastLock)
 * 2. WebSocket 雙向連線 (/ws/agent)，支援校內 LAN 與 Cloudflare 雲端隧道自動競速切換
 * 3. UDP 8080 定時 HELLO 心跳 + UDP 8081 指令與 DISCOVER 監聽
 * 4. 將所有媒體推播、跑馬燈、彈窗、鎖屏、截圖、音量等指令即時派發至 MainActivity
 */
public class AgentService extends Service {

    private static final String TAG = "MbcastAgentService";
    private static final String CHANNEL_ID = "mbcast_tv_service_channel";
    private static final int NOTIF_ID = 1001;

    // 內部事件 Action (Service -> MainActivity)
    public static final String ACTION_STATUS_CHANGED = "com.relaybell.mbcast.STATUS_CHANGED";
    public static final String ACTION_COMMAND = "com.relaybell.mbcast.COMMAND";

    // 控制 Action (MainActivity -> Service)
    public static final String ACTION_FORCE_RECONNECT = "com.relaybell.mbcast.FORCE_RECONNECT";
    public static final String ACTION_UPLOAD_SCREENSHOT = "com.relaybell.mbcast.UPLOAD_SCREENSHOT";
    public static final String ACTION_UPDATE_PLAYING_STATE = "com.relaybell.mbcast.UPDATE_PLAYING_STATE";

    private static volatile AgentService activeInstance = null;

    private AgentConfig config;
    private OverlayManager overlayManager;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean isPlayingMedia = false;

    private volatile String currentTarget = "";
    private volatile boolean wsConnected = false;
    private volatile int wsRttMs = 0;
    private volatile String statusText = "🟡 搜尋主控伺服器中...";
    private volatile String statusColor = "#EAB308";

    private final Object wsLock = new Object();
    private volatile WebSocket activeWs = null;
    private volatile long lastServerSeenMs = 0L;
    private volatile boolean forceReconnectFlag = false;

    private OkHttpClient httpClient;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.MulticastLock multicastLock;

    private Thread wsLoopThread;
    private Thread udpHelloThread;
    private Thread udpListenThread;
    private Thread autoShutdownThread;
    private DatagramSocket udpListenSocket;
    private volatile String lastShutdownTriggeredDate = "";

    // 防抖：避免 UDP + WS 同時收到同一個全螢幕推播
    private volatile long lastMediaPushMs = 0L;
    private volatile String lastMediaPushKey = "";

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        config = new AgentConfig(this);
        overlayManager = new OverlayManager(this);
        OkHttpClient.Builder clientBuilder = new OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS);
        NetworkUtils.applyCompatSsl(clientBuilder);
        httpClient = clientBuilder.build();

        acquireLocks();
        startForegroundNotification();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if (ACTION_FORCE_RECONNECT.equals(act)) {
                currentTarget = config.getServerTarget();
                triggerReconnect();
                sendUdpHelloOnce();
                return START_STICKY;
            } else if (ACTION_UPLOAD_SCREENSHOT.equals(act)) {
                String b64 = intent.getStringExtra("image_b64");
                if (b64 != null && !b64.isEmpty()) {
                    uploadScreenshotAsync(b64);
                }
                return START_STICKY;
            } else if (ACTION_UPDATE_PLAYING_STATE.equals(act)) {
                isPlayingMedia = intent.getBooleanExtra("playing", false);
                return START_STICKY;
            }
        }

        if (running.compareAndSet(false, true)) {
            currentTarget = config.getServerTarget();
            startUdpListener();
            startUdpHeartbeatLoop();
            startWebSocketLoop();
            startAutoShutdownScheduler();
        } else {
            broadcastStatus();
        }
        return START_STICKY;
    }

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MbcastTV::AgentWakeLock");
                wakeLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "WakeLock acquire failed", e);
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("MbcastTV::MulticastLock");
                multicastLock.setReferenceCounted(true);
                multicastLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "MulticastLock acquire failed", e);
        }
    }

    private void startForegroundNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "Mbcast 教室大螢幕常駐服務", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("維持與主控台之即時廣播、媒體推播與指令連線");
                nm.createNotificationChannel(ch);
            }

            Intent launchIntent = new Intent(this, MainActivity.class);
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int piFlags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    ? (PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
                    : PendingIntent.FLAG_UPDATE_CURRENT;
            PendingIntent pi = PendingIntent.getActivity(this, 0, launchIntent, piFlags);

            Notification.Builder builder = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);

            Notification notif = builder
                    .setContentTitle("Mbcast 教室大螢幕端")
                    .setContentText("已就緒，正在監聽校園廣播與教學推播")
                    .setSmallIcon(R.drawable.ic_launcher)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build();

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Exception e) {
            Log.e(TAG, "startForegroundNotification error", e);
        }
    }

    private void triggerReconnect() {
        forceReconnectFlag = true;
        synchronized (wsLock) {
            if (activeWs != null) {
                try {
                    activeWs.close(1000, "reconnect");
                } catch (Exception ignored) {
                }
                activeWs = null;
            }
        }
    }

    private boolean wsSendSafe(String text) {
        synchronized (wsLock) {
            if (activeWs == null)
                return false;
            try {
                return activeWs.send(text);
            } catch (Exception e) {
                return false;
            }
        }
    }

    private void updateStatus(String text, String colorHex) {
        statusText = text;
        statusColor = colorHex;
        broadcastStatus();
    }

    private void broadcastStatus() {
        Intent i = new Intent(ACTION_STATUS_CHANGED);
        i.setPackage(getPackageName());
        i.putExtra("status_text", statusText);
        i.putExtra("status_color", statusColor);
        i.putExtra("connected", wsConnected);
        i.putExtra("rtt_ms", wsRttMs);
        i.putExtra("server_target", currentTarget);
        i.putExtra("client_id", config.getClientId(this));
        i.putExtra("group", config.getGroup());
        i.putExtra("network_mode", config.getNetworkMode());
        i.putExtra("local_ip", NetworkUtils.getLocalIpAddress(this));
        sendBroadcast(i);
    }

    private void dispatchUiCommand(String cmd, String args) {
        // 0. 收到廣播/推播/鎖屏時，自動喚醒並嘗試透過 BenQ/ViewSonic LAN 協議切回 Android 訊號源，
        // 避免大電視原本停在 HDMI1/OPS 導致全班看不到廣播！
        if (!"screenshot".equals(cmd) && !"set_volume".equals(cmd) && !"unmute".equals(cmd)
                && !"close_fullscreen_media".equals(cmd) && !"close_window".equals(cmd)
                && !"unlock_screen".equals(cmd)) {
            BenqController.wakeScreen(this);
            new Thread(() -> BenqController.switchSource(AgentService.this, "android")).start();
        }

        // 1. 跑馬燈 / 公告彈窗 / AI 卡片：若已開啟系統懸浮權限，直接浮於白板/簡報/所有 App 最上層，不打斷上課！
        if (overlayManager != null && OverlayManager.canDrawOverlays(this)) {
            if ("marquee".equals(cmd) && overlayManager.showMarquee(args, () -> sendCommandToActivity("marquee", args))) {
                return;
            }
            if (("popup".equals(cmd) || "native_msg".equals(cmd) || "show_message".equals(cmd)
                    || "alert".equals(cmd) || "msg".equals(cmd)) && overlayManager.showSystemPopup(args)) {
                return;
            }
            if ("smart_card".equals(cmd) && overlayManager.showSmartCard(args)) {
                return;
            }
        }

        // 2. 全螢幕媒體 / 鎖屏 / 遠端網頁：強制將大螢幕介面帶至前景
        sendCommandToActivity(cmd, args);
    }

    private void sendCommandToActivity(String cmd, String args) {
        if ("screenshot".equals(cmd) && !MainActivity.isForegroundActive()) {
            // App 目前在背景常駐 (大螢幕停在桌面/白板/其他 App)，直接產生即時狀態圖卡回傳，避免主控台顯示「無畫面」
            sendBackgroundStatusScreenshotAsync();
            return;
        }
        if (!"screenshot".equals(cmd) && !"set_volume".equals(cmd) && !"unmute".equals(cmd)) {
            try {
                Intent bringFront = new Intent(this, MainActivity.class);
                bringFront.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                startActivity(bringFront);
            } catch (Exception ignored) {
            }
        }
        Intent bcast = new Intent(ACTION_COMMAND);
        bcast.setPackage(getPackageName());
        bcast.putExtra("cmd", cmd);
        bcast.putExtra("args", args != null ? args : "");
        bcast.putExtra("server_target", currentTarget);
        sendBroadcast(bcast);
    }

    // ==================== WebSocket 雙網主迴圈 ====================
    private void startWebSocketLoop() {
        wsLoopThread = new Thread(() -> {
            int localFailures = 0;
            int cloudFailures = 0;
            long lastGitHubFetchMs = 0L;

            while (running.get()) {
                forceReconnectFlag = false;
                String mode = config.getNetworkMode();
                String target = (currentTarget != null) ? currentTarget.trim() : "";

                // 1. 依網路模式決定目標位址
                if (AgentConfig.MODE_CLOUD.equals(mode)) {
                    if (!NetworkUtils.isTunnelUrl(target)) {
                        target = config.getCloudRelayUrl();
                        currentTarget = target;
                    }
                } else if (AgentConfig.MODE_LAN.equals(mode)) {
                    if (target.isEmpty() || "255.255.255.255".equals(target) || NetworkUtils.isTunnelUrl(target)) {
                        String lastLan = config.getLastLanIp();
                        if (!lastLan.isEmpty()) {
                            target = lastLan;
                            currentTarget = target;
                        } else {
                            updateStatus("🟡 校內直連模式：等待主控端 UDP 廣播...", "#EAB308");
                            sleepQuietly(1500);
                            continue;
                        }
                    }
                } else {
                    // auto 智慧雙網模式
                    if (target.isEmpty() || "255.255.255.255".equals(target)) {
                        String lastLan = config.getLastLanIp();
                        if (!lastLan.isEmpty()
                                && NetworkUtils.testHostReachable(lastLan, AgentConfig.SERVER_HTTP_PORT, 1000)) {
                            target = lastLan;
                            currentTarget = target;
                        } else {
                            target = config.getCloudRelayUrl();
                            currentTarget = target;
                        }
                    }
                }

                boolean isTunnel = NetworkUtils.isTunnelUrl(target);

                // 2. 若目標為私有內網 IP，先做快速 TCP 連通檢測
                if (!isTunnel && NetworkUtils.isPrivateIp(target)) {
                    boolean ok = NetworkUtils.testHostReachable(target, AgentConfig.SERVER_HTTP_PORT, 1500);
                    if (!ok) {
                        localFailures++;
                        if (localFailures >= 2 && !AgentConfig.MODE_LAN.equals(mode)) {
                            String cloudUrl = config.getCloudRelayUrl();
                            if (cloudUrl != null && !cloudUrl.isEmpty() && !cloudUrl.equals(target)) {
                                Log.i(TAG, "[FAST-FAILOVER] LAN unreachable, switching to cloud: " + cloudUrl);
                                target = cloudUrl;
                                currentTarget = cloudUrl;
                                isTunnel = true;
                                localFailures = 0;
                            }
                        } else if (AgentConfig.MODE_LAN.equals(mode)) {
                            updateStatus("🟡 校內主控端暫不可達 (" + target + ")，重試中...", "#EAB308");
                            sleepQuietly(1500);
                            continue;
                        }
                    } else {
                        localFailures = 0;
                    }
                }

                final String connectedTarget = target;
                final boolean connectedIsTunnel = isTunnel;
                final String wsUrl = NetworkUtils.buildWebSocketUrl(connectedTarget);
                if (wsUrl.isEmpty()) {
                    sleepQuietly(1500);
                    continue;
                }

                updateStatus("🟡 正在連線至 " + NetworkUtils.stripSchemeAndPort(connectedTarget) + "...", "#EAB308");
                Log.i(TAG, "Connecting WS: " + wsUrl);

                CountDownLatch closeLatch = new CountDownLatch(1);
                AtomicBoolean opened = new AtomicBoolean(false);
                final String[] failReasonHolder = new String[]{""};

                Request req = new Request.Builder()
                        .url(wsUrl)
                        .header("User-Agent", "Mbcast-AndroidTV/" + AgentConfig.AGENT_VERSION)
                        .build();

                WebSocket ws = httpClient.newWebSocket(req, new WebSocketListener() {
                    @Override
                    public void onOpen(WebSocket webSocket, Response response) {
                        synchronized (wsLock) {
                            activeWs = webSocket;
                        }
                        opened.set(true);
                        wsConnected = true;
                        lastServerSeenMs = System.currentTimeMillis();

                        String hostLabel = NetworkUtils.stripSchemeAndPort(connectedTarget);
                        if (connectedIsTunnel) {
                            updateStatus("☁️ 已連線 (雲端穿透: " + hostLabel + ")", "#3B82F6");
                        } else {
                            updateStatus("🟢 已連線 (校內直連: " + hostLabel + ")", "#22C55E");
                        }

                        // 送出 REGISTER 報到
                        String cid = config.getClientId(AgentService.this);
                        String grp = config.getGroup();
                        String mac = NetworkUtils.getStableMacAddress(AgentService.this);
                        String st = isPlayingMedia ? "PLAYING" : "IDLE";
                        wsSendSafe("REGISTER|" + cid + "|" + grp + "|" + mac + "|" + cid + "|"
                                + AgentConfig.AGENT_FULL_VERSION + "|" + st);
                    }

                    @Override
                    public void onMessage(WebSocket webSocket, String text) {
                        lastServerSeenMs = System.currentTimeMillis();
                        handleIncomingWsMessage(text);
                    }

                    @Override
                    public void onClosing(WebSocket webSocket, int code, String reason) {
                        webSocket.close(1000, null);
                    }

                    @Override
                    public void onClosed(WebSocket webSocket, int code, String reason) {
                        cleanupWs(webSocket);
                        closeLatch.countDown();
                    }

                    @Override
                    public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                        int httpCode = (response != null) ? response.code() : 0;
                        String errType = (t != null) ? t.getClass().getSimpleName() : "";
                        String errMsg = (t != null && t.getMessage() != null) ? t.getMessage() : "";
                        String shortReason;
                        if (httpCode == 530 || httpCode == 502 || httpCode == 404) {
                            shortReason = "隧道已失效(HTTP " + httpCode + ")";
                        } else if (httpCode > 0) {
                            shortReason = "HTTP " + httpCode;
                        } else if (errType.contains("UnknownHost")) {
                            shortReason = "DNS無法解析(無網際網路)";
                        } else if (errType.contains("SSL") || errType.contains("Cert")) {
                            shortReason = "SSL憑證交握失敗";
                        } else if (errType.contains("Timeout")) {
                            shortReason = "連線逾時";
                        } else if (errType.contains("ConnectException")) {
                            shortReason = "主控端拒絕連線/未啟動";
                        } else {
                            shortReason = !errType.isEmpty() ? errType : "網路中斷";
                        }
                        failReasonHolder[0] = shortReason;
                        Log.w(TAG, "WS Failure (" + wsUrl + "): [" + shortReason + "] " + errMsg);
                        cleanupWs(webSocket);
                        closeLatch.countDown();
                    }

                    private void cleanupWs(WebSocket webSocket) {
                        synchronized (wsLock) {
                            if (activeWs == webSocket) {
                                activeWs = null;
                            }
                        }
                        wsConnected = false;
                    }
                });

                // 存活心跳與雙網自動晉級迴圈
                long lastHbMs = System.currentTimeMillis();
                long lastPingMs = System.currentTimeMillis();
                long lastLanProbeMs = System.currentTimeMillis();
                long hbIntervalMs = connectedIsTunnel ? 8000L : 5000L;

                while (running.get() && closeLatch.getCount() > 0 && !forceReconnectFlag) {
                    try {
                        if (closeLatch.await(1000, TimeUnit.MILLISECONDS)) {
                            break;
                        }
                    } catch (InterruptedException e) {
                        break;
                    }

                    if (!opened.get())
                        continue;

                    long now = System.currentTimeMillis();

                    // 若目標伺服器已變更，立即重連
                    String normCur = NetworkUtils.stripSchemeAndPort(currentTarget);
                    String normConn = NetworkUtils.stripSchemeAndPort(connectedTarget);
                    if (!normCur.isEmpty() && !normCur.equals(normConn)) {
                        Log.i(TAG, "Target changed " + normConn + " -> " + normCur + ", reconnecting...");
                        ws.close(1000, "target_changed");
                        break;
                    }

                    // 雲端看門狗 (28 秒無回應主動重連)
                    if (connectedIsTunnel && (now - lastServerSeenMs > 28000L)) {
                        Log.w(TAG, "Cloud WS timeout (>28s), reconnecting...");
                        ws.close(1000, "watchdog_timeout");
                        break;
                    }

                    // 雙網智慧晉級：在雲端模式且網路模式為 auto，每 25 秒靜默探測內網主控端是否恢復
                    if (connectedIsTunnel && AgentConfig.MODE_AUTO.equals(config.getNetworkMode())
                            && (now - lastLanProbeMs > 25000L)) {
                        lastLanProbeMs = now;
                        String candLan = config.getLastLanIp();
                        if (!candLan.isEmpty()
                                && NetworkUtils.testHostReachable(candLan, AgentConfig.SERVER_HTTP_PORT, 900)) {
                            Log.i(TAG, "[AUTO-PROMOTE] LAN controller recovered: " + candLan);
                            currentTarget = candLan;
                            config.setServerTarget(candLan);
                            ws.close(1000, "promote_to_lan");
                            break;
                        }
                    }

                    // 週期性 HELLO 心跳與 PING 延遲偵測
                    if (now - lastHbMs >= hbIntervalMs) {
                        lastHbMs = now;
                        String cid = config.getClientId(AgentService.this);
                        String grp = config.getGroup();
                        String mac = NetworkUtils.getStableMacAddress(AgentService.this);
                        String st = isPlayingMedia ? "PLAYING" : "IDLE";
                        if (!wsSendSafe("HELLO|" + cid + "|" + grp + "|0|" + mac + "|" + cid + "|"
                                + AgentConfig.AGENT_FULL_VERSION + "|" + st)) {
                            ws.close(1000, "hb_failed");
                            break;
                        }
                        if (now - lastPingMs >= 16000L) {
                            lastPingMs = now;
                            double sec = now / 1000.0;
                            wsSendSafe(String.format(Locale.US, "PING|%.3f", sec));
                        }
                    }
                }

                // 連線結束後的失敗計數與自動故障轉移
                wsConnected = false;
                if (opened.get()) {
                    localFailures = 0;
                    cloudFailures = 0;
                } else {
                    String why = (failReasonHolder[0] != null && !failReasonHolder[0].isEmpty())
                            ? (" [" + failReasonHolder[0] + "]") : "";
                    updateStatus("🔴 連線失敗" + why + "，重新搜尋主控端...", "#EF4444");
                    if (!connectedIsTunnel) {
                        localFailures++;
                        if (localFailures >= 2 && !AgentConfig.MODE_LAN.equals(config.getNetworkMode())) {
                            String cloudUrl = config.getCloudRelayUrl();
                            if (!cloudUrl.isEmpty() && !cloudUrl.equals(connectedTarget)) {
                                currentTarget = cloudUrl;
                                localFailures = 0;
                            }
                        }
                    } else {
                        cloudFailures++;
                        boolean switchedToLan = false;
                        if (cloudFailures >= 2 && !AgentConfig.MODE_CLOUD.equals(config.getNetworkMode())) {
                            String lastLan = config.getLastLanIp();
                            if (!lastLan.isEmpty()
                                    && NetworkUtils.testHostReachable(lastLan, AgentConfig.SERVER_HTTP_PORT, 900)) {
                                currentTarget = lastLan;
                                cloudFailures = 0;
                                switchedToLan = true;
                            }
                        }
                        long nowFetch = System.currentTimeMillis();
                        // 每 12 秒最多向 GitHub 查詢一次最新網址，避免學校共用 IP 觸發 GitHub 60次/小時 速率限制
                        if (!switchedToLan && (nowFetch - lastGitHubFetchMs >= 12000L)) {
                            lastGitHubFetchMs = nowFetch;
                            updateStatus("🔎 " + (why.isEmpty() ? "隧道中斷" : failReasonHolder[0]) + "，查詢 GitHub 最新網址...", "#EAB308");
                            String discovered = NetworkUtils.fetchDynamicRelayFromCloud(4500, connectedTarget);
                            if (discovered != null && !discovered.equalsIgnoreCase(connectedTarget)) {
                                Log.i(TAG, "[DYNAMIC-DISCOVERY] New cloud relay: " + discovered);
                                config.setCloudRelayUrl(discovered);
                                currentTarget = discovered;
                                cloudFailures = 0;
                                updateStatus("🔄 已取得 GitHub 新網址，切換連線中...", "#3B82F6");
                            } else {
                                String ghErr = NetworkUtils.getLastDiscoveryError();
                                if (ghErr != null && !ghErr.isEmpty()) {
                                    updateStatus("🔴 " + (why.isEmpty() ? "連線失敗" : failReasonHolder[0]) + " | GitHub: " + ghErr, "#EF4444");
                                }
                            }
                        }
                    }
                }

                sleepQuietly(connectedIsTunnel ? 1800 : 800);
            }
        }, "Mbcast-WS-Loop");
        wsLoopThread.setDaemon(true);
        wsLoopThread.start();
    }

    private void handleIncomingWsMessage(String data) {
        if (data == null || data.isEmpty())
            return;

        if ("PONG".equals(data) || data.startsWith("PONG|")) {
            if (data.startsWith("PONG|")) {
                try {
                    double sentSec = Double.parseDouble(data.substring(5).trim());
                    double nowSec = System.currentTimeMillis() / 1000.0;
                    wsRttMs = (int) Math.max(1, Math.round((nowSec - sentSec) * 1000.0));
                    broadcastStatus();
                } catch (Exception ignored) {
                }
            }
            return;
        }

        if (data.startsWith("SET_CLOUD_RELAY|")) {
            String newRelay = data.substring("SET_CLOUD_RELAY|".length()).trim();
            if (NetworkUtils.isTunnelUrl(newRelay)) {
                config.setCloudRelayUrl(newRelay);
            }
            return;
        }

        if (data.startsWith("REGISTERED|OK")) {
            String[] parts = data.split("\\|");
            for (int i = 2; i < parts.length; i++) {
                String seg = parts[i].trim();
                String segUp = seg.toUpperCase(Locale.US);
                if (NetworkUtils.isTunnelUrl(seg) || seg.startsWith("http://") || seg.startsWith("https://")) {
                    config.setCloudRelayUrl(seg);
                } else if (!seg.isEmpty() && !segUp.startsWith("DESKTOP-") && !segUp.startsWith("TV-")
                        && !"STUDENT_PC".equals(segUp) && !"LOCALHOST".equals(segUp)) {
                    // 僅當主控端回傳正式綁定名稱 (非 TV-/DESKTOP- 預設名) 時才採用，避免覆蓋使用者自訂的教室名稱
                    config.setClientId(seg);
                }
            }
            broadcastStatus();
            // 報到成功後 1 秒主動回報一張大螢幕畫面供老師監看
            new Thread(() -> {
                sleepQuietly(1000);
                dispatchUiCommand("screenshot", "");
            }).start();
            return;
        }

        if (data.startsWith("P2P_OFFER|")) {
            // 大螢幕 Android 端直接平滑降級為老師畫面 HTTP/MJPEG 全螢幕即時教學廣播
            try {
                JSONObject mediaObj = new JSONObject();
                mediaObj.put("media_type", "video");
                mediaObj.put("url", "/stream/teacher_screen.mjpg");
                mediaObj.put("title", "👨‍🏫 教師電腦即時教學廣播");
                mediaObj.put("duration", 0);
                mediaObj.put("allow_close", false);
                mediaObj.put("volume", 100);
                mediaObj.put("show_video", true);
                handleFullscreenMedia(mediaObj.toString());
            } catch (Exception ignored) {
            }
            return;
        }

        processProtocolPacket(data, true);
    }

    // ==================== UDP 8080 心跳 + UDP 8081 監聽 ====================
    private void startUdpHeartbeatLoop() {
        udpHelloThread = new Thread(() -> {
            while (running.get()) {
                sendUdpHelloOnce();
                sleepQuietly(15000);
            }
        }, "Mbcast-UDP-Hello");
        udpHelloThread.setDaemon(true);
        udpHelloThread.start();
    }

    private void sendUdpHelloOnce() {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setBroadcast(true);
            String cid = config.getClientId(this);
            String grp = config.getGroup();
            String mac = NetworkUtils.getStableMacAddress(this);
            String st = isPlayingMedia ? "PLAYING" : "IDLE";
            String payload = "HELLO|" + cid + "|" + grp + "|" + AgentConfig.CLIENT_UDP_PORT
                    + "|" + mac + "|" + cid + "|" + AgentConfig.AGENT_FULL_VERSION + "|" + st;
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);

            // 全網廣播
            sock.send(new DatagramPacket(bytes, bytes.length,
                    InetAddress.getByName("255.255.255.255"), AgentConfig.SERVER_UDP_PORT));

            // 若有已知 LAN IP，同時單播一份提高可靠性
            String lanIp = config.getLastLanIp();
            if (!lanIp.isEmpty() && NetworkUtils.isPrivateIp(lanIp)) {
                sock.send(new DatagramPacket(bytes, bytes.length,
                        InetAddress.getByName(lanIp), AgentConfig.SERVER_UDP_PORT));
            }
        } catch (Exception ignored) {
        } finally {
            if (sock != null && !sock.isClosed()) {
                sock.close();
            }
        }
    }

    private void startUdpListener() {
        udpListenThread = new Thread(() -> {
            try {
                udpListenSocket = new DatagramSocket(AgentConfig.CLIENT_UDP_PORT);
                udpListenSocket.setBroadcast(true);
                byte[] buf = new byte[8192];

                while (running.get() && !udpListenSocket.isClosed()) {
                    try {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        udpListenSocket.receive(pkt);
                        String senderIp = pkt.getAddress() != null ? pkt.getAddress().getHostAddress() : "";
                        String text = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8).trim();
                        if (text.isEmpty())
                            continue;

                        handleUdpPacket(text, senderIp);
                    } catch (Exception e) {
                        if (!running.get())
                            break;
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "UDP listen bind error on port " + AgentConfig.CLIENT_UDP_PORT, e);
            }
        }, "Mbcast-UDP-Listen");
        udpListenThread.setDaemon(true);
        udpListenThread.start();
    }

    private void handleUdpPacket(String text, String senderIp) {
        if (text.startsWith("DISCOVER")) {
            if (AgentConfig.MODE_CLOUD.equals(config.getNetworkMode())) {
                return;
            }
            String srvIp = senderIp;
            if (text.contains("|")) {
                for (String seg : text.split("\\|")) {
                    if (seg.startsWith("SERVER_IP=")) {
                        String cand = seg.substring("SERVER_IP=".length()).trim();
                        if (!cand.isEmpty() && !"255.255.255.255".equals(cand)) {
                            srvIp = cand;
                            break;
                        }
                    }
                }
            }
            if (srvIp != null && !srvIp.isEmpty() && !"127.0.0.1".equals(srvIp) && !"255.255.255.255".equals(srvIp)) {
                config.setLastLanIp(srvIp);
                boolean shouldSwitch = currentTarget.isEmpty()
                        || "255.255.255.255".equals(currentTarget)
                        || AgentConfig.MODE_LAN.equals(config.getNetworkMode())
                        || NetworkUtils.isTunnelUrl(currentTarget)
                        || !wsConnected;
                if (shouldSwitch) {
                    currentTarget = srvIp;
                    config.setServerTarget(srvIp);
                    triggerReconnect();
                }
                sendUdpHelloOnce();
            }
            return;
        }

        // 自動從任何有效 UDP 封包學習內網主控端 IP
        if (senderIp != null && !senderIp.isEmpty() && !"127.0.0.1".equals(senderIp)
                && !"255.255.255.255".equals(senderIp) && NetworkUtils.isPrivateIp(senderIp)) {
            config.setLastLanIp(senderIp);
            if (currentTarget.isEmpty() && !AgentConfig.MODE_CLOUD.equals(config.getNetworkMode())) {
                currentTarget = senderIp;
                config.setServerTarget(senderIp);
            }
        }

        processProtocolPacket(text, false);
    }

    // ==================== 統一協議指令解析器 (WS + UDP 共用) ====================
    private void processProtocolPacket(String text, boolean fromWs) {
        if (text.startsWith("SMART_CARD:")) {
            dispatchUiCommand("smart_card", text.substring(11).trim());
            return;
        }
        if (text.startsWith("POPUP:") || text.startsWith("NATIVE_MSG:")) {
            int idx = text.indexOf(':');
            dispatchUiCommand("popup", text.substring(idx + 1).trim());
            return;
        }
        if (text.startsWith("MARQUEE:")) {
            dispatchUiCommand("marquee", text.substring(8).trim());
            return;
        }
        if (text.startsWith("FULLSCREEN_MEDIA:")) {
            handleFullscreenMedia(text.substring(17).trim());
            return;
        }
        if (text.startsWith("CLOSE_FULLSCREEN_MEDIA")) {
            dispatchUiCommand("close_fullscreen_media", "");
            return;
        }

        if (text.startsWith("CMD|")) {
            String[] parts = text.split("\\|", 3);
            if (parts.length < 2)
                return;
            String p1 = parts[1];
            String p2 = parts.length > 2 ? parts[2] : "";

            String targetId = "ALL";
            String realCmd = p1;
            String realArgs = p2;

            if (p1.startsWith("TARGET=")) {
                targetId = p1.substring("TARGET=".length()).trim();
                int pipeIdx = p2.indexOf('|');
                if (pipeIdx >= 0) {
                    realCmd = p2.substring(0, pipeIdx);
                    realArgs = p2.substring(pipeIdx + 1);
                } else {
                    realCmd = p2;
                    realArgs = "";
                }
            }

            if (!fromWs && !isTargetMatch(targetId)) {
                return;
            }
            executeCommand(realCmd.trim().toLowerCase(Locale.US), realArgs);
        }
    }

    private boolean isTargetMatch(String targetId) {
        if (targetId == null || targetId.isEmpty() || "ALL".equalsIgnoreCase(targetId)) {
            return true;
        }
        String myId = config.getClientId(this).toUpperCase(Locale.US);
        String myIp = NetworkUtils.getLocalIpAddress(this).toUpperCase(Locale.US);
        String myMac = NetworkUtils.getStableMacAddress(this).replace(":", "").toUpperCase(Locale.US);
        String myModel = (Build.MODEL != null ? Build.MODEL : "").toUpperCase(Locale.US);

        for (String token : targetId.split(",")) {
            String t = token.trim().toUpperCase(Locale.US);
            if (t.isEmpty())
                continue;
            if ("ALL".equals(t) || t.equals(myId) || t.equals(myIp) || t.equals(myMac) || t.equals(myModel)
                    || myId.contains(t) || t.contains(myId)) {
                return true;
            }
        }
        return false;
    }

    private void handleFullscreenMedia(String payload) {
        try {
            JSONObject obj = payload.startsWith("{") ? new JSONObject(payload) : new JSONObject().put("url", payload);
            String tGroup = obj.optString("target_group", obj.optString("group", "ALL"));
            if (!config.isTargetGroup(tGroup)) {
                return;
            }
            String key = obj.optString("url", "") + "_" + obj.optString("media_type", "") + "_"
                    + obj.optInt("duration", 20);
            long now = System.currentTimeMillis();
            if (now - lastMediaPushMs < 3000L && key.equals(lastMediaPushKey)) {
                return;
            }
            lastMediaPushMs = now;
            lastMediaPushKey = key;
            dispatchUiCommand("fullscreen_media", payload);
        } catch (Exception e) {
            dispatchUiCommand("fullscreen_media", payload);
        }
    }

    private void executeCommand(String cmd, String args) {
        Log.i(TAG, "[CMD] " + cmd + " | " + (args.length() > 80 ? args.substring(0, 80) + "..." : args));
        switch (cmd) {
            case "set_cloud_relay":
            case "set_relay":
            case "update_relay":
                if (NetworkUtils.isTunnelUrl(args)) {
                    config.setCloudRelayUrl(args);
                    if (AgentConfig.MODE_CLOUD.equals(config.getNetworkMode())
                            || NetworkUtils.isTunnelUrl(currentTarget)) {
                        currentTarget = NetworkUtils.normalizeCloudUrl(args);
                        triggerReconnect();
                    }
                }
                break;

            case "set_id":
                if (!args.trim().isEmpty()) {
                    config.setClientId(args.trim());
                    broadcastStatus();
                    reRegisterNow();
                }
                break;

            case "set_group":
                if (!args.trim().isEmpty()) {
                    config.setGroup(args.trim());
                    broadcastStatus();
                    reRegisterNow();
                }
                break;

            case "set_network_mode": {
                String m = args.trim().toLowerCase(Locale.US);
                if (AgentConfig.MODE_AUTO.equals(m) || AgentConfig.MODE_LAN.equals(m)
                        || AgentConfig.MODE_CLOUD.equals(m)) {
                    config.setNetworkMode(m);
                    broadcastStatus();
                    triggerReconnect();
                }
                break;
            }

            case "ring":
                playBellRingAsync();
                break;

            case "unmute":
                setSystemVolumePercent(100);
                dispatchUiCommand("unmute", "");
                break;

            case "set_volume": {
                try {
                    int pct = Math.max(0, Math.min(100, (int) Float.parseFloat(args.trim())));
                    setSystemVolumePercent(pct);
                    dispatchUiCommand("set_volume", String.valueOf(pct));
                } catch (Exception ignored) {
                }
                break;
            }

            case "media_control": {
                try {
                    JSONObject obj = new JSONObject(args);
                    String tg = obj.optString("target_group", obj.optString("group", "ALL"));
                    if (!config.isTargetGroup(tg))
                        return;
                    String action = obj.optString("action", "");
                    if ("close".equals(action)) {
                        dispatchUiCommand("close_fullscreen_media", "");
                    } else if ("volume".equals(action) || "set_volume".equals(action)) {
                        int pct = Math.max(0, Math.min(100, obj.optInt("volume", 100)));
                        setSystemVolumePercent(pct);
                        dispatchUiCommand("set_volume", String.valueOf(pct));
                    }
                } catch (Exception ignored) {
                }
                break;
            }

            case "fullscreen_media":
                handleFullscreenMedia(args);
                break;

            case "update_agent":
            case "update_tv_apk":
            case "update_apk":
                // 直接於背景服務執行下載並拉起系統安裝器 (即使 MainActivity 在背景也絕不漏接！)
                ApkUpdater.checkAndUpdate(AgentService.this, currentTarget, args, true,
                        new ApkUpdater.UpdateCallback() {
                            @Override
                            public void onProgress(String message) {
                                Log.i(TAG, "[OTA] " + message);
                            }

                            @Override
                            public void onComplete(boolean launchedInstaller, String message) {
                                Log.i(TAG, "[OTA] done launched=" + launchedInstaller + " msg=" + message);
                            }
                        });
                break;

            case "benq_power_on":
            case "panel_power_on":
                new Thread(() -> {
                    BenqController.powerOn(AgentService.this);
                    dispatchUiCommand("wake_blackout", "");
                }).start();
                break;

            case "benq_power_off":
            case "panel_power_off":
            case "shutdown":
                performThreeTierPowerOffAsync();
                break;

            case "benq_source":
            case "panel_source": {
                final String srcArg = args.trim();
                new Thread(() -> {
                    if (srcArg.contains(":")) {
                        String[] sp = srcArg.split(":", 2);
                        BenqController.switchSource(AgentService.this, sp[1], sp[0]);
                    } else {
                        BenqController.switchSource(AgentService.this, srcArg);
                    }
                }).start();
                break;
            }

            case "benq_auto_shutdown":
            case "panel_auto_shutdown": {
                String val = args.trim().toLowerCase(Locale.US);
                if ("off".equals(val) || "disable".equals(val) || "0".equals(val) || val.isEmpty()) {
                    config.setAutoShutdownEnabled(false);
                } else {
                    config.setAutoShutdownTime(val);
                    config.setAutoShutdownEnabled(true);
                }
                broadcastStatus();
                break;
            }

            case "open_url":
            case "close_window":
            case "close_fullscreen_media":
            case "marquee":
            case "lock_screen":
            case "unlock_screen":
            case "screenshot":
            case "popup":
            case "native_msg":
            case "show_message":
            case "alert":
            case "msg":
                dispatchUiCommand(cmd, args);
                break;

            default:
                Log.d(TAG, "Ignored desktop-only/unknown command: " + cmd);
                break;
        }
    }

    private void reRegisterNow() {
        String cid = config.getClientId(this);
        String grp = config.getGroup();
        String mac = NetworkUtils.getStableMacAddress(this);
        String st = isPlayingMedia ? "PLAYING" : "IDLE";
        wsSendSafe("REGISTER|" + cid + "|" + grp + "|" + mac + "|" + cid + "|" + AgentConfig.AGENT_FULL_VERSION + "|"
                + st);
        sendUdpHelloOnce();
    }

    private void setSystemVolumePercent(int pct) {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int target = Math.round(max * (pct / 100f));
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
            }
        } catch (Exception ignored) {
        }
    }

    private void playBellRingAsync() {
        new Thread(() -> {
            ToneGenerator tg = null;
            try {
                tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 100);
                for (int i = 0; i < 6; i++) {
                    tg.startTone(ToneGenerator.TONE_DTMF_9, 320);
                    sleepQuietly(380);
                    tg.startTone(ToneGenerator.TONE_DTMF_D, 320);
                    sleepQuietly(380);
                }
            } catch (Exception ignored) {
            } finally {
                if (tg != null)
                    tg.release();
            }
        }).start();
    }

    /**
     * 背景常駐模式下的即時狀態圖卡截圖 (Android 限制背景無法擷取其他 App 畫面，改回傳即時資訊卡)
     */
    private void sendBackgroundStatusScreenshotAsync() {
        new Thread(() -> {
            try {
                android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(640, 360, android.graphics.Bitmap.Config.RGB_565);
                android.graphics.Canvas c = new android.graphics.Canvas(bmp);
                c.drawColor(android.graphics.Color.parseColor("#0F172A"));

                android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                p.setColor(android.graphics.Color.parseColor("#1E293B"));
                c.drawRect(24, 24, 616, 336, p);

                p.setColor(android.graphics.Color.parseColor("#38BDF8"));
                p.setTextSize(28f);
                p.setFakeBoldText(true);
                String cid = config.getClientId(AgentService.this);
                c.drawText("📺 " + cid + "  (" + AgentConfig.AGENT_FULL_VERSION + ")", 48, 86, p);

                p.setColor(android.graphics.Color.parseColor("#4ADE80"));
                p.setTextSize(24f);
                c.drawText("● 背景常駐連線中（目前位於桌面/白板/其他 App）", 48, 146, p);

                p.setColor(android.graphics.Color.parseColor("#F8FAFC"));
                p.setTextSize(42f);
                String nowStr = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date());
                c.drawText(nowStr, 48, 224, p);

                p.setColor(android.graphics.Color.parseColor("#94A3B8"));
                p.setFakeBoldText(false);
                p.setTextSize(20f);
                String ip = NetworkUtils.getLocalIpAddress(AgentService.this);
                String ov = OverlayManager.canDrawOverlays(AgentService.this) ? "懸浮✔" : "懸浮未開";
                String sl = ScreenSleepService.isEnabled() ? "熄屏✔" : "熄屏未開";
                c.drawText("群組: " + config.getGroup() + "  |  IP: " + ip + "  |  " + ov + " / " + sl, 48, 286, p);
                c.drawText("收到廣播或跑馬燈時將自動浮現或切回全螢幕", 48, 318, p);

                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 65, baos);
                bmp.recycle();

                String b64 = android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP);
                uploadScreenshotAsync(b64);
            } catch (Exception e) {
                Log.w(TAG, "sendBackgroundStatusScreenshotAsync error", e);
            }
        }, "Mbcast-BgStatus-SS").start();
    }

    /**
     * 同進程高速直傳截圖 (繞過 Android Binder Intent 大小限制與 startForegroundService 節流)
     */
    public static void uploadScreenshotDirect(String b64) {
        AgentService svc = activeInstance;
        if (svc != null && b64 != null && !b64.isEmpty()) {
            svc.uploadScreenshotAsync(b64);
        }
    }

    private void uploadScreenshotAsync(String b64) {
        new Thread(() -> {
            String cid = config.getClientId(this);
            String localIp = NetworkUtils.getLocalIpAddress(this);

            // 1. 優先透過 WebSocket 直傳
            if (wsConnected && wsSendSafe("SCREENSHOT|" + cid + "|" + b64 + "|" + localIp)) {
                Log.i(TAG, "Screenshot sent via WS (" + b64.length() + " chars)");
                return;
            }

            // 2. 保底透過 HTTP POST /api/report_screenshot
            String base = NetworkUtils.buildHttpBaseUrl(currentTarget);
            if (base.isEmpty())
                base = NetworkUtils.buildHttpBaseUrl(config.getCloudRelayUrl());
            if (base.isEmpty())
                return;

            HttpURLConnection conn = null;
            try {
                JSONObject payload = new JSONObject();
                payload.put("client_id", cid);
                payload.put("image", b64);
                payload.put("local_ip", localIp);
                payload.put("mac", NetworkUtils.getStableMacAddress(this));

                conn = (HttpURLConnection) new URL(base + "/api/report_screenshot").openConnection();
                NetworkUtils.applyCompatSsl(conn);
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("User-Agent", "Mbcast-AndroidTV-Screenshot/1.0");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                Log.i(TAG, "Screenshot HTTP upload code: " + code);
            } catch (Exception e) {
                Log.w(TAG, "Screenshot HTTP upload failed: " + e.getMessage());
            } finally {
                if (conn != null)
                    conn.disconnect();
            }
        }).start();
    }

    /**
     * 三層保底關機/休眠機制：
     * 1. BenQ / ViewSonic 官方 LAN Control 真正關機
     * 2. Android 無障礙服務系統級立即熄屏休眠 (GLOBAL_ACTION_LOCK_SCREEN)
     * 3. 解除常亮鎖定 + 最低亮度純黑省電幕 (讓系統自動休眠關機)
     */
    private void performThreeTierPowerOffAsync() {
        new Thread(this::performThreeTierPowerOff, "Mbcast-PowerOff").start();
    }

    private void performThreeTierPowerOff() {
        // 第 1 層：嘗試 BenQ / ViewSonic LAN 真正關機
        if (BenqController.powerOff(AgentService.this)) {
            Log.i(TAG, "[POWER-OFF] Tier 1 (Panel LAN) succeeded.");
            return;
        }
        // 第 2 層：嘗試 Android 無障礙系統級熄屏
        if (ScreenSleepService.lockScreenNow()) {
            Log.i(TAG, "[POWER-OFF] Tier 2 (Accessibility Lock/Sleep) succeeded.");
            dispatchUiCommand("sleep_blackout", "");
            return;
        }
        // 第 3 層：免權限保底 — 解除常亮 + 純黑最低亮度省電幕
        Log.i(TAG, "[POWER-OFF] Tier 3 (Blackout Power-Save + Release KeepScreenOn) triggered.");
        dispatchUiCommand("sleep_blackout", "");
    }

    private void startAutoShutdownScheduler() {
        autoShutdownThread = new Thread(() -> {
            java.text.SimpleDateFormat dayFmt = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US);
            java.text.SimpleDateFormat hmFmt = new java.text.SimpleDateFormat("HH:mm", Locale.US);
            while (running.get()) {
                try {
                    if (config.isAutoShutdownEnabled()) {
                        java.util.Date now = new java.util.Date();
                        String today = dayFmt.format(now);
                        String curHm = hmFmt.format(now);
                        String targetHm = config.getAutoShutdownTime();
                        if (curHm.equals(targetHm) && !today.equals(lastShutdownTriggeredDate)) {
                            lastShutdownTriggeredDate = today;
                            Log.i(TAG,
                                    "[AUTO-SHUTDOWN] Reached scheduled time " + targetHm + ", showing 30s warning...");
                            if (overlayManager != null) {
                                overlayManager.showShutdownCountdown(30, this::performThreeTierPowerOff);
                            } else {
                                performThreeTierPowerOff();
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
                sleepQuietly(20000);
            }
        }, "Mbcast-AutoShutdown");
        autoShutdownThread.setDaemon(true);
        autoShutdownThread.start();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    @Override
    public void onDestroy() {
        if (activeInstance == this)
            activeInstance = null;
        running.set(false);
        if (overlayManager != null)
            overlayManager.removeAll();
        triggerReconnect();
        if (udpListenSocket != null && !udpListenSocket.isClosed()) {
            udpListenSocket.close();
        }
        try {
            if (wakeLock != null && wakeLock.isHeld())
                wakeLock.release();
        } catch (Exception ignored) {
        }
        try {
            if (multicastLock != null && multicastLock.isHeld())
                multicastLock.release();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
