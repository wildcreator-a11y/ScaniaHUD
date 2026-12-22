package com.scania.hud;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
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

    public static final String[] SENSOR_KEYS = {
        "show_ax0", "show_ax1", "show_ax2", "show_ax_sum",
        "show_temp", "show_baro", "show_spd", "show_cc",
        "show_odo", "show_trip", "show_ill_pct",
        "show_brk", "show_pedals", "show_lights"
    };

    public static final String[] SENSOR_NAMES = {
        "Ось 1 (передняя, т)", "Ось 2 (ведущая, т)", "Ось 3 (подъёмная, т)", "Общая масса (брутто, т)",
        "Температура воздуха (°C)", "Давление (кПа)", "Скорость (км/ч)", "Круиз-контроль (км/ч)",
        "Одометр (км)", "Суточный пробег (км)", "Подсветка Scania (%)",
        "Стояночный тормоз", "Педали (тормоз / сцепление)", "Светотехника и ЗХ"
    };

    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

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
        scroll.setBackgroundColor(0xFF10141A);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(28, 20, 28, 32);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("SCANIA R440 — Настройки HUD");
        title.setTextColor(0xFF00E676);
        title.setTextSize(21);
        root.addView(title);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, 16, 0, 16);

        Button btnStart = new Button(this);
        btnStart.setText("▶ Запустить");
        btnStart.setOnClickListener(v -> {
            if (checkAllPermissions(true)) {
                startHudService();
                Toast.makeText(this, "Виджеты запущены", Toast.LENGTH_SHORT).show();
            }
        });

        Button btnStop = new Button(this);
        btnStop.setText("⏹ Стоп");
        btnStop.setOnClickListener(v -> {
            stopService(new Intent(this, HudService.class));
            Toast.makeText(this, "Остановлено", Toast.LENGTH_SHORT).show();
        });

        Button btnNotif = new Button(this);
        btnNotif.setText("🎵 Доступ к трекам");
        btnNotif.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));

        btnRow.addView(btnStart);
        btnRow.addView(btnStop);
        btnRow.addView(btnNotif);
        root.addView(btnRow);
        addHeader(root, "Яркость экрана K2401 и звук");

        CheckBox cbAutoBright = new CheckBox(this);
        cbAutoBright.setText("Автояркость от колёсика Scania (18D0FF17)");
        cbAutoBright.setTextColor(0xFFE4E6EB);
        cbAutoBright.setChecked(prefs.getBoolean("auto_brightness", true));
        cbAutoBright.setOnCheckedChangeListener((b, c) -> prefs.edit().putBoolean("auto_brightness", c).apply());
        root.addView(cbAutoBright);

        addSlider(root, "Мин. яркость магнитолы (ночь, 1..150)", "min_bright", 150, 20, false);
        addSlider(root, "Макс. яркость магнитолы (день, 50..255)", "max_bright", 255, 255, false);

        CheckBox cbRevMute = new CheckBox(this);
        cbRevMute.setText("Приглушать музыку при заднем ходе (Reverse)");
        cbRevMute.setTextColor(0xFFE4E6EB);
        cbRevMute.setChecked(prefs.getBoolean("mute_on_reverse", true));
        cbRevMute.setOnCheckedChangeListener((b, c) -> prefs.edit().putBoolean("mute_on_reverse", c).apply());
        root.addView(cbRevMute);

        buildWidgetBlock(root, 0, "Виджет 1 (основной блок)");
        buildWidgetBlock(root, 1, "Виджет 2 (дополнительный блок)");

        setContentView(scroll);
    }

    private void buildWidgetBlock(LinearLayout parent, final int idx, String blockTitle) {
        final String pfx = "w" + idx + "_";
        addHeader(parent, blockTitle);

        CheckBox cbEn = new CheckBox(this);
        cbEn.setText("Включить " + blockTitle);
        cbEn.setTextColor(0xFF00E676);
        cbEn.setChecked(prefs.getBoolean(pfx + "enabled", idx == 0));
        cbEn.setOnCheckedChangeListener((b, c) -> {
            prefs.edit().putBoolean(pfx + "enabled", c).apply();
            restartIfRunning();
        });
        parent.addView(cbEn);

        RadioGroup rg = new RadioGroup(this);
        rg.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton rb1 = new RadioButton(this);
        rb1.setText("Шкалы Scania  "); rb1.setTextColor(0xFFE4E6EB); rb1.setId(1);
        RadioButton rb2 = new RadioButton(this);
        rb2.setText("Карточки"); rb2.setTextColor(0xFFE4E6EB); rb2.setId(2);
        rg.addView(rb1); rg.addView(rb2);
        rg.check(prefs.getInt(pfx + "style", 1));
        rg.setOnCheckedChangeListener((g, id) -> {
            prefs.edit().putInt(pfx + "style", id).apply();
            restartIfRunning();
        });
        parent.addView(rg);

        addSlider(parent, "Размер элементов", pfx + "scale", 100, 60, true);
        addSlider(parent, "Непрозрачность фона", pfx + "alpha", 255, 190, true);

        for (int i = 0; i < SENSOR_KEYS.length; i++) {
            final String key = SENSOR_KEYS[i];
            boolean defSel = (idx == 0) ? (i <= 3) : (i == 4 || i == 5);
            CheckBox cb = new CheckBox(this);
            cb.setText(SENSOR_NAMES[i]);
            cb.setTextColor(0xFFE4E6EB);
            cb.setChecked(prefs.getBoolean(pfx + key, defSel));
            cb.setOnCheckedChangeListener((btn, isChk) -> {
                prefs.edit().putBoolean(pfx + key, isChk).apply();
                restartIfRunning();
            });
            parent.addView(cb);
        }
    }

    private void addSlider(LinearLayout parent, String label, final String prefKey, int max, int def, final boolean restart) {
        TextView tv = new TextView(this);
        int cur = prefs.getInt(prefKey, def);
        tv.setText(label + ": " + cur);
        tv.setTextColor(0xFFB0BEC5);
        tv.setTextSize(13);
        parent.addView(tv);

        SeekBar sb = new SeekBar(this);
        sb.setMax(max);
        sb.setProgress(cur);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean u) { tv.setText(label + ": " + p); }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {
                prefs.edit().putInt(prefKey, s.getProgress()).apply();
                if (restart) restartIfRunning();
            }
        });
        parent.addView(sb);
    }

    private void addHeader(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFF00E676);
        tv.setTextSize(16);
        tv.setPadding(0, 24, 0, 6);
        parent.addView(tv);
    }

    private boolean checkAllPermissions(boolean req) {
        if (!Settings.canDrawOverlays(this)) {
            if (req) startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
            return false;
        }
        if (!Settings.System.canWrite(this)) {
            if (req) startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + getPackageName())));
            return false;
        }
        return true;
    }

    private void startHudService() {
        startForegroundService(new Intent(this, HudService.class));
    }

    private void restartIfRunning() {
        if (HudService.isRunning) {
            stopService(new Intent(this, HudService.class));
            startHudService();
        }
    }
}
