package com.relaybell.mbcast;

import android.content.Context;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.provider.Settings;
import android.util.Base64;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.OkHttpClient;

/**
 * 網路工具：IP/MAC 取得、私有網段判斷、雲端隧道判斷、URL 轉譯與 GitHub 動態公佈欄尋址
 */
public class NetworkUtils {

    public static String getLocalIpAddress(Context context) {
        // 1. 優先遍歷 NetworkInterface (支援有線乙太網 eth0 與 Wi-Fi wlan0，教室大螢幕多接有線網路)
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            String fallbackIp = null;
            for (NetworkInterface nif : interfaces) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName().toLowerCase(Locale.US);
                List<InetAddress> addrs = Collections.list(nif.getInetAddresses());
                for (InetAddress addr : addrs) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip != null && !ip.startsWith("127.")) {
                            if (name.startsWith("eth") || name.startsWith("wlan")) {
                                return ip;
                            }
                            if (fallbackIp == null) {
                                fallbackIp = ip;
                            }
                        }
                    }
                }
            }
            if (fallbackIp != null) return fallbackIp;
        } catch (Exception ignored) {
        }

        // 2. 備援透過 WifiManager
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && wm.getConnectionInfo() != null) {
                int ipInt = wm.getConnectionInfo().getIpAddress();
                if (ipInt != 0) {
                    return String.format(Locale.US, "%d.%d.%d.%d",
                            (ipInt & 0xff), (ipInt >> 8 & 0xff),
                            (ipInt >> 16 & 0xff), (ipInt >> 24 & 0xff));
                }
            }
        } catch (Exception ignored) {
        }
        return "127.0.0.1";
    }

    public static String getStableMacAddress(Context context) {
        // 嘗試讀取實體網卡 MAC
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface nif : interfaces) {
                String name = nif.getName().toLowerCase(Locale.US);
                if (!name.startsWith("eth") && !name.startsWith("wlan")) continue;
                byte[] macBytes = nif.getHardwareAddress();
                if (macBytes != null && macBytes.length == 6) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < macBytes.length; i++) {
                        if (i > 0) sb.append(":");
                        sb.append(String.format(Locale.US, "%02X", macBytes[i]));
                    }
                    String mac = sb.toString();
                    if (!"02:00:00:00:00:00".equals(mac) && !"00:00:00:00:00:00".equals(mac)) {
                        return mac;
                    }
                }
            }
        } catch (Exception ignored) {
        }

        // Android 10+ 無法讀取硬體 MAC 時，以 ANDROID_ID 產生穩定虛擬 MAC (確保主控台名冊可固定辨識)
        try {
            String androidId = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
            if (androidId == null || androidId.isEmpty()) androidId = "mbcast-tv";
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(androidId.getBytes(StandardCharsets.UTF_8));
            return String.format(Locale.US, "02:%02X:%02X:%02X:%02X:%02X",
                    hash[0] & 0xFF, hash[1] & 0xFF, hash[2] & 0xFF, hash[3] & 0xFF, hash[4] & 0xFF);
        } catch (Exception ignored) {
        }
        return "02:00:00:00:00:01";
    }

    public static boolean isObsoleteRelayUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase(Locale.US);
        return u.contains("renderbridge") || u.contains("onrender.com");
    }

    public static boolean isPrivateIp(String host) {
        if (host == null) return false;
        String s = stripSchemeAndPort(host);
        if (s.isEmpty()) return false;
        String[] parts = s.split("\\.");
        if (parts.length != 4) return false;
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            int c = Integer.parseInt(parts[2]);
            int d = Integer.parseInt(parts[3]);
            if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) {
                return false;
            }
            if (a == 10) return true;
            if (a == 172 && b >= 16 && b <= 31) return true;
            if (a == 192 && b == 168) return true;
            if (a == 169 && b == 254) return true;
            // 台灣校園 TANet 常見網段 (163.x / 140.x / 120.x) 視同校內直連 IP
            if (a == 163 || a == 140 || a == 120) return true;
            return false;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public static boolean isIpAddress(String host) {
        String s = stripSchemeAndPort(host);
        String[] parts = s.split("\\.");
        if (parts.length != 4) return false;
        try {
            for (String p : parts) {
                int v = Integer.parseInt(p);
                if (v < 0 || v > 255) return false;
            }
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public static boolean isTunnelUrl(String target) {
        if (target == null) return false;
        String s = target.trim().toLowerCase(Locale.US);
        if (s.isEmpty() || "255.255.255.255".equals(s)) return false;
        if (s.contains("trycloudflare.com") || s.contains("ngrok") || s.contains("loca.lt")
                || s.contains("cloudflare") || s.startsWith("https://") || s.startsWith("wss://")) {
            return true;
        }
        String host = stripSchemeAndPort(s);
        return !host.isEmpty() && !isIpAddress(host) && host.contains(".");
    }

    public static String normalizeCloudUrl(String url) {
        if (url == null) return "";
        String s = url.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            if (s.startsWith("wss://")) {
                s = "https://" + s.substring(6);
            } else if (s.startsWith("ws://")) {
                s = "http://" + s.substring(5);
            } else {
                s = "https://" + s;
            }
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    public static String stripSchemeAndPort(String target) {
        if (target == null) return "";
        String s = target.trim().toLowerCase(Locale.US);
        for (String prefix : new String[]{"https://", "http://", "wss://", "ws://"}) {
            if (s.startsWith(prefix)) {
                s = s.substring(prefix.length());
                break;
            }
        }
        int slashIdx = s.indexOf('/');
        if (slashIdx >= 0) s = s.substring(0, slashIdx);
        int colonIdx = s.indexOf(':');
        if (colonIdx >= 0) s = s.substring(0, colonIdx);
        return s;
    }

    public static boolean testHostReachable(String host, int port, int timeoutMs) {
        String cleanHost = stripSchemeAndPort(host);
        if (cleanHost.isEmpty() || "255.255.255.255".equals(cleanHost)) return false;
        try (Socket sock = new Socket()) {
            sock.connect(new InetSocketAddress(cleanHost, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static String buildHttpBaseUrl(String serverTarget) {
        if (serverTarget == null || serverTarget.trim().isEmpty() || "255.255.255.255".equals(serverTarget.trim())) {
            return "";
        }
        String s = serverTarget.trim();
        if (isTunnelUrl(s) || s.startsWith("http://") || s.startsWith("https://")) {
            return normalizeCloudUrl(s);
        }
        if (s.contains(":")) {
            return "http://" + s;
        }
        return "http://" + s + ":" + AgentConfig.SERVER_HTTP_PORT;
    }

    public static String buildWebSocketUrl(String serverTarget) {
        if (serverTarget == null || serverTarget.trim().isEmpty()) return "";
        String s = serverTarget.trim();
        if (isTunnelUrl(s)) {
            String wsProto = (s.startsWith("ws://") || s.startsWith("http://")) ? "ws://" : "wss://";
            String clean = s;
            for (String p : new String[]{"https://", "http://", "wss://", "ws://"}) {
                if (clean.startsWith(p)) {
                    clean = clean.substring(p.length());
                    break;
                }
            }
            while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
            if (!clean.endsWith("/ws/agent")) {
                return wsProto + clean + "/ws/agent";
            }
            return wsProto + clean;
        }
        String host = stripSchemeAndPort(s);
        return "ws://" + host + ":" + AgentConfig.SERVER_HTTP_PORT + "/ws/agent";
    }

    /**
     * 將相對路徑或內網主控端網址轉譯為當前有效連線 (內網或 Cloudflare 雲端隧道)
     * 使用 android.net.Uri 避免中文檔名、空白、全形符號或中括號引發 URISyntaxException
     */
    public static String translateUrl(String rawUrl, String currentServerTarget) {
        if (rawUrl == null) return "";
        String u = rawUrl.trim();
        if (u.isEmpty()) return "";

        String base = buildHttpBaseUrl(currentServerTarget);
        if (u.startsWith("/")) {
            return base.isEmpty() ? u : (base + encodeUrlPathPreservingEncoded(u));
        }

        // 若目前透過雲端隧道連線，且目標網址指向內網 :5050 主控端，則自動改寫為雲端隧道網域
        if (isTunnelUrl(currentServerTarget) && (u.startsWith("http://") || u.startsWith("https://"))) {
            try {
                Uri uri = Uri.parse(u);
                String h = uri.getHost();
                int port = uri.getPort();
                if (h != null && (isPrivateIp(h) || "localhost".equalsIgnoreCase(h) || "127.0.0.1".equals(h))
                        && (port == AgentConfig.SERVER_HTTP_PORT || port == -1)) {
                    String rawPath = uri.getEncodedPath();
                    if (rawPath == null) rawPath = "";
                    String encodedPath = encodeUrlPathPreservingEncoded(rawPath);
                    String query = uri.getEncodedQuery();
                    String qSuffix = (query != null && !query.isEmpty()) ? ("?" + query) : "";
                    return base + encodedPath + qSuffix;
                }
            } catch (Exception ignored) {
            }
        }
        return u;
    }

    /**
     * 安全編碼 URL 路徑中的中文/空白/特殊字元，同時保留 '/' 與已存在的 %XX 編碼
     */
    private static String encodeUrlPathPreservingEncoded(String path) {
        if (path == null || path.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        String[] segments = path.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) sb.append("/");
            String seg = segments[i];
            if (!seg.isEmpty()) {
                // 先解碼再編碼，避免二次編碼 (%25E5...) 同時確保原始中文/空白被正確編碼
                String decoded = Uri.decode(seg);
                sb.append(Uri.encode(decoded));
            }
        }
        return sb.toString();
    }

    private static volatile String lastDiscoveryError = "";

    public static String getLastDiscoveryError() {
        return lastDiscoveryError;
    }

    /**
     * 舊版 Android 大電視 (Android 7~11) 系統根憑證常過期或時鐘偏移，
     * 套用相容 SSLContext 避免連 GitHub / Cloudflare Tunnel 時直接拋出 SSLHandshakeException。
     */
    private static X509TrustManager createCompatTrustManager() {
        return new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
    }

    public static void applyCompatSsl(HttpURLConnection conn) {
        if (!(conn instanceof HttpsURLConnection)) return;
        try {
            X509TrustManager tm = createCompatTrustManager();
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, new TrustManager[]{tm}, new SecureRandom());
            HttpsURLConnection httpsConn = (HttpsURLConnection) conn;
            httpsConn.setSSLSocketFactory(sc.getSocketFactory());
            httpsConn.setHostnameVerifier((hostname, session) -> true);
        } catch (Exception ignored) {
        }
    }

    public static void applyCompatSsl(OkHttpClient.Builder builder) {
        if (builder == null) return;
        try {
            X509TrustManager tm = createCompatTrustManager();
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, new TrustManager[]{tm}, new SecureRandom());
            SSLSocketFactory ssf = sc.getSocketFactory();
            builder.sslSocketFactory(ssf, tm);
            builder.hostnameVerifier((hostname, session) -> true);
        } catch (Exception ignored) {
        }
    }

    /**
     * 從 GitHub 動態公佈欄獲取主控端最新 Cloudflare 穿透網址
     */
    public static String fetchDynamicRelayFromCloud(int timeoutMs) {
        return fetchDynamicRelayFromCloud(timeoutMs, null);
    }

    /**
     * 從 GitHub 動態公佈欄獲取主控端最新 Cloudflare 穿透網址。
     * 若 raw.githubusercontent.com 因 5 分鐘快取回傳已知失效的 excludeDeadUrl，
     * 會自動跳過快取並改查零快取的 GitHub Contents API。
     */
    public static String fetchDynamicRelayFromCloud(int timeoutMs, String excludeDeadUrl) {
        long cb = System.currentTimeMillis() / 1000L;
        String normDead = (excludeDeadUrl != null && !excludeDeadUrl.trim().isEmpty())
                ? normalizeCloudUrl(excludeDeadUrl) : "";
        String firstValidCandidate = null;
        StringBuilder errSummary = new StringBuilder();

        for (String baseAnchor : AgentConfig.DYNAMIC_DISCOVERY_URLS) {
            HttpURLConnection conn = null;
            try {
                String urlStr = baseAnchor + "?_cb=" + cb;
                conn = (HttpURLConnection) new URL(urlStr).openConnection();
                applyCompatSsl(conn);
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setUseCaches(false);
                conn.setRequestProperty("User-Agent", "Mbcast-AndroidTV-Discovery/" + AgentConfig.AGENT_VERSION);
                conn.setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate");
                conn.setRequestProperty("Pragma", "no-cache");
                conn.setRequestProperty("Accept", "application/vnd.github+json, text/plain, */*");

                int code = conn.getResponseCode();
                if (code == 200) {
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            sb.append(line).append("\n");
                        }
                    }
                    String raw = sb.toString().trim();
                    String content = raw;
                    if (raw.startsWith("{") && raw.contains("\"content\"")) {
                        JSONObject obj = new JSONObject(raw);
                        String b64 = obj.optString("content", "").replace("\n", "").trim();
                        content = new String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8).trim();
                    } else if (raw.contains("\n")) {
                        content = raw.split("\n")[0].trim();
                    }
                    if (!content.isEmpty() && isTunnelUrl(content) && !isObsoleteRelayUrl(content)) {
                        String normalized = normalizeCloudUrl(content);
                        if (firstValidCandidate == null) {
                            firstValidCandidate = normalized;
                        }
                        // 若與剛失效的網址相同，代表此 CDN 節點仍在舊快取中，繼續往下一站 (GitHub API) 查最新網址
                        if (!normDead.isEmpty() && normalized.equalsIgnoreCase(normDead)) {
                            continue;
                        }
                        lastDiscoveryError = "";
                        return normalized;
                    }
                } else {
                    if (errSummary.length() > 0) errSummary.append("; ");
                    errSummary.append("HTTP ").append(code);
                }
            } catch (Exception ex) {
                if (errSummary.length() > 0) errSummary.append("; ");
                errSummary.append(ex.getClass().getSimpleName());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        if (firstValidCandidate != null) {
            lastDiscoveryError = "GitHub 公佈欄尚未更新(仍為舊網址)";
            return firstValidCandidate;
        }
        lastDiscoveryError = errSummary.length() > 0 ? errSummary.toString() : "無法連線至 GitHub";
        return null;
    }
}

