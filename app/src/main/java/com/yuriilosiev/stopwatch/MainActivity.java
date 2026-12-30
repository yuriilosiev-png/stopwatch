package com.yuriilosiev.stopwatch;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.database.Cursor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceError;
import android.webkit.WebResourceResponse;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.io.OutputStream;
import java.util.Iterator;

import org.json.JSONObject;

import com.google.android.play.core.review.ReviewManager;
import com.google.android.play.core.review.ReviewManagerFactory;
import com.google.firebase.analytics.FirebaseAnalytics;

/**
 * Оболочка WebView. Интерфейс живёт на GitHub Pages и обновляется без пересборки APK;
 * офлайн обеспечивает service worker, который кэширует страницу при первом запуске.
 */
public class MainActivity extends Activity {

    public static final int ALARM_REQUEST = 7001;

    /** Единственный адрес интерфейса. Origin всегда один — localStorage не теряется. */
    private static final String APP_URL = "https://yuriilosiev-png.github.io/stopwatch/index.html";
    private static final String APP_HOST = "yuriilosiev-png.github.io";

    private static final int PICK_SOUND = 9100;

    private WebView web;
    /** Реклама AdMob (мост 8+): баннер под страницей, межстраничная, за вознаграждение. */
    private AdsManager ads;
    /** Файл, пришедший через «Поделиться», пока свои звуки ещё не открыты. */
    private Uri pendingShare = null;
    /** Аналитика Firebase; null, если сборка без google-services.json. */
    private FirebaseAnalytics analytics;
    /** Слот пользовательского звука, для которого сейчас открыт выбор файла. */
    private String pendingSlot = null;

    /**
     * Брать интерфейс из пакета, а не из сети. Включается, когда сети нет,
     * когда страница не загрузилась и когда сеть есть, но до сайта не достучаться:
     * раньше в этом последнем случае человек с работающим интернетом видел
     * заглушку «Нет соединения» и удалял приложение.
     */
    private volatile boolean useLocal = false;
    private boolean pageLoaded = false;
    private final android.os.Handler ui =
            new android.os.Handler(android.os.Looper.getMainLooper());
    /** Сколько ждём сеть, прежде чем показать копию из пакета. */
    private static final long LOAD_TIMEOUT_MS = 3000;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try { analytics = FirebaseAnalytics.getInstance(this); } catch (Throwable t) { analytics = null; }

        // Сигналы играют в потоке будильника (SoundPlayer, USAGE_ALARM). По умолчанию
        // кнопки громкости крутят медиа — человек жмёт «громче», видит ползунок, а
        // сигнал тише не становится. Привязываем кнопки к тому потоку, в котором
        // мы на самом деле играем.
        try { setVolumeControlStream(android.media.AudioManager.STREAM_ALARM); } catch (Throwable t) { }

        web = new WebView(this);
        // Страница сверху, место под баннер — снизу. Пока баннер скрыт, страница занимает
        // весь экран, как и раньше.
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0A0A0F);
        root.addView(web, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        FrameLayout bannerBox = new FrameLayout(this);
        bannerBox.setVisibility(android.view.View.GONE);
        // Баннер не должен уходить под системную панель навигации.
        bannerBox.setOnApplyWindowInsetsListener((v, insets) -> {
            int bottom = 0;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                bottom = insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom;
            } else {
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(0, 0, 0, bottom);
            return insets;
        });
        root.addView(bannerBox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        setContentView(root);
        ads = new AdsManager(this, bannerBox, script -> {
            if (web != null) web.post(() -> web.evaluateJavascript(script, null));
        });

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // localStorage — состояние отсчёта
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setAllowFileAccess(true);            // нужно для file:///android_asset на Android 11+
        s.setAllowContentAccess(false);

        web.setWebViewClient(new WebViewClient() {
            /** Наружные ссылки уводим в браузер, внутри WebView живёт только своя страница. */
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (u != null && APP_HOST.equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }

            /**
             * Офлайн отдаём копию страницы, вшитую в пакет, прямо по адресу сайта.
             * Адрес сохраняется, поэтому настройки и фазы из localStorage остаются
             * теми же, что и при работе с сетью.
             */
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri u = (req == null) ? null : req.getUrl();
                if (u == null || !APP_HOST.equals(u.getHost())) return null;
                if (!useLocal && isOnline()) return null;

                String name = u.getLastPathSegment();
                if (name == null || name.isEmpty() || "index.html".equals(name)) name = "app.html";

                String mime = name.endsWith(".json") ? "application/json"
                            : name.endsWith(".png")  ? "image/png"
                            : name.endsWith(".js")   ? "application/javascript"
                            : "text/html";
                try {
                    return new WebResourceResponse(mime, "UTF-8", getAssets().open(name));
                } catch (Exception e) {
                    return null;    // такого файла в пакете нет — пусть решает WebView
                }
            }

            /** Страница не загрузилась — переключаемся на копию из пакета. */
            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                if (req != null && req.isForMainFrame()) fallbackToLocal();
            }

            /** Сайт ответил ошибкой (403, 404, 5xx) — то же самое. */
            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest req,
                                            WebResourceResponse resp) {
                if (req != null && req.isForMainFrame()) fallbackToLocal();
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageLoaded = true;
            }
        });

        web.setBackgroundColor(0xFF0A0A0F);
        web.addJavascriptInterface(new Bridge(this), "Android");
        web.loadUrl(APP_URL);
        // Сеть может молчать, не выдавая ошибки: ждём недолго и показываем копию.
        ui.postDelayed(new Runnable() {
            @Override public void run() { if (!pageLoaded) fallbackToLocal(); }
        }, LOAD_TIMEOUT_MS);

        SoundPlayer.init(this);

        requestNotificationPermission();
        ads.start();
        UpdateChecker.schedule(this);
        if (!handleUpdateIntent(getIntent())) handleShared(getIntent());
    }

    /** Нажали уведомление «Доступна новая версия» — сразу открываем обновление. */
    private boolean handleUpdateIntent(Intent intent) {
        if (intent == null || !UpdateChecker.ACTION_UPDATE.equals(intent.getAction())) return false;
        intent.setAction(null);
        UpdateChecker.start(this);
        return true;
    }

    /** Есть ли обновление в Play: сообщаем странице — она покажет плашку «Обновить». */
    private void checkAppUpdate() {
        UpdateChecker.check(this, (available, code) -> {
            if (!available || web == null) return;
            web.post(() -> web.evaluateJavascript(
                    "window.onAppUpdateAvailable && window.onAppUpdateAvailable(" + code + ");", null));
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!handleUpdateIntent(intent)) handleShared(intent);
    }

    /**
     * Приём файла по «Поделиться». Telegram и большинство плееров не отдают файлы
     * через выбор из чужого приложения — зато умеют делиться в него.
     */
    private void handleShared(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;

        String type = intent.getType();
        if (type == null || !(type.startsWith("audio/") || "application/ogg".equals(type))) return;

        Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        if (uri == null) return;

        intent.setAction(null);   // иначе диалог всплывёт снова при возврате в приложение

        // Свои звуки открываются роликом: сначала страница предложит его посмотреть,
        // а файл подождёт и сохранится сразу после открытия.
        if (ads != null && !ads.customSoundsUnlocked()) {
            pendingShare = uri;
            if (web != null) web.post(() -> web.evaluateJavascript(
                    "window.requireCustomSoundUnlock && window.requireCustomSoundUnlock();", null));
            return;
        }
        askSlotFor(uri);
    }

    /** Спросить, в какой слот положить файл, и сохранить его. */
    private void askSlotFor(Uri uri) {
        final Uri src = uri;
        final String name = displayName(src);
        String[] slots = {
                getString(R.string.slot_1),
                getString(R.string.slot_2),
                getString(R.string.slot_3)
        };
        try {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.save_sound_to)
                    .setItems(slots, (d, which) -> saveSound(src, String.valueOf(which + 1), name))
                    .show();
        } catch (Exception ignored) { }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    /* ================= Выбор своего звука ================= */

    /**
     * Свой список источников. Системный выбор файла открывается на «Недавних»,
     * и пользователь не находит ни Загрузки, ни память телефона — они спрятаны в боковом меню.
     * Поэтому каждый источник открываем сразу в нужной папке.
     */
    void openSoundPicker(String slot) {
        pendingSlot = slot;

        final List<String> titles = new ArrayList<>();
        final List<Intent> intents = new ArrayList<>();

        titles.add(getString(R.string.src_downloads));
        intents.add(docIntent("com.android.providers.downloads.documents", "downloads"));

        titles.add(getString(R.string.src_files));
        intents.add(docIntent("com.android.externalstorage.documents", "primary"));

        // Фонотека: плееры отвечают на выбор медиа, но не на выбор файла.
        Intent pick = new Intent(Intent.ACTION_PICK, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI);
        pick.setType("audio/*");
        if (pick.resolveActivity(getPackageManager()) != null) {
            titles.add(getString(R.string.src_music));
            intents.add(pick);
        }

        // Диск, Telegram и всё, что умеет отдавать файл наружу.
        Intent get = new Intent(Intent.ACTION_GET_CONTENT);
        get.addCategory(Intent.CATEGORY_OPENABLE);
        get.setType("audio/*");
        get.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{ "audio/*", "application/ogg" });
        titles.add(getString(R.string.src_apps));
        intents.add(Intent.createChooser(get, getString(R.string.pick_sound)));

        try {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.pick_source)
                    .setItems(titles.toArray(new String[0]), (d, which) -> {
                        try { startActivityForResult(intents.get(which), PICK_SOUND); }
                        catch (Exception e) { pendingSlot = null; }
                    })
                    .setOnCancelListener(d -> pendingSlot = null)
                    .show();
        } catch (Exception e) {
            pendingSlot = null;
        }
    }

    /** Выбор файла, открытый сразу в нужном хранилище. */
    private Intent docIntent(String authority, String rootId) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        // Скачанный из интернета файл нередко приходит без звукового типа,
        // при фильтре audio/* он в списке просто не виден.
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "audio/*", "application/ogg", "application/octet-stream" });
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                i.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                        DocumentsContract.buildRootUri(authority, rootId));
            } catch (Exception ignored) { }
        }
        return i;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_SOUND || pendingSlot == null) return;

        final String slot = pendingSlot;
        pendingSlot = null;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;

        saveSound(data.getData(), slot, displayName(data.getData()));
    }

    /**
     * Копирует выбранный файл внутрь приложения и записывает его в слот.
     * Ссылки от Telegram и плееров живут до перезапуска, а из кэша файл может исчезнуть совсем.
     */
    private void saveSound(final Uri uri, final String slot, final String name) {
        new Thread(() -> {
            final String stored = copyToLocal(uri, slot);
            runOnUiThread(() -> {
                if (stored == null) return;
                SoundPlayer.saveCustom(MainActivity.this, slot, stored, name);
                if (ads != null) ads.consumeSoundPass();   // следующий новый звук — снова за ролик
                // Сообщаем интерфейсу, что список звуков изменился.
                if (web != null) web.post(() -> web.evaluateJavascript(
                        "window.onCustomSoundsChanged && window.onCustomSoundsChanged();", null));
            });
        }).start();
    }

    /** Переключиться на встроенную копию и открыть её по тому же адресу сайта,
     *  чтобы origin не поменялся и настройки в localStorage остались на месте. */
    private void fallbackToLocal() {
        if (useLocal) return;              // уже на копии, второй раз не перезагружаем
        useLocal = true;
        ui.post(new Runnable() {
            @Override public void run() { if (web != null) web.loadUrl(APP_URL); }
        });
    }

    /** Есть ли сейчас работающее соединение. */
    private boolean isOnline() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
            return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return true;       // не смогли определить — ведём себя как при сети
        }
    }

    /** Страница приложения в Play; без Play — та же страница в браузере. */
    /** Событие аналитики со страницы. Имена и ключи — только латиница a-z, цифры, «_». */
    void logAnalytics(String name, String json) {
        if (analytics == null || name == null || !name.matches("[a-z][a-z0-9_]{0,39}")) return;
        Bundle b = new Bundle();
        try {
            JSONObject o = new JSONObject(json == null || json.isEmpty() ? "{}" : json);
            Iterator<String> it = o.keys();
            int n = 0;
            while (it.hasNext() && n < 25) {
                String k = it.next();
                if (!k.matches("[a-z][a-z0-9_]{0,39}")) continue;
                Object v = o.opt(k);
                if (v instanceof Integer || v instanceof Long) b.putLong(k, ((Number) v).longValue());
                else if (v instanceof Number) b.putDouble(k, ((Number) v).doubleValue());
                else if (v instanceof Boolean) b.putLong(k, ((Boolean) v) ? 1 : 0);
                else if (v != null && v != JSONObject.NULL) {
                    String str = String.valueOf(v);
                    b.putString(k, str.length() > 100 ? str.substring(0, 100) : str);
                }
                n++;
            }
        } catch (Exception ignored) { }
        try { analytics.logEvent(name, b); } catch (Throwable ignored) { }
    }

    /** Окно оценки Google Play поверх приложения. Покажет ли его Play — решает Play. */
    void launchReview() {
        try {
            final ReviewManager manager = ReviewManagerFactory.create(this);
            manager.requestReviewFlow().addOnCompleteListener(task -> {
                if (!task.isSuccessful() || isFinishing()) return;
                try { manager.launchReviewFlow(MainActivity.this, task.getResult()); }
                catch (Exception ignored) { }
            });
        } catch (Throwable ignored) { }
    }

    void doOpenStore() {
        final String id = getPackageName();
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + id));
            i.setPackage("com.android.vending");   // сразу в Play, без выбора приложения
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            try {
                Intent w = new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://play.google.com/store/apps/details?id=" + id));
                w.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(w);
            } catch (Exception ignored) { }
        }
    }

    /** Блокировка затухания экрана на время работы секундомера. */
    void setKeepAwake(boolean on) {
        try {
            if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Exception ignored) { }
    }

    /** Копия выбранного файла в личную папку приложения. Возвращает file:// ссылку или null. */
    private String copyToLocal(Uri uri, String slot) {
        File dir = new File(getFilesDir(), "sounds");
        if (!dir.exists() && !dir.mkdirs()) return null;
        File out = new File(dir, "custom" + slot + ".snd");
        File tmp = new File(dir, "custom" + slot + ".tmp");

        long limit = 20L * 1024 * 1024;   // 20 МБ хватает с запасом, длинные треки не нужны
        long total = 0;

        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream os = new FileOutputStream(tmp)) {
            if (in == null) return null;
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > limit) { tmp.delete(); return null; }
                os.write(buf, 0, n);
            }
            os.flush();
        } catch (Exception e) {
            tmp.delete();
            return null;
        }

        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) { tmp.delete(); return null; }
        return Uri.fromFile(out).toString();
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null) return n.length() > 28 ? n.substring(0, 28) + "…" : n;
                }
            }
        } catch (Exception ignored) { }
        return "Свой звук";
    }

    /** Свои звуки только что открылись: сохранить файл, присланный через «Поделиться». */
    void resumePendingShare() {
        if (pendingShare == null) return;
        Uri u = pendingShare;
        pendingShare = null;
        askSlotFor(u);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (ads != null) ads.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (ads != null) ads.onResume();
        UpdateChecker.resumeIfInProgress(this);
    }

    @Override
    protected void onDestroy() {
        if (ads != null) ads.onDestroy();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        moveTaskToBack(true);   // не убиваем процесс — отсчёт продолжает жить
    }

    /* ================= Мост JS -> Android ================= */
    public static class Bridge {
        private final Context ctx;
        private final MainActivity activity;
        Bridge(MainActivity a) { this.activity = a; this.ctx = a.getApplicationContext(); }

        /** Открыть системный выбор аудиофайла для слота 1..3. */
        @JavascriptInterface
        public void pickSound(final String slot) {
            activity.runOnUiThread(() -> activity.openSoundPicker(slot));
        }

        /** Сигнал фазы: поток будильника + приглушение чужой музыки. */
        @JavascriptInterface
        public void playCue(String kind, int volume) {
            SoundPlayer.play(ctx, kind, volume);
        }

        @JavascriptInterface
        public void stopCue() {
            SoundPlayer.stop();
        }

        /** Имена выбранных пользователем звуков по слотам, JSON. */
        @JavascriptInterface
        public String customSounds() {
            return SoundPlayer.customListJson(ctx);
        }

        /** Версия моста: страница может проверить, что умеет установленный APK. */
        @JavascriptInterface
        public int bridgeVersion() { return 9; }

        /** Событие аналитики: имя и параметры JSON (мост 7+). */
        @JavascriptInterface
        public void logEvent(String name, String paramsJson) {
            activity.runOnUiThread(() -> activity.logAnalytics(name, paramsJson));
        }

        /* ---------- Реклама AdMob (мост 8+) ---------- */

        /** SDK запущен и показ рекламы разрешён (согласие получено или не требуется). */
        @JavascriptInterface
        public boolean adsReady() { return activity.ads != null && activity.ads.isReady(); }

        /** Баннер внизу: страница прячет его на время тренировки. */
        @JavascriptInterface
        public void setBanner(final boolean show) {
            activity.runOnUiThread(() -> { if (activity.ads != null) activity.ads.setBanner(show); });
        }

        /** Межстраничная реклама после тренировки; true — показана. */
        @JavascriptInterface
        public boolean showInterstitial() {
            final boolean[] shown = { false };
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            activity.runOnUiThread(() -> {
                try { shown[0] = activity.ads != null && activity.ads.showInterstitial(); }
                finally { done.countDown(); }
            });
            try { done.await(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            return shown[0];
        }

        /** Ролик за награду; итог придёт в window.onAdReward / onAdRewardClosed / onAdRewardFailed. */
        @JavascriptInterface
        public void showRewarded(final String tag) {
            activity.runOnUiThread(() -> {
                if (activity.ads != null) activity.ads.showRewarded(tag);
                else activity.web.evaluateJavascript("window.onAdRewardFailed && window.onAdRewardFailed('" + tag + "');", null);
            });
        }

        @JavascriptInterface
        public boolean customSoundsUnlocked() {
            return activity.ads == null || activity.ads.customSoundsUnlocked();
        }

        /** Открыть свои звуки без ролика — когда ролика нет (нет сети или показов). */
        @JavascriptInterface
        public void unlockCustomSounds() {
            activity.runOnUiThread(() -> {
                if (activity.ads != null) activity.ads.unlockCustomSounds();
                activity.resumePendingShare();
            });
        }

        /** После награды страница зовёт это, чтобы сохранить ждущий файл из «Поделиться». */
        @JavascriptInterface
        public void customSoundsOpened() {
            activity.runOnUiThread(activity::resumePendingShare);
        }

        /** Для пользователей из ЕЭЗ и Великобритании — кнопка смены согласия на рекламу. */
        @JavascriptInterface
        public boolean adPrivacyRequired() { return activity.ads != null && activity.ads.privacyOptionsRequired(); }

        @JavascriptInterface
        public void showAdPrivacy() {
            activity.runOnUiThread(() -> { if (activity.ads != null) activity.ads.showPrivacyOptions(); });
        }

        /** Тестовая реклама на своих телефонах (вступает в силу после перезапуска). */
        @JavascriptInterface
        public boolean adTestMode() { return activity.ads != null && activity.ads.isTestMode(); }

        /** Тексты своего баннера (Планер) на языке интерфейса. */
        @JavascriptInterface
        public void setHouseTexts(final String title, final String text, final String btn) {
            activity.runOnUiThread(() -> { if (activity.ads != null) activity.ads.setHouseTexts(title, text, btn); });
        }

        /* ---------- Обновление из Google Play (мост 9+) ---------- */

        /** Страница загрузилась — проверить, нет ли новой версии в Play. */
        @JavascriptInterface
        public void checkAppUpdate() {
            activity.runOnUiThread(activity::checkAppUpdate);
        }

        /** Кнопка «Обновить» на плашке: окно обновления Google Play внутри приложения. */
        @JavascriptInterface
        public void startAppUpdate() {
            activity.runOnUiThread(() -> UpdateChecker.start(activity));
        }

        @JavascriptInterface
        public String adDebugLog() { return activity.ads == null ? "no ads manager" : activity.ads.debugLog(); }

        @JavascriptInterface
        public void setAdTestMode(boolean on) { if (activity.ads != null) activity.ads.setTestMode(on); }

        /** Окно оценки Google Play внутри приложения (мост 7+). */
        @JavascriptInterface
        public void requestReview() {
            activity.runOnUiThread(() -> activity.launchReview());
        }

        /** Передать расписание раундов нативной части: она доиграет его при спящем экране. */
        @JavascriptInterface
        public void startRounds(String phasesJson, int cycles, boolean warn,
                                String warnSound, int volume) {
            RoundsService.start(ctx, phasesJson, cycles, warn, warnSound, volume);
        }

        @JavascriptInterface
        public void stopRounds() {
            RoundsService.stop(ctx);
        }

        /** Где сейчас таймер: фаза, цикл и момент конца фазы. */
        @JavascriptInterface
        public String roundsState() {
            return RoundsService.stateJson();
        }

        /** Открыть страницу приложения в Google Play (просьба оценить). */
        @JavascriptInterface
        public void openStore() {
            activity.runOnUiThread(() -> activity.doOpenStore());
        }

        /** Пока секундомер идёт, экран не гаснет. */
        @JavascriptInterface
        public void keepAwake(final boolean on) {
            activity.runOnUiThread(() -> activity.setKeepAwake(on));
        }

        @JavascriptInterface
        public void startCountdown(String targetMs, String title, boolean shade, boolean sound) {
            long target;
            try { target = Long.parseLong(targetMs); } catch (Exception e) { return; }
            if (target <= System.currentTimeMillis()) return;

            CountdownStore.save(ctx, target, title, shade, sound);
            scheduleAlarm(ctx, target, sound);
            if (shade) CountdownService.start(ctx); else CountdownService.stop(ctx);
        }

        @JavascriptInterface
        public void stopCountdown() {
            cancelAlarm(ctx);
            CountdownStore.clear(ctx);
            CountdownService.stop(ctx);
            AlarmService.stop(ctx);
        }

        @JavascriptInterface
        public void updateShade(boolean shade) {
            CountdownStore.setShade(ctx, shade);
            if (shade && CountdownStore.isActive(ctx)) CountdownService.start(ctx);
            else CountdownService.stop(ctx);
        }

        /** Диагностика для строки состояния под тумблером. */
        @JavascriptInterface
        public String status() {
            boolean notifEnabled = true;
            boolean channelOn = true;
            try {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    notifEnabled = nm.areNotificationsEnabled();
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        NotificationChannel ch = nm.getNotificationChannel(CountdownService.CHANNEL_ID);
                        channelOn = ch == null || ch.getImportance() != NotificationManager.IMPORTANCE_NONE;
                    }
                }
            } catch (Exception ignored) { }

            return "{\"active\":" + CountdownStore.isActive(ctx)
                    + ",\"shade\":" + CountdownStore.shade(ctx)
                    + ",\"running\":" + CountdownService.RUNNING
                    + ",\"notifEnabled\":" + notifEnabled
                    + ",\"channelOn\":" + channelOn
                    + ",\"error\":" + (CountdownService.LAST_ERROR.isEmpty()
                            ? "null" : "\"" + CountdownService.LAST_ERROR.replace("\"", "'") + "\"")
                    + "}";
        }
    }

    /* ================= Точный будильник ================= */
    static PendingIntent alarmIntent(Context ctx) {
        Intent i = new Intent(ctx, AlarmReceiver.class);
        return PendingIntent.getBroadcast(ctx, ALARM_REQUEST, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * setAlarmClock — единственный тип, который не откладывается в Doze:
     * сигнал прозвучит даже при заблокированном экране и спящем устройстве.
     */
    static void scheduleAlarm(Context ctx, long targetMs, boolean sound) {
        if (!sound) { cancelAlarm(ctx); return; }
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent show = PendingIntent.getActivity(ctx, ALARM_REQUEST + 1,
                new Intent(ctx, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.setAlarmClock(new AlarmManager.AlarmClockInfo(targetMs, show), alarmIntent(ctx));
    }

    static void cancelAlarm(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(alarmIntent(ctx));
    }
}
