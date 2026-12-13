package com.relaybell.mbcast;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * 集中管理教室大螢幕學生端設定與持久化狀態 (對應 student_agent.py 之設定機制)
 */
public class AgentConfig {

    public static final int AGENT_VERSION_CODE = 2539;
    public static final String AGENT_VERSION = "2.5.39";
    public static final String AGENT_FULL_VERSION = "v2.5.39-TV";

    public static final int SERVER_HTTP_PORT = 5050;
    public static final int SERVER_UDP_PORT = 8080;
    public static final int CLIENT_UDP_PORT = 8081;

    public static final String MODE_AUTO = "auto";
    public static final String MODE_LAN = "lan";
    public static final String MODE_CLOUD = "cloud";

    // 移除快取過久的 jsdelivr，保留 raw (高頻寬) 與 GitHub API (零快取即時備援)
    public static final String[] DYNAMIC_DISCOVERY_URLS = new String[]{
            "https://raw.githubusercontent.com/Albertyoung22/RenderBridge/main/current_relay.txt",
            "https://api.github.com/repos/Albertyoung22/RenderBridge/contents/current_relay.txt"
    };

    public static final String DEFAULT_CLOUD_RELAY =
            "https://reflect-cloudy-bailey-manor.trycloudflare.com";

    private static final String PREF_NAME = "mbcast_tv_agent_prefs";
    private static final String KEY_SERVER_TARGET = "server_target";
    private static final String KEY_LAST_LAN_IP = "last_lan_ip";
    private static final String KEY_CLOUD_RELAY = "cloud_relay";
    private static final String KEY_CLIENT_ID = "client_id";
    private static final String KEY_GROUP = "group_name";
    private static final String KEY_NETWORK_MODE = "network_mode";
    private static final String KEY_BENQ_PORT = "benq_lan_port";
    private static final String KEY_AUTO_SHUTDOWN_ENABLED = "auto_shutdown_enabled";
    private static final String KEY_AUTO_SHUTDOWN_TIME = "auto_shutdown_time";

    private final SharedPreferences prefs;

    public AgentConfig(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public String getServerTarget() {
        return prefs.getString(KEY_SERVER_TARGET, "").trim();
    }

    public void setServerTarget(String target) {
        if (target == null) return;
        String clean = target.trim();
        SharedPreferences.Editor ed = prefs.edit().putString(KEY_SERVER_TARGET, clean);
        if (NetworkUtils.isPrivateIp(clean)) {
            ed.putString(KEY_LAST_LAN_IP, clean);
        } else if (NetworkUtils.isTunnelUrl(clean)) {
            ed.putString(KEY_CLOUD_RELAY, NetworkUtils.normalizeCloudUrl(clean));
        }
        ed.apply();
    }

    public String getLastLanIp() {
        return prefs.getString(KEY_LAST_LAN_IP, "").trim();
    }

    public void setLastLanIp(String ip) {
        if (ip != null && NetworkUtils.isPrivateIp(ip.trim())) {
            prefs.edit().putString(KEY_LAST_LAN_IP, ip.trim()).apply();
        }
    }

    public String getCloudRelayUrl() {
        String saved = prefs.getString(KEY_CLOUD_RELAY, "").trim();
        if (!saved.isEmpty() && !NetworkUtils.isObsoleteRelayUrl(saved)) {
            return NetworkUtils.normalizeCloudUrl(saved);
        }
        return DEFAULT_CLOUD_RELAY;
    }

    public void setCloudRelayUrl(String url) {
        if (url == null) return;
        String clean = NetworkUtils.normalizeCloudUrl(url);
        if (!clean.isEmpty() && !NetworkUtils.isObsoleteRelayUrl(clean)) {
            prefs.edit().putString(KEY_CLOUD_RELAY, clean).apply();
        }
    }

    public String getClientId(Context context) {
        String saved = prefs.getString(KEY_CLIENT_ID, "").trim();
        if (!saved.isEmpty()) {
            return saved;
        }
        String ip = NetworkUtils.getLocalIpAddress(context);
        String suffix = ip.replace(".", "_");
        if (suffix.isEmpty() || "127_0_0_1".equals(suffix)) {
            String model = Build.MODEL != null ? Build.MODEL.replaceAll("[^A-Za-z0-9_-]", "") : "SCREEN";
            return "TV-" + model;
        }
        return "TV-" + suffix;
    }

    public void setClientId(String clientId) {
        if (clientId != null && !clientId.trim().isEmpty()) {
            prefs.edit().putString(KEY_CLIENT_ID, clientId.trim()).apply();
        }
    }

    public String getGroup() {
        String g = prefs.getString(KEY_GROUP, "class1").trim();
        return g.isEmpty() ? "class1" : g;
    }

    public void setGroup(String group) {
        if (group != null && !group.trim().isEmpty()) {
            prefs.edit().putString(KEY_GROUP, group.trim()).apply();
        }
    }

    public String getNetworkMode() {
        String m = prefs.getString(KEY_NETWORK_MODE, MODE_AUTO).trim().toLowerCase();
        if (MODE_LAN.equals(m) || MODE_CLOUD.equals(m) || MODE_AUTO.equals(m)) {
            return m;
        }
        return MODE_AUTO;
    }

    public void setNetworkMode(String mode) {
        if (mode == null) return;
        String m = mode.trim().toLowerCase();
        if (MODE_LAN.equals(m) || MODE_CLOUD.equals(m) || MODE_AUTO.equals(m)) {
            prefs.edit().putString(KEY_NETWORK_MODE, m).apply();
        }
    }

    public boolean isTargetGroup(String targetGroup) {
        if (targetGroup == null) return true;
        String tg = targetGroup.trim();
        if (tg.isEmpty() || "ALL".equalsIgnoreCase(tg) || "*".equals(tg)) {
            return true;
        }
        String myGroup = getGroup();
        String[] tokens = tg.split("[,;\\s]+");
        for (String tok : tokens) {
            if (tok.equalsIgnoreCase("ALL") || tok.equalsIgnoreCase(myGroup)) {
                return true;
            }
        }
        return false;
    }

    public int getBenqLanPort() {
        return prefs.getInt(KEY_BENQ_PORT, 4660);
    }

    public void setBenqLanPort(int port) {
        if (port > 0 && port <= 65535) {
            prefs.edit().putInt(KEY_BENQ_PORT, port).apply();
        }
    }

    public boolean isAutoShutdownEnabled() {
        return prefs.getBoolean(KEY_AUTO_SHUTDOWN_ENABLED, false);
    }

    public void setAutoShutdownEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_AUTO_SHUTDOWN_ENABLED, enabled).apply();
    }

    public String getAutoShutdownTime() {
        return prefs.getString(KEY_AUTO_SHUTDOWN_TIME, "17:30").trim();
    }

    public void setAutoShutdownTime(String hhmm) {
        if (hhmm != null && hhmm.trim().matches("^([01]?\\d|2[0-3]):[0-5]\\d$")) {
            String[] p = hhmm.trim().split(":");
            String normalized = String.format(java.util.Locale.US, "%02d:%02d",
                    Integer.parseInt(p[0]), Integer.parseInt(p[1]));
            prefs.edit().putString(KEY_AUTO_SHUTDOWN_TIME, normalized).apply();
        }
    }
}

