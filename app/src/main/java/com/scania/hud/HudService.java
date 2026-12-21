package com.scania.hud;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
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
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class HudService extends Service implements SerialInputOutputManager.Listener {

    public static boolean isRunning = false;
    private WindowManager windowManager;
    private LinearLayout overlayRoot;
    private WindowManager.LayoutParams wmParams;
    private SharedPreferences prefs;

    private UsbSerialPort usbPort;
    private SerialInputOutputManager usbIoManager;
    private final StringBuilder rxLineBuf = new StringBuilder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final List<SensorWidget> activeWidgets = new ArrayList<>();
    private TextView statusDot;

    private float ax0 = 0, ax1 = 0, ax2 = 0, temp = 0, baro = 100;
    private int spd = 0, cc = 0, illPct = 100, brk = 0, lmask = 0, pedB = 0, pedC = 0;
    private long odo = 0, tripTenths = 0;
    private int lastAppliedBrightness = -1;

    private static class SensorWidget {
        String key;
        DialView dialView;
        TextView cardTitle;
        TextView cardValue;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        isRunning = true;
        prefs = getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE);
        startForegroundNotif();
        createOverlay();
        connectUsb();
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
                .setContentText("Нажмите для настройки датчиков")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentIntent(pi)
                .build();
        startForeground(101, notif);
    }

    private void createOverlay() {
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        int style = prefs.getInt("widget_style", 1);
        int scale = prefs.getInt("widget_scale", 50);
        int alpha = prefs.getInt("bg_alpha", 180);

        float factor = 0.7f + (scale / 100.0f) * 0.8f;

        overlayRoot = new LinearLayout(this);
        overlayRoot.setOrientation(LinearLayout.HORIZONTAL);
        int pad = (int) (10 * factor);
        overlayRoot.setPadding(pad, pad, pad, pad);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(alpha, 18, 22, 28));
        bg.setCornerRadius(16 * factor);
        bg.setStroke(2, 0xFF3B4252);
        overlayRoot.setBackground(bg);

        statusDot = new TextView(this);
        statusDot.setText("●");
        statusDot.setTextColor(0xFFFF6B6B);
        statusDot.setTextSize(12 * factor);
        statusDot.setPadding(0, 0, (int) (8 * factor), 0);
        overlayRoot.addView(statusDot);

        activeWidgets.clear();
        for (int i = 0; i < MainActivity.SENSOR_KEYS.length; i++) {
            String key = MainActivity.SENSOR_KEYS[i];
            if (!prefs.getBoolean(key, i <= 5)) continue;

            SensorWidget sw = new SensorWidget();
            sw.key = key;

            if (style == 1) {
                int dialSize = (int) (115 * factor);
                sw.dialView = new DialView(this, getShortLabel(key), getMaxVal(key), factor);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dialSize, dialSize);
                lp.setMargins(4, 0, 4, 0);
                overlayRoot.addView(sw.dialView, lp);
            } else {
                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding((int) (10 * factor), (int) (4 * factor), (int) (10 * factor), (int) (4 * factor));

                sw.cardTitle = new TextView(this);
                sw.cardTitle.setText(getShortLabel(key));
                sw.cardTitle.setTextColor(0xFF90959E);
                sw.cardTitle.setTextSize(11 * factor);

                sw.cardValue = new TextView(this);
                sw.cardValue.setText("--");
                sw.cardValue.setTextColor(0xFFFFFFFF);
                sw.cardValue.setTextSize(17 * factor);

                card.addView(sw.cardTitle);
                card.addView(sw.cardValue);
                overlayRoot.addView(card);
            }
            activeWidgets.add(sw);
        }

        wmParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        wmParams.gravity = Gravity.TOP | Gravity.START;
        wmParams.x = prefs.getInt("pos_x", 40);
        wmParams.y = prefs.getInt("pos_y", 40);

        overlayRoot.setOnTouchListener(new View.OnTouchListener() {
            private int initX, initY;
            private float touchX, touchY;
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        initX = wmParams.x;
                        initY = wmParams.y;
                        touchX = event.getRawX();
                        touchY = event.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        wmParams.x = initX + (int) (event.getRawX() - touchX);
                        wmParams.y = initY + (int) (event.getRawY() - touchY);
                        windowManager.updateViewLayout(overlayRoot, wmParams);
                        return true;
                    case MotionEvent.ACTION_UP:
                        prefs.edit().putInt("pos_x", wmParams.x).putInt("pos_y", wmParams.y).apply();
                        return true;
                }
                return false;
            }
        });

        windowManager.addView(overlayRoot, wmParams);
        refreshWidgetsUi();
    }

    private void connectUsb() {
        UsbManager manager = (UsbManager) getSystemService(Context.USB_SERVICE);
        if (manager == null) return;
        List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager);
        if (drivers.isEmpty()) {
            mainHandler.postDelayed(this::connectUsb, 3000);
            return;
        }
        UsbSerialDriver driver = drivers.get(0);
        UsbDeviceConnection connection = manager.openDevice(driver.getDevice());
        if (connection == null) {
            mainHandler.postDelayed(this::connectUsb, 3000);
            return;
        }
        try {
            usbPort = driver.getPorts().get(0);
            usbPort.open(connection);
            usbPort.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            usbPort.setDTR(true);
            usbPort.setRTS(true);
            usbIoManager = new SerialInputOutputManager(usbPort, this);
            usbIoManager.start();
            mainHandler.post(() -> statusDot.setTextColor(0xFF51CF66));
        } catch (Exception e) {
            mainHandler.postDelayed(this::connectUsb, 3000);
        }
    }

    @Override
    public void onNewData(byte[] data) {
        String chunk = new String(data, StandardCharsets.UTF_8);
        for (int i = 0; i < chunk.length(); i++) {
            char c = chunk.charAt(i);
            if (c == '\n') {
                String jsonStr = rxLineBuf.toString().trim();
                rxLineBuf.setLength(0);
                if (jsonStr.startsWith("{") && jsonStr.endsWith("}")) {
                    parseScaniaJson(jsonStr);
                }
            } else if (rxLineBuf.length() < 512) {
                rxLineBuf.append(c);
            } else {
                rxLineBuf.setLength(0);
            }
        }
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
            lmask = obj.optInt("lmask", 0);
            pedB = obj.optInt("ped_b", 0);
            pedC = obj.optInt("ped_c", 0);

            mainHandler.post(() -> {
                statusDot.setTextColor(0xFF51CF66);
                applyAutoBrightness();
                refreshWidgetsUi();
            });
        } catch (Exception ignored) {}
    }

    private void applyAutoBrightness() {
        if (!prefs.getBoolean("auto_brightness", true)) return;
        if (!Settings.System.canWrite(this)) return;

        int targetAndroidBright = 15 + (int) ((illPct / 100.0f) * 240.0f);
        if (Math.abs(targetAndroidBright - lastAppliedBrightness) >= 4) {
            lastAppliedBrightness = targetAndroidBright;
            Settings.System.putInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS,
                    targetAndroidBright);
        }
    }

    private void refreshWidgetsUi() {
        for (SensorWidget sw : activeWidgets) {
            float numVal = getNumericVal(sw.key);
            String txtVal = getFormattedVal(sw.key);
            int accent = getAccentColor(sw.key);

            if (sw.dialView != null) {
                sw.dialView.update(numVal, txtVal, accent);
            } else if (sw.cardValue != null) {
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
            case "show_spd": return "СКОРОСТЬ";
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

    private float getMaxVal(String k) {
        switch (k) {
            case "show_ax0": return 9.0f;
            case "show_ax1": return 13.0f;
            case "show_ax2": return 9.0f;
            case "show_ax_sum": return 26.0f;
            case "show_temp": return 50.0f;
            case "show_baro": return 110.0f;
            case "show_spd":
            case "show_cc": return 120.0f;
            case "show_ill_pct": return 100.0f;
            default: return 100.0f;
        }
    }

    private float getNumericVal(String k) {
        switch (k) {
            case "show_ax0": return ax0;
            case "show_ax1": return ax1;
            case "show_ax2": return ax2;
            case "show_ax_sum": return ax0 + ax1 + ax2;
            case "show_temp": return Math.max(0, temp + 30);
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
            case "show_ax0": return String.format(Locale.US, "%.2f т", ax0);
            case "show_ax1": return String.format(Locale.US, "%.2f т", ax1);
            case "show_ax2": return String.format(Locale.US, "%.2f т", ax2);
            case "show_ax_sum": return String.format(Locale.US, "%.2f т", ax0 + ax1 + ax2);
            case "show_temp": return String.format(Locale.US, "%+.1f°C", temp);
            case "show_baro": return String.format(Locale.US, "%.0f кПа", baro);
            case "show_spd": return spd + " км/ч";
            case "show_cc": return cc > 0 ? (cc + " км/ч") : "ВЫКЛ";
            case "show_odo": return odo + " км";
            case "show_trip": return String.format(Locale.US, "%.1f км", tripTenths / 10.0f);
            case "show_ill_pct": return illPct + "%";
            case "show_brk": return brk == 1 ? "ЗАТЯНУТ" : "СНЯТ";
            case "show_pedals": return (pedB == 1 ? "[ТОРМ] " : "") + (pedC == 1 ? "[СЦЕП]" : (pedB == 0 ? "ОТПУЩ." : ""));
            case "show_lights":
                StringBuilder sb = new StringBuilder();
                if ((lmask & 1) != 0) sb.append("ДХО ");
                if ((lmask & 2) != 0) sb.append("ГАБ ");
                if ((lmask & 4) != 0) sb.append("БЛИЖ ");
                if ((lmask & 8) != 0) sb.append("ДАЛЬН ");
                if ((lmask & 16) != 0) sb.append("ЗХ");
                return sb.length() > 0 ? sb.toString().trim() : "ВЫКЛ";
            default: return "--";
        }
    }

    private int getAccentColor(String k) {
        if ("show_temp".equals(k) && temp >= -3.0f && temp <= 3.0f) return 0xFF3BC9DB;
        if ("show_brk".equals(k) && brk == 1) return 0xFFFF6B6B;
        if ("show_ax1".equals(k) && ax1 > 11.5f) return 0xFFFCC419;
        return 0xFF4DABF7;
    }

    @Override
    public void onRunError(Exception e) {
        mainHandler.post(() -> {
            statusDot.setTextColor(0xFFFF6B6B);
            connectUsb();
        });
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        if (usbIoManager != null) usbIoManager.stop();
        if (usbPort != null) {
            try { usbPort.close(); } catch (Exception ignored) {}
        }
        if (overlayRoot != null && windowManager != null) {
            windowManager.removeView(overlayRoot);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private static class DialView extends View {
        private final String label;
        private final float maxVal;
        private final float scale;
        private float currentVal = 0;
        private String valueText = "--";
        private int accentColor = 0xFF4DABF7;

        private final Paint arcBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arcFgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint lblPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint valPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();

        DialView(Context ctx, String label, float maxVal, float scale) {
            super(ctx);
            this.label = label;
            this.maxVal = maxVal;
            this.scale = scale;

            arcBgPaint.setStyle(Paint.Style.STROKE);
            arcBgPaint.setStrokeWidth(8 * scale);
            arcBgPaint.setColor(0xFF2E3440);
            arcBgPaint.setStrokeCap(Paint.Cap.ROUND);

            arcFgPaint.setStyle(Paint.Style.STROKE);
            arcFgPaint.setStrokeWidth(8 * scale);
            arcFgPaint.setStrokeCap(Paint.Cap.ROUND);

            lblPaint.setColor(0xFF90959E);
            lblPaint.setTextSize(10 * scale * getResources().getDisplayMetrics().density / 2.0f);
            lblPaint.setTextAlign(Paint.Align.CENTER);

            valPaint.setColor(Color.WHITE);
            valPaint.setTextSize(13 * scale * getResources().getDisplayMetrics().density / 2.0f);
            valPaint.setFakeBoldText(true);
            valPaint.setTextAlign(Paint.Align.CENTER);
        }

        void update(float val, String txt, int color) {
            this.currentVal = Math.max(0, Math.min(val, maxVal));
            this.valueText = txt;
            this.accentColor = color;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float pad = 10 * scale;
            oval.set(pad, pad, w - pad, h - pad);

            canvas.drawArc(oval, 135, 270, false, arcBgPaint);
            float sweep = (currentVal / maxVal) * 270.0f;
            arcFgPaint.setColor(accentColor);
            canvas.drawArc(oval, 135, sweep, false, arcFgPaint);

            canvas.drawText(label, w / 2f, h * 0.42f, lblPaint);
            canvas.drawText(valueText, w / 2f, h * 0.65f, valPaint);
        }
    }
}
