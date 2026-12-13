package com.relaybell.mbcast;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 教室觸控大螢幕三品牌官方 LAN Control 控制模組：
 * - BenQ (RP / RM / RE 系列): TCP 4660 (備援 4000)
 * - ViewSonic ViewBoard (IFP50 / IFP52 / IFP32 系列): TCP 5000
 * - Acer / Altos (商用大屏 / IFP 系列): TCP 4664 / 8000 / 23 / 8088 (ASCII *pow/# + OEM 封包)
 */
public class BenqController {

    private static final String TAG = "MbcastPanelCtrl";

    public static String detectBrand() {
        String info = ((Build.MANUFACTURER != null ? Build.MANUFACTURER : "") + " "
                + (Build.BRAND != null ? Build.BRAND : "") + " "
                + (Build.MODEL != null ? Build.MODEL : "")).toLowerCase(Locale.US);
        if (info.contains("viewsonic") || info.contains("ifp50") || info.contains("ifp52") || info.contains("ifp32") || info.contains("ifp62")) {
            return "viewsonic";
        }
        if (info.contains("acer") || info.contains("altos") || info.contains("aopen")) {
            return "acer";
        }
        if (info.contains("benq") || info.contains("rp65") || info.contains("rp75") || info.contains("rp86")
                || info.contains("rm65") || info.contains("rm75") || info.contains("rm86") || info.contains("re75")) {
            return "benq";
        }
        return "auto";
    }

    public static byte[] buildSetPacket(byte cmdCode, String value3Chars) {
        String v = value3Chars != null ? value3Chars : "000";
        while (v.length() < 3) v = "0" + v;
        if (v.length() > 3) v = v.substring(v.length() - 3);
        byte[] vb = v.getBytes(StandardCharsets.US_ASCII);
        return new byte[]{
                0x38,       // Length = 8 bytes (excluding CR)
                0x30, 0x31, // Display ID "01"
                0x73,       // 's' = Set
                cmdCode,    // 0x21 Power, 0x22 Input Source
                vb[0], vb[1], vb[2],
                0x0D        // CR
        };
    }

    public static boolean powerOn(Context context) {
        wakeScreen(context);
        String brand = detectBrand();
        if ("acer".equals(brand)) {
            if (sendAcerAscii(context, "\r*pow=on#\r")) return true;
        }
        if (sendLocalCommand(context, (byte) 0x21, "001", brand)) return true;
        return sendAcerAscii(context, "\r*pow=on#\r");
    }

    public static boolean powerOff(Context context) {
        String brand = detectBrand();
        if ("acer".equals(brand)) {
            if (sendAcerAscii(context, "\r*pow=off#\r")) return true;
        }
        if (sendLocalCommand(context, (byte) 0x21, "000", brand)) return true;
        return sendAcerAscii(context, "\r*pow=off#\r");
    }

    public static boolean switchSource(Context context, String sourceName) {
        return switchSource(context, sourceName, null);
    }

    public static boolean switchSource(Context context, String sourceName, String brandOverride) {
        if (sourceName == null) return false;
        String brand = (brandOverride != null && !brandOverride.trim().isEmpty())
                ? brandOverride.trim().toLowerCase(Locale.US)
                : detectBrand();

        if ("viewsonic".equals(brand)) {
            String val = mapViewSonicSource(sourceName);
            return val != null && sendLocalCommand(context, (byte) 0x22, val, "viewsonic");
        } else if ("benq".equals(brand)) {
            String val = mapBenqSource(sourceName);
            return val != null && sendLocalCommand(context, (byte) 0x22, val, "benq");
        } else if ("acer".equals(brand)) {
            String asciiCmd = mapAcerAsciiSource(sourceName);
            if (asciiCmd != null && sendAcerAscii(context, asciiCmd)) return true;
            String bVal = mapBenqSource(sourceName);
            return bVal != null && sendLocalCommand(context, (byte) 0x22, bVal, "acer");
        } else {
            // 自動模式：依序嘗試 BenQ (4660/4000)、ViewSonic (5000)、Acer (4664/8000/23)
            String bVal = mapBenqSource(sourceName);
            if (bVal != null && sendLocalCommand(context, (byte) 0x22, bVal, "benq")) {
                return true;
            }
            String vVal = mapViewSonicSource(sourceName);
            if (vVal != null && sendLocalCommand(context, (byte) 0x22, vVal, "viewsonic")) {
                return true;
            }
            String aCmd = mapAcerAsciiSource(sourceName);
            return aCmd != null && sendAcerAscii(context, aCmd);
        }
    }

    private static String mapBenqSource(String sourceName) {
        String s = sourceName.trim().toLowerCase(Locale.US);
        switch (s) {
            case "vga": return "000";
            case "hdmi":
            case "hdmi1":
            case "hdmi_1": return "001";
            case "hdmi2":
            case "hdmi_2": return "002";
            case "hdmi3":
            case "hdmi_3": return "015";
            case "typec":
            case "type-c":
            case "usbc":
            case "usb-c": return "033";
            case "android":
            case "os":
            case "home": return "065";
            case "ops":
            case "pc":
            case "slot_pc": return "066";
            default:
                return s.matches("^[0-9A-Za-z]{1,3}$") ? s : null;
        }
    }

    private static String mapViewSonicSource(String sourceName) {
        String s = sourceName.trim().toLowerCase(Locale.US);
        switch (s) {
            case "vga": return "000";
            case "hdmi":
            case "hdmi1":
            case "hdmi_1": return "004";
            case "hdmi2":
            case "hdmi_2": return "014";
            case "hdmi3":
            case "hdmi_3": return "024";
            case "typec":
            case "type-c":
            case "usbc":
            case "usb-c": return "007";
            case "android":
            case "os":
            case "home": return "00A";
            case "ops":
            case "pc":
            case "slot_pc": return "006";
            default:
                return s.matches("^[0-9A-Za-z]{1,3}$") ? s : null;
        }
    }

    private static String mapAcerAsciiSource(String sourceName) {
        String s = sourceName.trim().toLowerCase(Locale.US);
        switch (s) {
            case "vga": return "\r*sour=rgb#\r";
            case "hdmi":
            case "hdmi1":
            case "hdmi_1": return "\r*sour=hdmi#\r";
            case "hdmi2":
            case "hdmi_2": return "\r*sour=hdmi2#\r";
            case "hdmi3":
            case "hdmi_3": return "\r*sour=hdmi3#\r";
            case "typec":
            case "type-c":
            case "usbc":
            case "usb-c": return "\r*sour=typec#\r";
            case "android":
            case "os":
            case "home": return "\r*sour=android#\r";
            case "ops":
            case "pc":
            case "slot_pc": return "\r*sour=ops#\r";
            default:
                return null;
        }
    }

    private static boolean sendAcerAscii(Context context, String asciiCmd) {
        if (asciiCmd == null || asciiCmd.isEmpty()) return false;
        String localIp = NetworkUtils.getLocalIpAddress(context);
        byte[] pkt = asciiCmd.getBytes(StandardCharsets.US_ASCII);
        String[] hosts = (localIp != null && !localIp.isEmpty() && !"127.0.0.1".equals(localIp))
                ? new String[]{"127.0.0.1", localIp}
                : new String[]{"127.0.0.1"};
        int[] ports = new int[]{4664, 8000, 23, 8088};
        for (String h : hosts) {
            for (int p : ports) {
                if (sendTcpPacket(h, p, pkt)) {
                    Log.i(TAG, "Acer LAN cmd OK -> " + h + ":" + p + " " + asciiCmd.trim());
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean sendLocalCommand(Context context, byte cmdCode, String value3Chars, String brandHint) {
        AgentConfig cfg = new AgentConfig(context);
        int cfgPort = cfg.getBenqLanPort();
        String localIp = NetworkUtils.getLocalIpAddress(context);

        byte[] pkt = buildSetPacket(cmdCode, value3Chars);
        String[] hosts = (localIp != null && !localIp.isEmpty() && !"127.0.0.1".equals(localIp))
                ? new String[]{"127.0.0.1", localIp}
                : new String[]{"127.0.0.1"};

        int[] ports;
        if ("viewsonic".equalsIgnoreCase(brandHint)) {
            ports = new int[]{5000, cfgPort};
        } else if ("acer".equalsIgnoreCase(brandHint)) {
            ports = new int[]{4664, 8088, 4660};
        } else if ("benq".equalsIgnoreCase(brandHint)) {
            ports = new int[]{cfgPort, 4660, 4000};
        } else {
            ports = new int[]{cfgPort, 4660, 5000, 4664, 4000};
        }

        for (String h : hosts) {
            for (int p : ports) {
                if (sendTcpPacket(h, p, pkt)) {
                    Log.i(TAG, "Panel LAN cmd OK -> " + h + ":" + p + " cmd=0x" + Integer.toHexString(cmdCode) + " val=" + value3Chars);
                    return true;
                }
            }
        }
        Log.w(TAG, "Panel LAN cmd unreachable (check BenQ/ViewSonic/Acer Settings -> Network -> LAN Control)");
        return false;
    }

    private static boolean sendTcpPacket(String host, int port, byte[] packet) {
        try (Socket sock = new Socket()) {
            sock.connect(new InetSocketAddress(host, port), 1000);
            sock.setSoTimeout(1000);
            OutputStream os = sock.getOutputStream();
            os.write(packet);
            os.flush();
            try {
                InputStream is = sock.getInputStream();
                byte[] resp = new byte[16];
                int n = is.read(resp);
                if (n > 0) {
                    Log.d(TAG, "Panel reply: " + new String(resp, 0, n, StandardCharsets.US_ASCII).trim());
                }
            } catch (Exception ignored) {
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    public static void wakeScreen(Context context) {
        try {
            PowerManager pm = (PowerManager) context.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "MbcastTV::ScreenWake");
                wl.acquire(5000L);
            }
        } catch (Exception ignored) {
        }
    }
}
