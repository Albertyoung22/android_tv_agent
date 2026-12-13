package com.relaybell.mbcast;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Locale;

/**
 * 系統層級懸浮視窗管理器 (SYSTEM_ALERT_WINDOW / TYPE_APPLICATION_OVERLAY)
 * 可在 BenQ 電子白板、簡報、瀏覽器、桌面等任何其他 App 最上層直接顯示：
 * 1. 橫幅跑馬燈 (不搶焦點，老師可繼續書寫白板)
 * 2. 校園重要通知彈窗 (附倒數與關閉鈕)
 * 3. AI 智慧卡片 (右下角浮動)
 * 4. 定時自動關機倒數提醒 (可現場按「取消關機」)
 */
public class OverlayManager {

    private final Context appCtx;
    private final WindowManager wm;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private View marqueeView;
    private ObjectAnimator marqueeAnimator;
    private Runnable marqueeDismissTask;

    private View popupView;
    private Runnable popupCountdownTask;

    private View smartCardView;
    private Runnable smartCardDismissTask;

    private View shutdownWarnView;
    private Runnable shutdownCountdownTask;

    public OverlayManager(Context context) {
        this.appCtx = context.getApplicationContext();
        this.wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
    }

    public static boolean canDrawOverlays(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Settings.canDrawOverlays(context);
        }
        return true;
    }

    private int getOverlayType() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        }
        //noinspection deprecation
        return WindowManager.LayoutParams.TYPE_PHONE;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, appCtx.getResources().getDisplayMetrics()));
    }

    // ==================== 1. 跨 App 系統懸浮跑馬燈 (ObjectAnimator 強制流暢滾動) ====================
    public boolean showMarquee(String payload, Runnable onFallbackToActivity) {
        if (!canDrawOverlays(appCtx) || wm == null) return false;
        mainHandler.post(() -> {
            if (!showMarqueeOnUi(payload) && onFallbackToActivity != null) {
                onFallbackToActivity.run();
            }
        });
        return true;
    }

    private boolean showMarqueeOnUi(String payload) {
        removeMarquee();

        String text = payload;
        String tagTitle = "📢 全校即時廣播";
        String bgColor = "#E6181825";
        String fgColor = "#FEF08A";
        String position = "top";
        int duration = 20;
        int fontSize = 28;
        boolean playSound = true;

        try {
            if (payload != null && payload.trim().startsWith("{")) {
                JSONObject obj = new JSONObject(payload);
                text = obj.optString("text", "全校即時廣播通知").trim();
                tagTitle = obj.optString("title", tagTitle);
                bgColor = obj.optString("bg_color", obj.optString("bg", bgColor));
                fgColor = obj.optString("fg_color", obj.optString("fg", fgColor));
                position = obj.optString("position", "top").toLowerCase(Locale.US);
                duration = obj.optInt("duration", 20);
                fontSize = Math.max(22, obj.optInt("font_size", 24) + 6);
                playSound = obj.optBoolean("sound", true);
            }
        } catch (Exception ignored) {
        }

        if (text == null || text.trim().isEmpty()) return true;

        boolean urgent = text.contains("緊急") || text.contains("警報") || text.contains("火災")
                || text.contains("地震") || text.contains("避難") || text.contains("疏散") || text.contains("演練");
        if (urgent && ("#E6181825".equalsIgnoreCase(bgColor) || "#181825".equalsIgnoreCase(bgColor))) {
            bgColor = "#EE991B1B";
            tagTitle = "🚨 緊急廣播";
        }
        if (playSound) playBeep();

        LinearLayout bar = new LinearLayout(appCtx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(20), dp(12), dp(20), dp(12));
        try {
            bar.setBackgroundColor(Color.parseColor(bgColor));
        } catch (Exception e) {
            bar.setBackgroundColor(Color.parseColor("#E6181825"));
        }

        TextView tvTag = new TextView(appCtx);
        tvTag.setText(tagTitle);
        tvTag.setTextColor(Color.WHITE);
        tvTag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        tvTag.setTypeface(null, Typeface.BOLD);
        tvTag.setBackgroundColor(Color.parseColor("#DC2626"));
        tvTag.setPadding(dp(12), dp(4), dp(12), dp(4));
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tagLp.rightMargin = dp(16);
        bar.addView(tvTag, tagLp);

        FrameLayout clipContainer = new FrameLayout(appCtx);
        clipContainer.setClipChildren(true);
        clipContainer.setClipToPadding(true);
        LinearLayout.LayoutParams clipLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(clipContainer, clipLp);

        TextView tvText = new TextView(appCtx);
        tvText.setText(text);
        try {
            tvText.setTextColor(Color.parseColor(fgColor));
        } catch (Exception e) {
            tvText.setTextColor(Color.parseColor("#FEF08A"));
        }
        tvText.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize);
        tvText.setTypeface(null, Typeface.BOLD);
        tvText.setSingleLine(true);
        tvText.setMaxLines(1);
        clipContainer.addView(tvText, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                getOverlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = "bottom".equals(position) ? Gravity.BOTTOM : Gravity.TOP;

        try {
            wm.addView(bar, params);
            marqueeView = bar;

            // 使用 ObjectAnimator 強制由右向左平滑滾動 (完全不受文字短或無焦點限制)
            final String finalText = text;
            clipContainer.post(() -> {
                if (marqueeView != bar) return;
                float containerW = clipContainer.getWidth();
                if (containerW <= 0) containerW = appCtx.getResources().getDisplayMetrics().widthPixels;
                float textW = tvText.getPaint().measureText(finalText) + dp(40);
                float totalDist = containerW + textW;
                long animDurationMs = Math.max(4000L, Math.round((totalDist / dp(150)) * 1000f));

                marqueeAnimator = ObjectAnimator.ofFloat(tvText, "translationX", containerW, -textW);
                marqueeAnimator.setDuration(animDurationMs);
                marqueeAnimator.setInterpolator(new LinearInterpolator());
                marqueeAnimator.setRepeatCount(ValueAnimator.INFINITE);
                marqueeAnimator.setRepeatMode(ValueAnimator.RESTART);
                marqueeAnimator.start();
            });

            if (duration > 0) {
                marqueeDismissTask = this::removeMarquee;
                mainHandler.postDelayed(marqueeDismissTask, duration * 1000L);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public void removeMarquee() {
        if (marqueeAnimator != null) {
            try {
                marqueeAnimator.cancel();
            } catch (Exception ignored) {
            }
            marqueeAnimator = null;
        }
        if (marqueeDismissTask != null) {
            mainHandler.removeCallbacks(marqueeDismissTask);
            marqueeDismissTask = null;
        }
        if (marqueeView != null && wm != null) {
            try {
                wm.removeView(marqueeView);
            } catch (Exception ignored) {
            }
            marqueeView = null;
        }
    }

    // ==================== 2. 跨 App 系統懸浮重要通知彈窗 ====================
    public boolean showSystemPopup(String payload) {
        if (!canDrawOverlays(appCtx) || wm == null) return false;
        mainHandler.post(() -> showPopupOnUi(payload));
        return true;
    }

    private void showPopupOnUi(String payload) {
        removePopup();

        String title = "📢【校園即時通知】";
        String msg = payload != null ? payload : "請全體同學注意！";
        int sec = 30;
        try {
            if (payload != null && payload.trim().startsWith("{")) {
                JSONObject obj = new JSONObject(payload);
                title = obj.optString("title", title);
                msg = obj.optString("message", obj.optString("text", "請全體同學注意！"));
                sec = obj.optInt("timeout_sec", obj.optInt("timeout", 30));
            }
        } catch (Exception ignored) {
        }
        playBeep();

        LinearLayout card = new LinearLayout(appCtx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(Color.parseColor("#F20F172A"));
        card.setPadding(dp(32), dp(28), dp(32), dp(24));

        TextView tvTitle = new TextView(appCtx);
        tvTitle.setText(title);
        tvTitle.setTextColor(Color.parseColor("#38BDF8"));
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        tvTitle.setTypeface(null, Typeface.BOLD);
        card.addView(tvTitle);

        View divider = new View(appCtx);
        divider.setBackgroundColor(Color.parseColor("#334155"));
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(2));
        divLp.topMargin = dp(12);
        divLp.bottomMargin = dp(18);
        card.addView(divider, divLp);

        TextView tvBody = new TextView(appCtx);
        tvBody.setText(msg);
        tvBody.setTextColor(Color.parseColor("#F8FAFC"));
        tvBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        tvBody.setLineSpacing(0f, 1.25f);
        card.addView(tvBody);

        LinearLayout footer = new LinearLayout(appCtx);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fLp.topMargin = dp(24);

        TextView tvCount = new TextView(appCtx);
        tvCount.setTextColor(Color.parseColor("#94A3B8"));
        tvCount.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        footer.addView(tvCount, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button btnClose = new Button(appCtx);
        btnClose.setText("知道了");
        btnClose.setTextColor(Color.WHITE);
        btnClose.setBackgroundColor(Color.parseColor("#2563EB"));
        btnClose.setPadding(dp(24), dp(8), dp(24), dp(8));
        btnClose.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        btnClose.setOnClickListener(v -> removePopup());
        footer.addView(btnClose);
        card.addView(footer, fLp);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                dp(660),
                WindowManager.LayoutParams.WRAP_CONTENT,
                getOverlayType(),
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.CENTER;

        try {
            wm.addView(card, params);
            popupView = card;
            final int[] remain = new int[]{Math.max(5, sec)};
            popupCountdownTask = new Runnable() {
                @Override
                public void run() {
                    if (popupView == null) return;
                    if (remain[0] <= 0) {
                        removePopup();
                        return;
                    }
                    tvCount.setText("將於 " + remain[0] + " 秒後自動關閉");
                    remain[0]--;
                    mainHandler.postDelayed(this, 1000);
                }
            };
            mainHandler.post(popupCountdownTask);
        } catch (Exception ignored) {
        }
    }

    public void removePopup() {
        if (popupCountdownTask != null) {
            mainHandler.removeCallbacks(popupCountdownTask);
            popupCountdownTask = null;
        }
        if (popupView != null && wm != null) {
            try {
                wm.removeView(popupView);
            } catch (Exception ignored) {
            }
            popupView = null;
        }
    }

    // ==================== 3. 跨 App 右下角 AI 智慧卡片 ====================
    public boolean showSmartCard(String payload) {
        if (!canDrawOverlays(appCtx) || wm == null) return false;
        mainHandler.post(() -> showSmartCardOnUi(payload));
        return true;
    }

    private void showSmartCardOnUi(String payload) {
        removeSmartCard();
        String title = "✨ 校園 AI 精選";
        String content = payload != null ? payload : "";
        int sec = 12;
        try {
            if (payload != null && payload.trim().startsWith("{")) {
                JSONObject obj = new JSONObject(payload);
                title = "✨ " + obj.optString("title", "校園 AI 精選");
                content = obj.optString("content", "");
                sec = obj.optInt("display_sec", 12);
            }
        } catch (Exception ignored) {
        }

        LinearLayout card = new LinearLayout(appCtx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(Color.parseColor("#EE1E1E2E"));
        card.setPadding(dp(20), dp(18), dp(20), dp(18));

        TextView tvT = new TextView(appCtx);
        tvT.setText(title);
        tvT.setTextColor(Color.parseColor("#F5E0DC"));
        tvT.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        tvT.setTypeface(null, Typeface.BOLD);
        card.addView(tvT);

        TextView tvC = new TextView(appCtx);
        tvC.setText(content);
        tvC.setTextColor(Color.parseColor("#CDD6F4"));
        tvC.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = dp(8);
        card.addView(tvC, cLp);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                dp(420),
                WindowManager.LayoutParams.WRAP_CONTENT,
                getOverlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.BOTTOM | Gravity.END;
        params.x = dp(24);
        params.y = dp(24);

        try {
            wm.addView(card, params);
            smartCardView = card;
            smartCardDismissTask = this::removeSmartCard;
            mainHandler.postDelayed(smartCardDismissTask, Math.max(3, sec) * 1000L);
        } catch (Exception ignored) {
        }
    }

    public void removeSmartCard() {
        if (smartCardDismissTask != null) {
            mainHandler.removeCallbacks(smartCardDismissTask);
            smartCardDismissTask = null;
        }
        if (smartCardView != null && wm != null) {
            try {
                wm.removeView(smartCardView);
            } catch (Exception ignored) {
            }
            smartCardView = null;
        }
    }

    // ==================== 4. BenQ 定時自動關機倒數提醒 (可取消) ====================
    public void showShutdownCountdown(int seconds, Runnable onConfirmShutdown) {
        if (!canDrawOverlays(appCtx) || wm == null) {
            // 無懸浮權限時直接延後執行
            mainHandler.postDelayed(onConfirmShutdown, Math.max(1, seconds) * 1000L);
            return;
        }
        mainHandler.post(() -> {
            removeShutdownWarning();
            playBeep();

            LinearLayout box = new LinearLayout(appCtx);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackgroundColor(Color.parseColor("#F27F1D1D"));
            box.setPadding(dp(32), dp(26), dp(32), dp(24));

            TextView tvT = new TextView(appCtx);
            tvT.setText("⏰ BenQ 大螢幕定時自動關機提醒");
            tvT.setTextColor(Color.WHITE);
            tvT.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
            tvT.setTypeface(null, Typeface.BOLD);
            box.addView(tvT);

            TextView tvMsg = new TextView(appCtx);
            tvMsg.setTextColor(Color.parseColor("#FEF08A"));
            tvMsg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
            LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            mLp.topMargin = dp(14);
            mLp.bottomMargin = dp(22);
            box.addView(tvMsg, mLp);

            Button btnCancel = new Button(appCtx);
            btnCancel.setText("✋ 取消本次自動關機");
            btnCancel.setTextColor(Color.WHITE);
            btnCancel.setBackgroundColor(Color.parseColor("#2563EB"));
            btnCancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
            btnCancel.setPadding(dp(24), dp(12), dp(24), dp(12));
            btnCancel.setOnClickListener(v -> removeShutdownWarning());
            box.addView(btnCancel);

            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    dp(580),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    getOverlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.CENTER;

            try {
                wm.addView(box, params);
                shutdownWarnView = box;
                final int[] remain = new int[]{Math.max(5, seconds)};
                shutdownCountdownTask = new Runnable() {
                    @Override
                    public void run() {
                        if (shutdownWarnView == null) return;
                        if (remain[0] <= 0) {
                            removeShutdownWarning();
                            new Thread(onConfirmShutdown).start();
                            return;
                        }
                        tvMsg.setText("大螢幕將於 " + remain[0] + " 秒後自動關機節電，若仍在使用請點擊取消。");
                        remain[0]--;
                        mainHandler.postDelayed(this, 1000);
                    }
                };
                mainHandler.post(shutdownCountdownTask);
            } catch (Exception e) {
                new Thread(onConfirmShutdown).start();
            }
        });
    }

    public void removeShutdownWarning() {
        if (shutdownCountdownTask != null) {
            mainHandler.removeCallbacks(shutdownCountdownTask);
            shutdownCountdownTask = null;
        }
        if (shutdownWarnView != null && wm != null) {
            try {
                wm.removeView(shutdownWarnView);
            } catch (Exception ignored) {
            }
            shutdownWarnView = null;
        }
    }

    public void removeAll() {
        mainHandler.post(() -> {
            removeMarquee();
            removePopup();
            removeSmartCard();
            removeShutdownWarning();
        });
    }

    private void playBeep() {
        new Thread(() -> {
            ToneGenerator tg = null;
            try {
                tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90);
                tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 320);
                Thread.sleep(360);
            } catch (Exception ignored) {
            } finally {
                if (tg != null) tg.release();
            }
        }).start();
    }
}

