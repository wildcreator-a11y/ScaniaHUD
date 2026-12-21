package com.scania.hud;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    public static final String PREFS_NAME = "ScaniaHudPrefs";

    // Ключи всех 14 параметров Scania
    public static final String[] SENSOR_KEYS = {
        "show_ax0", "show_ax1", "show_ax2", "show_ax_sum",
        "show_temp", "show_baro", "show_spd", "show_cc",
        "show_odo", "show_trip", "show_ill_pct",
        "show_brk", "show_pedals", "show_lights"
    };

    public static final String[] SENSOR_NAMES = {
        "Нагрузка: Ось 1 (передняя, т)",
        "Нагрузка: Ось 2 (ведущая, т)",
        "Нагрузка: Ось 3 (подъёмная, т)",
        "Общая масса по осям (брутто, т)",
        "Температура воздуха (°C + гололёд)",
        "Атмосферное давление (кПа)",
        "Скорость движения (км/ч)",
        "Скорость круиз-контроля (км/ч)",
        "Общий пробег / Одометр (км)",
        "Суточный пробег / Trip (км)",
        "Подсветка приборки Scania (%)",
        "Индикатор стояночного тормоза",
        "Индикаторы педалей (тормоз / сцепление)",
        "Светотехника (ДХО / Габариты / Фары / ЗХ)"
    };

    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        // Если приложение запущено автоматически по подключению USB CH340 — сразу стартуем сервис и сворачиваемся
        if ("android.hardware.usb.action.USB_DEVICE_ATTACHED".equals(getIntent().getAction())) {
            if (checkAllPermissions(false)) {
                startHudService();
                finish();
                return;
            }
        }

        buildUi();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF121417);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 24, 32, 32);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("Scania R440 — Настройка виджета HUD");
        title.setTextColor(0xFF4DABF7);
        title.setTextSize(22);
        root.addView(title);

        // Кнопки управления сервисом и разрешениями
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, 20, 0, 20);

        Button btnStart = new Button(this);
        btnStart.setText("▶ Запустить виджет");
        btnStart.setOnClickListener(v -> {
            if (checkAllPermissions(true)) {
                startHudService();
                Toast.makeText(this, "Виджет запущен", Toast.LENGTH_SHORT).show();
            }
        });

        Button btnStop = new Button(this);
        btnStop.setText("⏹ Остановить");
        btnStop.setOnClickListener(v -> {
            stopService(new Intent(this, HudService.class));
            Toast.makeText(this, "Виджет остановлен", Toast.LENGTH_SHORT).show();
        });

        btnRow.addView(btnStart);
        btnRow.addView(btnStop);
        root.addView(btnRow);

        // Выбор стиля отображения (Шкалы Torque vs Карточки)
        addSectionHeader(root, "Стиль отображения датчиков");
        RadioGroup rgStyle = new RadioGroup(this);
        RadioButton rbDial = new RadioButton(this);
        rbDial.setText("Аналоговые шкалы (стиль Torque)");
        rbDial.setTextColor(0xFFE4E6EB);
        rbDial.setId(1);

        RadioButton rbCard = new RadioButton(this);
        rbCard.setText("Компактные цифровые карточки");
        rbCard.setTextColor(0xFFE4E6EB);
        rbCard.setId(2);

        rgStyle.addView(rbDial);
        rgStyle.addView(rbCard);
        int savedStyle = prefs.getInt("widget_style", 1);
        rgStyle.check(savedStyle);
        rgStyle.setOnCheckedChangeListener((g, id) -> {
            prefs.edit().putInt("widget_style", id).apply();
            restartIfRunning();
        });
        root.addView(rgStyle);

        // Ползунок размера виджета
        addSectionHeader(root, "Размер элементов виджета");
        SeekBar sbSize = new SeekBar(this);
        sbSize.setMax(100);
        sbSize.setProgress(prefs.getInt("widget_scale", 50));
        sbSize.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean u) {}
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {
                prefs.edit().putInt("widget_scale", s.getProgress()).apply();
                restartIfRunning();
            }
        });
        root.addView(sbSize);

        // Ползунок прозрачности фона
        addSectionHeader(root, "Прозрачность фона виджета");
        SeekBar sbAlpha = new SeekBar(this);
        sbAlpha.setMax(255);
        sbAlpha.setProgress(prefs.getInt("bg_alpha", 180));
        sbAlpha.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean u) {}
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {
                prefs.edit().putInt("bg_alpha", s.getProgress()).apply();
                restartIfRunning();
            }
        });
        root.addView(sbAlpha);

        // Автояркость экрана от колёсика Scania
        addSectionHeader(root, "Автояркость экрана K2401");
        CheckBox cbAutoBright = new CheckBox(this);
        cbAutoBright.setText("Регулировать яркость экрана по колёсику Scania (18D0FF17)");
        cbAutoBright.setTextColor(0xFF51CF66);
        cbAutoBright.setChecked(prefs.getBoolean("auto_brightness", true));
        cbAutoBright.setOnCheckedChangeListener((b, chk) -> prefs.edit().putBoolean("auto_brightness", chk).apply());
        root.addView(cbAutoBright);

        // Выбор активных датчиков (14 параметров)
        addSectionHeader(root, "Выбор параметров в виджете (перетаскивается пальцем)");
        for (int i = 0; i < SENSOR_KEYS.length; i++) {
            final String key = SENSOR_KEYS[i];
            // По умолчанию включаем оси 1-3, сумму, температуру и давление
            boolean defVal = (i <= 5);
            CheckBox cb = new CheckBox(this);
            cb.setText(SENSOR_NAMES[i]);
            cb.setTextColor(0xFFE4E6EB);
            cb.setChecked(prefs.getBoolean(key, defVal));
            cb.setOnCheckedChangeListener((btn, isChecked) -> {
                prefs.edit().putBoolean(key, isChecked).apply();
                restartIfRunning();
            });
            root.addView(cb);
        }

        setContentView(scroll);
    }

    private void addSectionHeader(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFF74C0FC);
        tv.setTextSize(16);
        tv.setPadding(0, 24, 0, 8);
        parent.addView(tv);
    }

    private boolean checkAllPermissions(boolean requestIfMissing) {
        if (!Settings.canDrawOverlays(this)) {
            if (requestIfMissing) {
                Toast.makeText(this, "Разрешите отображение поверх других окон", Toast.LENGTH_LONG).show();
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            }
            return false;
        }
        if (!Settings.System.canWrite(this)) {
            if (requestIfMissing) {
                Toast.makeText(this, "Разрешите изменение системных настроек (для автояркости)", Toast.LENGTH_LONG).show();
                startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            }
            return false;
        }
        return true;
    }

    private void startHudService() {
        Intent intent = new Intent(this, HudService.class);
        startForegroundService(intent);
    }

    private void restartIfRunning() {
        if (HudService.isRunning) {
            stopService(new Intent(this, HudService.class));
            startHudService();
        }
    }
}
