package com.relaybell.mbcast;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * 監聽教室大螢幕開機、解鎖喚醒與 APK 線上更新完成事件，自動拉起常駐服務與全螢幕待命看板
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : "";
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || Intent.ACTION_REBOOT.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || Intent.ACTION_USER_PRESENT.equals(action)) {

            Intent svcIntent = new Intent(context, AgentService.class);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svcIntent);
                } else {
                    context.startService(svcIntent);
                }
            } catch (Exception e) {
                try {
                    context.startService(svcIntent);
                } catch (Exception ignored) {
                }
            }

            // 僅在開機或剛更新完成時嘗試自動開啟主畫面 (已開懸浮權限在 Android 10~14 即可直接彈出)
            if (!Intent.ACTION_USER_PRESENT.equals(action)) {
                try {
                    Intent launchIntent = new Intent(context, MainActivity.class);
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    context.startActivity(launchIntent);
                } catch (Exception ignored) {
                }
            }
        }
    }
}
