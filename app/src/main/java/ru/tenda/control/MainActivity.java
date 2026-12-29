package ru.tenda.control;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.StyleSpan;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public final class MainActivity extends Activity {
    private static final int RED = Color.rgb(203, 51, 59), GREEN = Color.rgb(36, 143, 88);
    private static final int ORANGE = Color.rgb(232, 81, 27);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private SharedPreferences prefs;
    private Button toggle, settings;
    private TextView status, logs, binaryLabel;
    private ProgressBar progress;
    private ScrollView logScroll;
    private AlertDialog dialog;
    private boolean busy, checking, importing, active, available, online, starting, startedHere;
    private volatile boolean destroyed;
    private String connectionStatus = "Проверяем Wi-Fi и роутер…";
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!active || destroyed) return;
            check();
            ui.postDelayed(this, 8000);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        buildScreen();
        try {
            File bundled = new File(getFilesDir(), "bundled.bin");
            if (!bundled.isFile()) {
                try (InputStream in = getAssets().open("youtubeUnblock")) { copy(in, bundled); }
            }
        } catch (IOException e) { log("Не удалось подготовить встроенный бинарь: " + e.getMessage()); }
        log("Готово. Подключитесь к Wi-Fi Tenda.");
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private TextView text(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value); view.setTextSize(size); view.setTextColor(Color.rgb(38, 38, 38));
        return view;
    }
    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private GradientDrawable rounded(int color, int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color); shape.setCornerRadius(dp(radius));
        if (stroke != 0) shape.setStroke(dp(1), stroke);
        return shape;
    }

    private void buildScreen() {
        LinearLayout root = column();
        root.setBackgroundResource(R.drawable.background);
        root.setPadding(dp(20), dp(12), dp(20), dp(16));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(dp(20) + insets.getSystemWindowInsetLeft(), dp(12) + insets.getSystemWindowInsetTop(),
                    dp(20) + insets.getSystemWindowInsetRight(), dp(16) + insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout brand = new LinearLayout(this);
        brand.setGravity(Gravity.CENTER_VERTICAL); brand.setContentDescription("Tenda VPN");
        ImageView logo = new ImageView(this); logo.setImageResource(R.drawable.brand);
        brand.addView(logo, new LinearLayout.LayoutParams(dp(108), dp(28)));
        TextView vpn = text("VPN", 11); vpn.setTextColor(ORANGE);
        vpn.setTypeface(null, Typeface.BOLD); vpn.setLetterSpacing(.08f);
        vpn.setPadding(dp(9), dp(5), dp(9), dp(5));
        vpn.setBackground(rounded(0x14E8511B, 8, 0));
        LinearLayout.LayoutParams badge = new LinearLayout.LayoutParams(-2, -2); badge.leftMargin = dp(10);
        brand.addView(vpn, badge);
        header.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        settings = new Button(this); settings.setText("Настройки"); settings.setAllCaps(false); settings.setTextSize(12);
        settings.setTextColor(ORANGE); settings.setMinWidth(0); settings.setMinHeight(0);
        settings.setPadding(dp(12), 0, dp(12), 0);
        settings.setStateListAnimator(null);
        settings.setBackground(new RippleDrawable(ColorStateList.valueOf(0x20E8511B),
                rounded(0xEEFFFFFF, 12, 0xFFEBDDD3), null));
        settings.setOnClickListener(v -> showSettings());
        header.addView(settings, new LinearLayout.LayoutParams(dp(102), dp(42)));
        root.addView(header, new LinearLayout.LayoutParams(-1, dp(48)));

        LinearLayout network = column(); network.setPadding(dp(16), dp(13), dp(16), dp(13));
        network.setBackground(rounded(0xEDFFFFFF, 16, 0xFFF0E6DF));
        TextView networkTitle = text("ПОДКЛЮЧЕНИЕ", 10);
        networkTitle.setTextColor(0xFFA48A79); networkTitle.setLetterSpacing(.14f);
        networkTitle.setTypeface(null, Typeface.BOLD);
        network.addView(networkTitle);
        status = text(connectionStatus, 14);
        status.setMinHeight(dp(45)); status.setTextColor(0xFF42484C);
        status.setPadding(0, dp(7), 0, 0);
        network.addView(status);
        LinearLayout.LayoutParams card = new LinearLayout.LayoutParams(-1, -2); card.topMargin = dp(18);
        root.addView(network, card);

        LinearLayout center = column(); center.setGravity(Gravity.CENTER);
        FrameLayout ring = new FrameLayout(this);
        GradientDrawable halo = new GradientDrawable(); halo.setShape(GradientDrawable.OVAL);
        halo.setColor(0xBBFFFFFF); halo.setStroke(dp(1), 0xFFEAE3DC); ring.setBackground(halo);
        toggle = new Button(this);
        toggle.setTextColor(Color.WHITE); toggle.setTextSize(15); toggle.setAllCaps(false);
        toggle.setTypeface(null, Typeface.NORMAL); toggle.setStateListAnimator(null); toggle.setElevation(dp(6));
        toggle.setOnClickListener(v -> operate());
        ring.addView(toggle, new FrameLayout.LayoutParams(dp(232), dp(232), Gravity.CENTER));
        center.addView(ring, new LinearLayout.LayoutParams(dp(264), dp(264)));
        progress = new ProgressBar(this);
        progress.setVisibility(View.INVISIBLE);
        LinearLayout.LayoutParams spinner = new LinearLayout.LayoutParams(dp(32), dp(32));
        spinner.topMargin = dp(16);
        center.addView(progress, spinner);
        root.addView(center, new LinearLayout.LayoutParams(-1, 0, 1));

        TextView logTitle = text("Логи", 12); logTitle.setTypeface(null, Typeface.BOLD);
        logTitle.setTextColor(0xFF8C8179); logTitle.setPadding(dp(2), 0, 0, dp(8));
        root.addView(logTitle);
        logScroll = new ScrollView(this);
        logScroll.setBackground(rounded(0xFF272B2D, 16, 0)); logScroll.setClipToOutline(true);
        logs = text("", 11); logs.setTypeface(Typeface.MONOSPACE); logs.setTextColor(0xFFE5E4E1);
        logs.setPadding(dp(13), dp(11), dp(13), dp(11));
        logs.setTextIsSelectable(true);
        logScroll.addView(logs);
        root.addView(logScroll, new LinearLayout.LayoutParams(-1, dp(136)));
        setContentView(root);
        render();
    }

    private void render() {
        status.setText(connectionStatus);
        boolean enabled = available && online && !busy;
        GradientDrawable shape = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                enabled ? new int[]{0xFF35A56F, GREEN} : new int[]{0xFFE75C4B, RED});
        shape.setShape(GradientDrawable.OVAL);
        toggle.setBackground(shape);
        String label = busy ? (starting ? "ВКЛЮЧЕНИЕ…" : "ОТКЛЮЧЕНИЕ…")
                : (available && online ? (startedHere ? "ЗАПУЩЕНО" : "ВКЛЮЧЕНО") + "\n\nВыключить"
                : "ВЫКЛЮЧЕНО\n\nВключить");
        SpannableString caption = new SpannableString(label);
        int firstLine = label.indexOf('\n'); if (firstLine < 0) firstLine = label.length();
        caption.setSpan(new AbsoluteSizeSpan(21, true), 0, firstLine, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        caption.setSpan(new StyleSpan(Typeface.BOLD), 0, firstLine, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        toggle.setText(caption);
        toggle.setEnabled(available && !busy && !importing);
        toggle.setAlpha(toggle.isEnabled() || busy ? 1f : .45f);
        settings.setEnabled(!busy && !importing);
        progress.setVisibility(busy || importing ? View.VISIBLE : View.INVISIBLE);
    }

    private void log(String line) {
        ui.post(() -> {
            if (destroyed) return;
            String value = logs.getText() + (logs.length() == 0 ? "" : "\n") + line;
            if (value.length() > 20000) value = value.substring(value.length() - 16000);
            logs.setText(value);
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void check() {
        if (checking || busy || importing) return;
        checking = true; render();
        worker.execute(() -> {
            long began = android.os.SystemClock.elapsedRealtime();
            boolean ok = false, reachable = false;
            String message;
            try {
                Router.Status result = Router.status(this);
                Router.Wifi wifi = result.wifi;
                ok = true; reachable = result.online;
                message = "Tenda " + wifi.gateway + " · Телефон " + wifi.local + "\n"
                        + (reachable ? "YouTube доступен" : "YouTube недоступен");
            } catch (Exception e) { message = e.getMessage(); }
            android.util.Log.i("Tenda", "Проверка состояния: "
                    + (android.os.SystemClock.elapsedRealtime() - began) + " мс; " + message);
            final boolean resultOk = ok, resultOnline = reachable;
            final String resultMessage = message;
            ui.post(() -> {
                if (destroyed) return;
                checking = false;
                if (!busy) {
                    available = resultOk; online = resultOnline; connectionStatus = resultMessage;
                    if (!resultOnline || !resultOk) startedHere = false;
                }
                render();
            });
        });
    }

    private void operate() {
        if (busy || importing || !available) return;
        if (!prefs.contains("password")) { showSettings(); return; }
        busy = true; starting = !online;
        final boolean start = starting;
        render();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
        PowerManager.WakeLock wake = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tenda:operation");
        wake.acquire(600000);
        log(start ? "Включаем…" : "Отключаем…");
        worker.execute(() -> {
            boolean success = false, reachable = false, ok = false;
            String message;
            try {
                Router.Wifi wifi = Router.wifi(this);
                Router.requireTenda(wifi);
                Router.run(wifi, readPasswordHash(), selectedBinary(),
                        prefs.getString("command", Router.DEFAULT_COMMAND), start, this::log);
                success = true;
                log(start ? "Запущено. Telnet закрыт." : "Отключено. Telnet закрыт.");
                // Состояние определяется доступностью generate_204, в том числе после отключения.
                // При включении generate_204 уже проверен внутри Router.run.
                Router.Wifi current = wifi;
                ok = true; reachable = start;
                if (!start) {
                    Router.Status result = Router.status(this);
                    current = result.wifi; reachable = result.online;
                }
                message = "Tenda " + current.gateway + " · Телефон " + current.local + "\n"
                        + (reachable ? "YouTube доступен" : "YouTube недоступен");
                if (!start && reachable) log("После удаления правил YouTube всё ещё доступен в этой сети.");
            } catch (Exception e) {
                message = "Ошибка: " + e.getMessage();
                log(message);
            } finally { if (wake.isHeld()) wake.release(); }
            final boolean resultOk = ok, resultOnline = reachable, resultSuccess = success;
            final String resultMessage = message;
            ui.post(() -> {
                if (destroyed) return;
                busy = false; available = resultOk; online = resultOnline;
                startedHere = resultSuccess && start && resultOnline;
                connectionStatus = resultMessage;
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                render();
                if (!resultSuccess) check();
            });
        });
    }

    private File selectedBinary() { return new File(getFilesDir(), prefs.getBoolean("custom", false) ? "custom.bin" : "bundled.bin"); }
    private void updateBinaryLabel() {
        if (binaryLabel != null) binaryLabel.setText(prefs.getBoolean("custom", false)
                ? prefs.getString("binaryName", "Выбранный файл") : "Встроенный: youtubeUnblock");
    }

    private void showSettings() {
        if (busy || importing) return;
        LinearLayout form = column(); form.setPadding(dp(22), dp(12), dp(22), dp(12));
        form.addView(text("Бинарь для роутера", 14));
        binaryLabel = text("", 13); updateBinaryLabel(); form.addView(binaryLabel);
        Button choose = new Button(this); choose.setAllCaps(false); choose.setText("Выбрать файл");
        choose.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE); intent.setType("*/*");
            startActivityForResult(intent, 1);
        });
        form.addView(choose);
        Button bundled = new Button(this); bundled.setAllCaps(false); bundled.setText("Использовать встроенный");
        bundled.setOnClickListener(v -> { prefs.edit().putBoolean("custom", false).apply(); updateBinaryLabel(); });
        form.addView(bundled);
        form.addView(text("Команда запуска", 14));
        EditText command = new EditText(this);
        command.setText(prefs.getString("command", Router.DEFAULT_COMMAND));
        command.setTextSize(12); command.setTypeface(Typeface.MONOSPACE);
        command.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        command.setMinLines(3); command.setMaxLines(6); form.addView(command);
        form.addView(text("Файл на роутере: /tmp/youtubeUnblock. Команда должна запускать его в фоне.", 12));
        form.addView(text("Пароль веб-интерфейса", 14));
        EditText password = new EditText(this);
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSingleLine(true); password.setSaveEnabled(false);
        if (Build.VERSION.SDK_INT >= 26) password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        password.setHint(prefs.contains("password") ? "Задан. Введите новый для замены" : "Введите пароль");
        form.addView(password);
        form.addView(text("Сохранённый пароль нельзя посмотреть. Пустое поле оставляет его прежним.", 12));
        ScrollView scroll = new ScrollView(this); scroll.addView(form);
        dialog = new AlertDialog.Builder(this).setTitle("Настройки").setView(scroll)
                .setNegativeButton("Закрыть", (d, w) -> password.getText().clear())
                .setPositiveButton("Сохранить", null).create();
        dialog.setOnDismissListener(d -> { password.getText().clear(); dialog = null; binaryLabel = null; });
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = command.getText().toString().trim();
            if (value.isEmpty() || value.contains("\n") || value.contains("\r")) {
                command.setError("Введите команду одной строкой"); return;
            }
            if (password.length() == 0 && !prefs.contains("password")) { password.setError("Введите пароль"); return; }
            try {
                if (password.length() > 0) savePassword(password.getText().toString());
                prefs.edit().putString("command", value).apply();
                password.getText().clear(); dialog.dismiss();
            } catch (Exception e) { password.setError("Не удалось сохранить пароль"); }
        }));
        dialog.show();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != 1 || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        importing = true; render();
        if (dialog != null) dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
        worker.execute(() -> {
            File temporary = new File(getFilesDir(), "upload.tmp");
            try {
                String name = "Выбранный файл";
                try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
                }
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    if (in == null) throw new IOException("Файл недоступен");
                    copy(in, temporary);
                }
                if (!temporary.renameTo(new File(getFilesDir(), "custom.bin"))) throw new IOException("Не удалось сохранить файл");
                prefs.edit().putBoolean("custom", true).putString("binaryName", name).apply();
                log("Выбран бинарь: " + name);
            } catch (Exception e) { log("Ошибка выбора файла: " + e.getMessage()); }
            finally {
                temporary.delete();
                ui.post(() -> {
                    if (destroyed) return;
                    importing = false; updateBinaryLabel(); render();
                    if (dialog != null) dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                });
            }
        });
    }

    private static void copy(InputStream in, File destination) throws IOException {
        try (FileOutputStream out = new FileOutputStream(destination)) {
            byte[] buffer = new byte[16384]; int count; long size = 0;
            while ((count = in.read(buffer)) != -1) {
                size += count;
                if (size > 128L * 1024 * 1024) throw new IOException("Файл больше 128 МБ");
                out.write(buffer, 0, count);
            }
            if (size == 0) throw new IOException("Файл пуст");
        }
    }

    private SecretKey passwordKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore"); store.load(null);
        if (store.containsAlias("tenda-web")) return (SecretKey) store.getKey("tenda-web", null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder("tenda-web", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    private void savePassword(String password) throws Exception {
        byte[] digest = MessageDigest.getInstance("MD5").digest(password.getBytes(StandardCharsets.UTF_8));
        StringBuilder hash = new StringBuilder();
        for (byte b : digest) hash.append(String.format(java.util.Locale.US, "%02x", b & 255));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, passwordKey());
        byte[] encrypted = cipher.doFinal(hash.toString().getBytes(StandardCharsets.US_ASCII));
        if (!prefs.edit().putString("password", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP)).commit()) throw new IOException("Ошибка записи");
    }

    private String readPasswordHash() throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, passwordKey(), new GCMParameterSpec(128, Base64.decode(prefs.getString("iv", ""), Base64.NO_WRAP)));
        return new String(cipher.doFinal(Base64.decode(prefs.getString("password", ""), Base64.NO_WRAP)), StandardCharsets.US_ASCII);
    }

    @Override protected void onResume() { super.onResume(); active = true; ui.removeCallbacks(tick); ui.post(tick); }
    @Override protected void onPause() { active = false; ui.removeCallbacks(tick); super.onPause(); }
    @Override public void onBackPressed() {
        if (busy) Toast.makeText(this, "Дождитесь завершения операции", Toast.LENGTH_SHORT).show();
        else super.onBackPressed();
    }
    @Override protected void onDestroy() {
        destroyed = true; ui.removeCallbacks(tick);
        worker.shutdown(); // Уже начатая операция завершит finally и закроет telnetd.
        super.onDestroy();
    }
}
