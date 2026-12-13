package com.relaybell.mbcast;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 教室大螢幕 APK 線上自動更新 (OTA) 模組 v2：
 * - 多端點自動故障轉移 (支援主控端傳入載點 / 內網直連 / Cloudflare 雲端隧道)
 * - 完整 SHA-256 校驗
 * - 主動授權系統套件安裝程式 URI 權限，相容 Android 5~14
 */
public class ApkUpdater {

    private static final String TAG = "MbcastApkUpdater";
    private static final String PREF_UPDATER = "mbcast_apk_updater";
    private static final String KEY_LAST_SHA = "last_installed_sha";
    private static final AtomicBoolean updating = new AtomicBoolean(false);

    public interface UpdateCallback {
        void onProgress(String message);
        void onComplete(boolean launchedInstaller, String message);
    }

    public static void checkAndUpdate(Context context, String serverTarget, boolean manualOrForce, UpdateCallback cb) {
        checkAndUpdate(context, serverTarget, "", manualOrForce, cb);
    }

    public static void checkAndUpdate(Context context, String serverTarget, String extraUrlsArg, boolean manualOrForce, UpdateCallback cb) {
        if (!updating.compareAndSet(false, true)) {
            postComplete(cb, false, "正在檢查或下載更新中，請稍候...");
            return;
        }

        final Context appCtx = context.getApplicationContext();
        new Thread(() -> {
            try {
                AgentConfig cfg = new AgentConfig(appCtx);
                List<String> candidateBases = collectCandidateBases(cfg, serverTarget, extraUrlsArg);
                if (candidateBases.isEmpty()) {
                    postComplete(cb, false, "尚未設定主控伺服器位址，無法檢查更新");
                    return;
                }

                postProgress(cb, "🔍 正在檢查最新版本...");
                int localCode = getLocalVersionCode(appCtx);

                // 1. 依序向候選主控端查詢 /api/tv_apk_version
                JSONObject meta = null;
                String activeBase = null;
                for (String base : candidateBases) {
                    String metaUrl = base + "/api/tv_apk_version?_cb=" + (System.currentTimeMillis() / 1000L);
                    JSONObject res = fetchJson(metaUrl, 4500);
                    if (res != null && res.optBoolean("ok", false)) {
                        meta = res;
                        activeBase = base;
                        break;
                    }
                }

                String remoteVersionName = "";
                String remoteSha = "";
                String downloadPath = "/download/tv-apk";
                int remoteCode = localCode;

                if (meta != null) {
                    remoteCode = meta.optInt("version_code", localCode);
                    remoteVersionName = meta.optString("version_name", "");
                    remoteSha = meta.optString("sha256", "").trim().toLowerCase(Locale.US);
                    downloadPath = meta.optString("download_path", "/download/tv-apk");

                    SharedPreferences sp = appCtx.getSharedPreferences(PREF_UPDATER, Context.MODE_PRIVATE);
                    String lastSha = sp.getString(KEY_LAST_SHA, "");
                    boolean hasNewerCode = remoteCode > localCode;
                    boolean hasDifferentSha = !remoteSha.isEmpty() && !remoteSha.equals(lastSha);

                    if (!manualOrForce && !hasNewerCode) {
                        postComplete(cb, false, "");
                        return;
                    }
                    if (manualOrForce && !hasNewerCode && !hasDifferentSha && !lastSha.isEmpty()) {
                        postComplete(cb, false, "✅ 目前已是最新版本 (" + AgentConfig.AGENT_FULL_VERSION + ")");
                        return;
                    }
                } else if (!manualOrForce) {
                    postComplete(cb, false, "");
                    return;
                }

                // 2. 依序嘗試候選載點下載新版 APK
                List<String> dlUrls = new ArrayList<>();
                if (activeBase != null) {
                    dlUrls.add(buildDownloadUrl(activeBase, downloadPath));
                }
                for (String b : candidateBases) {
                    String u = buildDownloadUrl(b, downloadPath);
                    if (!dlUrls.contains(u)) dlUrls.add(u);
                }

                String label = remoteVersionName.isEmpty() ? "最新版" : ("v" + remoteVersionName);
                File outFile = ApkFileProvider.getUpdateApkFile(appCtx);
                String actualSha = null;
                for (String dlUrl : dlUrls) {
                    postProgress(cb, "⬇️ 正在下載 " + label + " APK...");
                    actualSha = downloadApkWithSha256(dlUrl, outFile, cb);
                    if (actualSha != null && outFile.exists() && outFile.length() > 100_000) {
                        break;
                    }
                }

                if (actualSha == null || !outFile.exists() || outFile.length() < 100_000) {
                    postComplete(cb, false, "❌ 下載更新檔失敗，請確認大螢幕與主控端連線正常");
                    return;
                }

                if (!remoteSha.isEmpty() && !remoteSha.equalsIgnoreCase(actualSha)) {
                    postComplete(cb, false, "❌ 更新檔 SHA-256 校驗失敗，已取消安裝");
                    return;
                }

                appCtx.getSharedPreferences(PREF_UPDATER, Context.MODE_PRIVATE)
                        .edit().putString(KEY_LAST_SHA, actualSha).apply();

                // 3. 拉起 Android 系統套件安裝程式
                postProgress(cb, "📦 下載完成，正在開啟安裝畫面...");
                boolean launched = launchApkInstaller(context, appCtx, outFile);
                if (launched) {
                    postComplete(cb, true, "✅ 已開啟安裝介面，請點選「更新/安裝」完成升級");
                } else {
                    postComplete(cb, false, "⚠️ 請先允許「安裝未知來源應用程式」權限後再點一次更新");
                }
            } catch (Exception e) {
                Log.e(TAG, "OTA update error", e);
                postComplete(cb, false, "❌ 線上更新失敗: " + e.getMessage());
            } finally {
                updating.set(false);
            }
        }, "Mbcast-OTA-Updater").start();
    }

    private static List<String> collectCandidateBases(AgentConfig cfg, String serverTarget, String extraUrlsArg) {
        Set<String> bases = new LinkedHashSet<>();
        // 1. 優先解析主控端隨指令附帶的 URL 清單 (格式: http://lan:5050/...|https://cloud/...)
        if (extraUrlsArg != null && !extraUrlsArg.trim().isEmpty()) {
            for (String part : extraUrlsArg.split("\\|")) {
                String p = part.trim();
                if (p.startsWith("http://") || p.startsWith("https://")) {
                    try {
                        URL u = new URL(p);
                        String portStr = (u.getPort() > 0) ? (":" + u.getPort()) : "";
                        bases.add(u.getProtocol() + "://" + u.getHost() + portStr);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        addBaseIfValid(bases, NetworkUtils.buildHttpBaseUrl(serverTarget));
        addBaseIfValid(bases, NetworkUtils.buildHttpBaseUrl(cfg.getServerTarget()));
        addBaseIfValid(bases, NetworkUtils.buildHttpBaseUrl(cfg.getLastLanIp()));
        addBaseIfValid(bases, NetworkUtils.buildHttpBaseUrl(cfg.getCloudRelayUrl()));
        return new ArrayList<>(bases);
    }

    private static void addBaseIfValid(Set<String> set, String base) {
        if (base != null && !base.trim().isEmpty()) {
            set.add(base.trim());
        }
    }

    private static String buildDownloadUrl(String base, String dlPath) {
        long cb = System.currentTimeMillis() / 1000L;
        if (dlPath != null && (dlPath.startsWith("http://") || dlPath.startsWith("https://"))) {
            return dlPath + (dlPath.contains("?") ? "&" : "?") + "_cb=" + cb;
        }
        String p = (dlPath == null || dlPath.isEmpty()) ? "/download/tv-apk" : dlPath;
        if (!p.startsWith("/")) p = "/" + p;
        return base + p + "?_cb=" + cb;
    }

    private static int getLocalVersionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return (int) pi.getLongVersionCode();
            }
            //noinspection deprecation
            return pi.versionCode;
        } catch (Exception e) {
            return AgentConfig.AGENT_VERSION_CODE;
        }
    }

    private static JSONObject fetchJson(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            NetworkUtils.applyCompatSsl(conn);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("User-Agent", "Mbcast-AndroidTV-OTA/" + AgentConfig.AGENT_VERSION);
            conn.setRequestProperty("Cache-Control", "no-cache");
            if (conn.getResponseCode() == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                return new JSONObject(sb.toString());
            }
        } catch (Exception e) {
            Log.w(TAG, "fetchJson failed (" + urlStr + "): " + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static String downloadApkWithSha256(String urlStr, File destFile, UpdateCallback cb) {
        HttpURLConnection conn = null;
        File tmpFile = new File(destFile.getParentFile(), destFile.getName() + ".tmp");
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            NetworkUtils.applyCompatSsl(conn);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "Mbcast-AndroidTV-OTA/" + AgentConfig.AGENT_VERSION);

            if (conn.getResponseCode() != 200) {
                return null;
            }
            long total = conn.getContentLengthLong();
            MessageDigest md = MessageDigest.getInstance("SHA-256");

            try (InputStream is = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(tmpFile)) {
                byte[] buf = new byte[16384];
                long readSum = 0;
                int lastPct = -1;
                int n;
                while ((n = is.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    md.update(buf, 0, n);
                    readSum += n;
                    if (total > 0) {
                        int pct = (int) Math.min(100, (readSum * 100L) / total);
                        if (pct >= lastPct + 15) {
                            lastPct = pct;
                            postProgress(cb, "⬇️ 下載新版 APK (" + pct + "%)...");
                        }
                    }
                }
                fos.flush();
            }

            if (destFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                destFile.delete();
            }
            if (!tmpFile.renameTo(destFile)) {
                return null;
            }

            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format(Locale.US, "%02x", b & 0xFF));
            }
            return hex.toString();
        } catch (Exception e) {
            Log.e(TAG, "downloadApkWithSha256 error (" + urlStr + ")", e);
            if (tmpFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
            }
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static boolean launchApkInstaller(Context callerCtx, Context appCtx, File apkFile) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!appCtx.getPackageManager().canRequestPackageInstalls()) {
                    Intent permIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + appCtx.getPackageName()));
                    permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    callerCtx.startActivity(permIntent);
                    return false;
                }
            }

            Uri apkUri = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
                    ? ApkFileProvider.getUpdateApkUri()
                    : Uri.fromFile(apkFile);

            Intent installIntent = new Intent(Intent.ACTION_VIEW);
            installIntent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            installIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);

            // 主動對所有可處理 APK 安裝之系統套件授予 URI 讀取權限 (解決 Android 11~14 權限拒絕問題)
            try {
                List<ResolveInfo> resList = appCtx.getPackageManager()
                        .queryIntentActivities(installIntent, PackageManager.MATCH_DEFAULT_ONLY);
                for (ResolveInfo ri : resList) {
                    if (ri.activityInfo != null && ri.activityInfo.packageName != null) {
                        appCtx.grantUriPermission(ri.activityInfo.packageName, apkUri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    }
                }
            } catch (Exception ignored) {
            }

            callerCtx.startActivity(installIntent);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "launchApkInstaller error", e);
            return false;
        }
    }

    private static void postProgress(UpdateCallback cb, String msg) {
        if (cb == null || msg == null || msg.isEmpty()) return;
        new Handler(Looper.getMainLooper()).post(() -> cb.onProgress(msg));
    }

    private static void postComplete(UpdateCallback cb, boolean launched, String msg) {
        if (cb == null) return;
        new Handler(Looper.getMainLooper()).post(() -> cb.onComplete(launched, msg));
    }
}
