package com.scania.hud;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.media.AudioManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class HudService extends Service {

    public static boolean isRunning = false;
    private static volatile UsbSerialPort activeUsbPort = null;

    private WindowManager windowManager;
    private SharedPreferences prefs;
    private PowerManager.WakeLock wakeLock;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean usbThreadRunning = false;
    private Thread usbReadThread;

    private LinearLayout[] widgetRoots = new LinearLayout[2];
    private WindowManager.LayoutParams[] wmParams = new WindowManager.LayoutParams[2];
    private TextView[] statusDots = new TextView[2];
    private final List<SensorWidget> allSensorWidgets = new ArrayList<>();

    private float ax0 = 0, ax1 = 0, ax2 = 0, temp = 0, baro = 100;
    private int spd = 0, cc = 0, illPct = 100, brk = 0, rev = 0, lmask = 0, pedB = 0, pedC = 0;
    private long odo = 0, tripTenths = 0;
    private int lastAppliedBrightness = -1;

    private boolean isMutedByReverse = false;
    private int savedMusicVolume = -1;

    private static class SensorWidget {
        String key;
        DialView dialView;
        TextView cardValue;
    }

    public static void sendMediaToEsp(int srcCode, String txtCmd) {
        UsbSerialPort port = activeUsbPort;
        if (port == null) return;
        new Thread(() -> {
            try {
                String s1 = "SRC:" + srcCode + "\n";
                String s2 = txtCmd + "\n";
                port.write(s1.getBytes(StandardCharsets.UTF_8), 200);
                port.write(s2.getBytes(StandardCharsets.UTF_8), 200);
            } catch (Exception ignored) {}
        }).start();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        isRunning = true;
        prefs = getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE);

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScaniaHUD::UsbWakeLock");
            wakeLock.acquire();
        }

        startForegroundNotif();
        createWidgetOverlay(0);
        createWidgetOverlay(1);
        startUsbReader();
    }

    private void startForegroundNotif() {
        String chId = "scania_hud_ch";
        NotificationChannel ch = new NotificationChannel(chId, "Scania HUD Service", NotificationManager.IMPORTANCE_LOW);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.createNotificationChannel(ch);

        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);

        Notification notif = new Notification.Builder(this, chId)
                .setContentTitle("Scania HUD активен")
                .setContentText("Нажмите для настройки виджетов")
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentIntent(pi)
                .build();
        startForeground(101, notif);
    }
    private void createWidgetOverlay(final int idx) {
        String pfx = "w" + idx + "_";
        if (!prefs.getBoolean(pfx + "enabled", idx == 0)) return;

        if (windowManager == null) windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        int style = prefs.getInt(pfx + "style", 1);
        int scale = prefs.getInt(pfx + "scale", 60);
        int alpha = prefs.getInt(pfx + "alpha", 190);
        float factor = 0.75f + (scale / 100.0f) * 0.85f;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        int pad = (int) (8 * factor);
        root.setPadding(pad, pad, pad, pad);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(alpha, 16, 20, 26));
        bg.setCornerRadius(14 * factor);
        bg.setStroke(2, 0xFF00C853);
        root.setBackground(bg);

        TextView dot = new TextView(this);
        dot.setText("●");
        dot.setTextColor(0xFFFF5252);
        dot.setTextSize(12 * factor);
        dot.setPadding(0, 0, (int) (6 * factor), 0);
        root.addView(dot);
        statusDots[idx] = dot;

        for (int i = 0; i < MainActivity.SENSOR_KEYS.length; i++) {
            String key = MainActivity.SENSOR_KEYS[i];
            boolean defSel = (idx == 0) ? (i <= 3) : (i == 4 || i == 5);
            if (!prefs.getBoolean(pfx + key, defSel)) continue;

            SensorWidget sw = new SensorWidget();
            sw.key = key;

            if (style == 1) {
                int dialSize = (int) (110 * factor);
                sw.dialView = new DialView(this, getShortLabel(key), getMinVal(key), getMaxVal(key), factor);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dialSize, dialSize);
                lp.setMargins(3, 0, 3, 0);
                root.addView(sw.dialView, lp);
            } else {
                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding((int) (10 * factor), (int) (3 * factor), (int) (10 * factor), (int) (3 * factor));

                TextView cTitle = new TextView(this);
                cTitle.setText(getShortLabel(key));
                cTitle.setTextColor(0xFFB0BEC5);
                cTitle.setTextSize(11 * factor);

                sw.cardValue = new TextView(this);
                sw.cardValue.setText("--");
                sw.cardValue.setTextColor(Color.WHITE);
                sw.cardValue.setTextSize(18 * factor);
                sw.cardValue.getPaint().setFakeBoldText(true);

                card.addView(cTitle);
                card.addView(sw.cardValue);
                root.addView(card);
            }
            allSensorWidgets.add(sw);
        }

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = prefs.getInt(pfx + "pos_x", 30);
        params.y = prefs.getInt(pfx + "pos_y", idx == 0 ? 30 : 180);

        root.setOnTouchListener(new View.OnTouchListener() {
            private int initX, initY;
            private float touchX, touchY;
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        initX = params.x; initY = params.y;
                        touchX = event.getRawX(); touchY = event.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        params.x = initX + (int) (event.getRawX() - touchX);
                        params.y = initY + (int) (event.getRawY() - touchY);
                        windowManager.updateViewLayout(root, params);
                        return true;
                    case MotionEvent.ACTION_UP:
                        prefs.edit().putInt(pfx + "pos_x", params.x).putInt(pfx + "pos_y", params.y).apply();
                        return true;
                }
                return false;
            }
        });

        widgetRoots[idx] = root;
        wmParams[idx] = params;
        windowManager.addView(root, params);
        refreshWidgetsUi();
    }

    private void startUsbReader() {
        usbThreadRunning = true;
        usbReadThread = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            byte[] buf = new byte[256];
            StringBuilder lineBuf = new StringBuilder();

            while (usbThreadRunning) {
                try {
                    if (activeUsbPort == null) {
                        UsbManager manager = (UsbManager) getSystemService(Context.USB_SERVICE);
                        if (manager != null) {
                            List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager);
                            if (!drivers.isEmpty()) {
                                UsbSerialDriver drv = drivers.get(0);
                                UsbDeviceConnection conn = manager.openDevice(drv.getDevice());
                                if (conn != null) {
                                    UsbSerialPort p = drv.getPorts().get(0);
                                    p.open(conn);
                                    p.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
                                    p.setDTR(true);
                                    p.setRTS(true);
                                    activeUsbPort = p;
                                    setDotsColor(0xFF00E676);
                                }
                            }
                        }
                        if (activeUsbPort == null) {
                            Thread.sleep(1500);
                            continue;
                        }
                    }

                    int len = activeUsbPort.read(buf, 300);
                    if (len > 0) {
                        String chunk = new String(buf, 0, len, StandardCharsets.UTF_8);
                        for (int i = 0; i < chunk.length(); i++) {
                            char c = chunk.charAt(i);
                            if (c == '\n') {
                                String js = lineBuf.toString().trim();
                                lineBuf.setLength(0);
                                if (js.startsWith("{") && js.endsWith("}")) parseScaniaJson(js);
                            } else if (lineBuf.length() < 512) {
                                lineBuf.append(c);
                            } else {
                                lineBuf.setLength(0);
                            }
                        }
                    }
                } catch (Exception e) {
                    closeUsbPort();
                    setDotsColor(0xFFFF5252);
                    try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
                }
            }
        });
        usbReadThread.start();
    }

    private void closeUsbPort() {
        UsbSerialPort p = activeUsbPort;
        activeUsbPort = null;
        if (p != null) {
            try { p.close(); } catch (Exception ignored) {}
        }
    }

    private void setDotsColor(int color) {
        mainHandler.post(() -> {
            for (TextView d : statusDots) {
                if (d != null) d.setTextColor(color);
            }
        });
    }

    private void parseScaniaJson(String jsonStr) {
        try {
            JSONObject obj = new JSONObject(jsonStr);
            spd = obj.optInt("spd", 0);
            cc = obj.optInt("cc", 0);
            temp = (float) obj.optDouble("temp", 0.0);
            baro = (float) obj.optDouble("baro", 100.0);
            ax0 = obj.optInt("ax0", 0) / 1000.0f;
            ax1 = obj.optInt("ax1", 0) / 1000.0f;
            ax2 = obj.optInt("ax2", 0) / 1000.0f;
            odo = obj.optLong("odo", 0);
            tripTenths = obj.optLong("trip", 0);
            illPct = obj.optInt("ill_pct", 100);
            brk = obj.optInt("brk", 0);
            rev = obj.optInt("rev", 0);
            lmask = obj.optInt("lmask", 0);
            pedB = obj.optInt("ped_b", 0);
            pedC = obj.optInt("ped_c", 0);

            mainHandler.post(() -> {
                applyAutoBrightness();
                applyReverseMute();
                refreshWidgetsUi();
            });
        } catch (Exception ignored) {}
    }

    private void applyAutoBrightness() {
        if (!prefs.getBoolean("auto_brightness", true) || !Settings.System.canWrite(this)) return;
        int minB = prefs.getInt("min_bright", 20);
        int maxB = prefs.getInt("max_bright", 255);
        if (maxB < minB) maxB = minB;

        int target = minB + (int) ((illPct / 100.0f) * (maxB - minB));
        if (Math.abs(target - lastAppliedBrightness) >= 3) {
            lastAppliedBrightness = target;
            Settings.System.putInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, target);
        }
    }

    private void applyReverseMute() {
        if (!prefs.getBoolean("mute_on_reverse", true)) return;
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null) return;

        if (rev == 1 && !isMutedByReverse) {
            savedMusicVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
int duckVol = Math.max(1, (int) (maxVol * 0.20f));
if (savedMusicVolume > duckVol) {
am.setStreamVolume(AudioManager.STREAM_MUSIC, duckVol, 0);
}
isMutedByReverse = true;
} else if (rev == 0 && isMutedByReverse) {
if (savedMusicVolume >= 0) {
am.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicVolume, 0);
}
isMutedByReverse = false;
}
}
private void refreshWidgetsUi() {
for (SensorWidget sw : allSensorWidgets) {
float numVal = getNumericVal(sw.key);
String txtVal = getFormattedVal(sw.key);
int accent = getAccentColor(sw.key);
if (sw.dialView != null) sw.dialView.update(numVal, txtVal, accent);
else if (sw.cardValue != null) {
sw.cardValue.setText(txtVal);
sw.cardValue.setTextColor(accent);
}
}
}
private String getShortLabel(String k) {
switch (k) {
case "show_ax0": return "ОСЬ 1";
case "show_ax1": return "ОСЬ 2";
case "show_ax2": return "ОСЬ 3";
case "show_ax_sum": return "МАССА";
case "show_temp": return "ВОЗДУХ";
case "show_baro": return "ДАВЛ.";
case "show_spd": return "СКОР.";
case "show_cc": return "КРУИЗ";
case "show_odo": return "ОДОМЕТР";
case "show_trip": return "TRIP";
case "show_ill_pct": return "ПОДСВ.";
case "show_brk": return "РУЧНИК";
case "show_pedals": return "ПЕДАЛИ";
case "show_lights": return "СВЕТ";
default: return k;
}
}
private float getMinVal(String k) {
if ("show_temp".equals(k)) return -35.0f;
if ("show_baro".equals(k)) return 90.0f;
return 0.0f;
}
private float getMaxVal(String k) {
switch (k) {
case "show_ax0": return 9.0f;
case "show_ax1": return 13.0f;
case "show_ax2": return 9.0f;
case "show_ax_sum": return 26.0f;
case "show_temp": return 45.0f;
case "show_baro": return 108.0f;
case "show_spd":
case "show_cc": return 110.0f;
default: return 100.0f;
}
}
private float getNumericVal(String k) {
switch (k) {
case "show_ax0": return ax0;
case "show_ax1": return ax1;
case "show_ax2": return ax2;
case "show_ax_sum": return ax0 + ax1 + ax2;
case "show_temp": return temp;
case "show_baro": return baro;
case "show_spd": return spd;
case "show_cc": return cc;
case "show_ill_pct": return illPct;
case "show_brk": return brk == 1 ? 100 : 0;
default: return 0;
}
}
private String getFormattedVal(String k) {
switch (k) {
case "show_ax0": return String.format(Locale.US, "%.2f", ax0);
case "show_ax1": return String.format(Locale.US, "%.2f", ax1);
case "show_ax2": return String.format(Locale.US, "%.2f", ax2);
case "show_ax_sum": return String.format(Locale.US, "%.2f", ax0 + ax1 + ax2);
case "show_temp": return String.format(Locale.US, "%+.1f°", temp);
case "show_baro": return String.format(Locale.US, "%.0f", baro);
case "show_spd": return String.valueOf(spd);
case "show_cc": return cc > 0 ? String.valueOf(cc) : "OFF";
case "show_odo": return String.valueOf(odo);
case "show_trip": return String.format(Locale.US, "%.1f", tripTenths / 10.0f);
case "show_ill_pct": return illPct + "%";
case "show_brk": return brk == 1 ? "ВКЛ" : "ОТКЛ";
case "show_pedals": return (pedB == 1 ? "Т " : "") + (pedC == 1 ? "С" : (pedB == 0 ? "-" : ""));
case "show_lights":
StringBuilder sb = new StringBuilder();
if ((lmask & 1) != 0) sb.append("ДХО ");
if ((lmask & 2) != 0) sb.append("ГАБ ");
if ((lmask & 4) != 0) sb.append("БЛ ");
if ((lmask & 8) != 0) sb.append("ДЛ ");
if ((lmask & 16) != 0) sb.append("ЗХ");
return sb.length() > 0 ? sb.toString().trim() : "OFF";
default: return "--";
}
}
private int getAccentColor(String k) {
if ("show_temp".equals(k) && temp >= -3.0f && temp <= 3.0f) return 0xFF3BC9DB;
if ("show_brk".equals(k) && brk == 1) return 0xFFFF5252;
if ("show_ax1".equals(k) && ax1 > 11.5f) return 0xFFFCC419;
return 0xFF00E676; // Фирменный зелёный Scania
}
@Override
public void onDestroy() {
isRunning = false;
usbThreadRunning = false;
closeUsbPort();
if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
for (int i = 0; i < 2; i++) {
if (widgetRoots[i] != null && windowManager != null) {
windowManager.removeView(widgetRoots[i]);
}
}
super.onDestroy();
}
@Override
public IBinder onBind(Intent intent) { return null; }
}
