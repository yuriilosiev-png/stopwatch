package com.yuriilosiev.stopwatch;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.util.DisplayMetrics;
import android.view.View;
import android.widget.FrameLayout;

import com.google.android.gms.ads.AdError;
import com.google.android.gms.ads.AdListener;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.AdSize;
import com.google.android.gms.ads.AdView;
import com.google.android.gms.ads.FullScreenContentCallback;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.MobileAds;
import com.google.android.gms.ads.interstitial.InterstitialAd;
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback;
import com.google.android.gms.ads.rewarded.RewardedAd;
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.UserMessagingPlatform;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Реклама AdMob в Раундтреке.
 *
 * Что и где показываем (решение 22.12.2026):
 *  - баннер внизу на экранах настройки — страница сама прячет его, пока идёт тренировка;
 *  - межстраничная реклама только после завершённой тренировки, не чаще раза в 15 минут
 *    (частоту и «с 3-го запуска» считает страница, здесь — страховка по времени);
 *  - реклама за вознаграждение открывает свои звуки навсегда.
 *
 * Порядок запуска по правилам Google: сначала окно согласия (UMP) для ЕЭЗ и Великобритании,
 * и только когда canRequestAds() — инициализация SDK и загрузка объявлений.
 *
 * Тестовая реклама: в debug-сборке всегда, в релизе — если включён тестовый режим
 * (7 нажатий на логотип; для своих телефонов, чтобы случайный клик не стоил аккаунта AdMob).
 */
final class AdsManager {

    /* Боевые блоки AdMob (Раундтрек, ca-app-pub-2562509867634835~4768458867). */
    private static final String BANNER_ID       = "ca-app-pub-2562509867634835/1074238354";
    private static final String INTERSTITIAL_ID = "ca-app-pub-2562509867634835/6780705652";
    private static final String REWARDED_ID     = "ca-app-pub-2562509867634835/5862521441";

    /* Официальные тестовые блоки Google. */
    private static final String TEST_BANNER       = "ca-app-pub-3940256099942544/9214589741";
    private static final String TEST_INTERSTITIAL = "ca-app-pub-3940256099942544/1033173712";
    private static final String TEST_REWARDED     = "ca-app-pub-3940256099942544/5224354917";

    private static final String PREFS = "ads";
    private static final String K_TEST = "test_mode";
    private static final String K_LAST_INTER = "last_interstitial";
    private static final String K_SOUNDS = "custom_sound_pass";
    private static final long MIN_INTER_GAP_MS = 15L * 60 * 1000;

    interface Js { void call(String script); }

    private final Activity activity;
    private final FrameLayout bannerBox;
    private final Js js;
    private final AtomicBoolean started = new AtomicBoolean(false);

    private ConsentInformation consent;
    private volatile boolean ready = false;
    private AdView banner;
    private View bannerAttached;
    private boolean bannerWanted = false;
    private InterstitialAd inter;
    private boolean interLoading = false;
    private RewardedAd rewarded;
    private boolean rewardedLoading = false;
    /** Награду попросили, а ролик ещё грузится: покажем, как только загрузится. */
    private String pendingRewardTag = null;

    AdsManager(Activity a, FrameLayout bannerBox, Js js) {
        this.activity = a;
        this.bannerBox = bannerBox;
        this.js = js;
    }

    private SharedPreferences prefs() {
        return activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private Boolean ownDevice;

    /** Наш телефон (стоит тестовая сборка или хэш в списке) — всегда только тестовая реклама. */
    boolean isOwnDevice() {
        if (ownDevice == null) ownDevice = OwnDevice.is(activity);
        return ownDevice;
    }

    boolean isTestMode() {
        boolean debuggable = (activity.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        return debuggable || isOwnDevice() || prefs().getBoolean(K_TEST, false);
    }

    void setTestMode(boolean on) { prefs().edit().putBoolean(K_TEST, on).apply(); }

    /** В тестовом режиме пишем ход событий на страницу — видно, где застряло. */
    private final java.util.ArrayList<String> log = new java.util.ArrayList<>();

    private void dbg(String msg) {
        if (!isTestMode()) return;
        java.util.Calendar c = java.util.Calendar.getInstance();
        String line = String.format(java.util.Locale.US, "%02d:%02d N %s",
                c.get(java.util.Calendar.MINUTE), c.get(java.util.Calendar.SECOND), msg);
        synchronized (log) {
            log.add(line);
            while (log.size() > 12) log.remove(0);
        }
    }

    /** Журнал нативной части; страница забирает его сама (сообщения до загрузки страницы не теряются). */
    /** Хэш устройства для списка своих телефонов (OwnDevice.OWN_DEVICES). */
    String deviceHash() { return OwnDevice.hash(activity); }

    String debugLog() {
        String head = "device " + OwnDevice.hash(activity) + (isOwnDevice() ? " — свой, тестовая реклама" : "") + "\n";
        synchronized (log) { return head + android.text.TextUtils.join("\n", log); }
    }

    private String id(String real, String test) { return isTestMode() ? test : real; }

    /* ================= Согласие и запуск ================= */

    /** Вызывается из onCreate. Окно согласия покажется только тем, кому оно положено. */
    void start() {
        try {
            consent = UserMessagingPlatform.getConsentInformation(activity);
            ConsentRequestParameters params = new ConsentRequestParameters.Builder().build();
            dbg("consent: start, status=" + consent.getConsentStatus());
            consent.requestConsentInfoUpdate(activity, params,
                    () -> {
                        dbg("consent: ok, status=" + consent.getConsentStatus()
                                + " canRequestAds=" + consent.canRequestAds());
                        UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity,
                                formError -> {
                                    if (formError != null) dbg("consent form err " + formError.getErrorCode() + " " + formError.getMessage());
                                    initIfAllowed();
                                });
                    },
                    requestError -> {
                        dbg("consent err " + requestError.getErrorCode() + " " + requestError.getMessage());
                        initIfAllowed();
                    });
            // Согласие с прошлых запусков уже есть — не ждём сети.
            initIfAllowed();
        } catch (Throwable t) {
            dbg("consent crash " + t);
            consent = null;
        }
    }

    private void initIfAllowed() {
        try {
            if (consent == null || !consent.canRequestAds()) return;
        } catch (Throwable t) { return; }
        if (!started.compareAndSet(false, true)) return;
        try {
            String h = OwnDevice.hash(activity);
            dbg("device " + h + (isOwnDevice() ? " (own → test ads)" : ""));
            if (isOwnDevice() && !h.isEmpty()) {
                MobileAds.setRequestConfiguration(new com.google.android.gms.ads.RequestConfiguration.Builder()
                        .setTestDeviceIds(java.util.Collections.singletonList(h)).build());
            }
        } catch (Throwable ignored) { }
        new Thread(() -> {
            try {
                MobileAds.initialize(activity, status -> activity.runOnUiThread(() -> {
                    ready = true;
                    dbg("SDK ready, banner wanted=" + bannerWanted + (isTestMode() ? " (test ids)" : ""));
                    if (bannerWanted) showBannerNow();
                    loadInterstitial();
                    loadRewarded();
                }));
            } catch (Throwable t) {
                dbg("init crash " + t);
                started.set(false);
            }
        }).start();
    }

    boolean isReady() { return ready; }

    boolean privacyOptionsRequired() {
        try {
            return consent != null && consent.getPrivacyOptionsRequirementStatus()
                    == ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
        } catch (Throwable t) { return false; }
    }

    void showPrivacyOptions() {
        try { UserMessagingPlatform.showPrivacyOptionsForm(activity, e -> initIfAllowed()); }
        catch (Throwable ignored) { }
    }

    /* ================= Баннер ================= */

    /* ================= Свой баннер вместо рекламы =================
       Реклама не пришла (блокировщик, нет показов, нет сети) — на её месте показываем
       приглашение в наш Планер. Тексты даёт страница на языке интерфейса. */

    private static final String HOUSE_PKG = "com.losev.planner";
    private String houseTitle = "Planner — goals & tasks";
    private String houseText = "Plan your day and keep the streak";
    private String houseBtn = "Open";
    private View houseView;

    void setHouseTexts(String title, String text, String btn) {
        if (title != null && !title.isEmpty()) houseTitle = title;
        if (text != null && !text.isEmpty()) houseText = text;
        if (btn != null && !btn.isEmpty()) houseBtn = btn;
        if (houseView != null) {
            bannerBox.removeView(houseView);
            boolean was = houseView.getVisibility() == View.VISIBLE;
            houseView = null;
            if (was) showHouse();
        }
    }

    private int dp(int v) { return Math.round(v * activity.getResources().getDisplayMetrics().density); }

    private View buildHouse() {
        android.widget.LinearLayout row = new android.widget.LinearLayout(activity);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        row.setBackgroundColor(0xFF16161D);
        row.setMinimumHeight(dp(56));

        android.widget.ImageView icon = new android.widget.ImageView(activity);
        icon.setImageResource(R.drawable.house_planner);
        row.addView(icon, new android.widget.LinearLayout.LayoutParams(dp(40), dp(40)));

        android.widget.LinearLayout texts = new android.widget.LinearLayout(activity);
        texts.setOrientation(android.widget.LinearLayout.VERTICAL);
        texts.setPadding(dp(10), 0, dp(10), 0);
        android.widget.TextView t1 = new android.widget.TextView(activity);
        t1.setText(houseTitle);
        t1.setTextColor(0xFFF2F4F8);
        t1.setTextSize(14);
        t1.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t1.setSingleLine(true);
        t1.setEllipsize(android.text.TextUtils.TruncateAt.END);
        android.widget.TextView t2 = new android.widget.TextView(activity);
        t2.setText(houseText);
        t2.setTextColor(0xFF9CA3AF);
        t2.setTextSize(12);
        t2.setSingleLine(true);
        t2.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(t1);
        texts.addView(t2);
        row.addView(texts, new android.widget.LinearLayout.LayoutParams(0,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        android.widget.TextView btn = new android.widget.TextView(activity);
        btn.setText(houseBtn);
        btn.setTextColor(0xFF0A0A0F);
        btn.setTextSize(13);
        btn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        btn.setPadding(dp(14), dp(7), dp(14), dp(7));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xFF3DDC97);
        bg.setCornerRadius(dp(18));
        btn.setBackground(bg);
        row.addView(btn);

        row.setOnClickListener(v -> openHouse());
        return row;
    }

    private void showHouse() {
        try {
            if (houseView == null) {
                houseView = buildHouse();
                bannerBox.addView(houseView, 0, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
            }
            houseView.setVisibility(View.VISIBLE);
            if (bannerWanted) bannerBox.setVisibility(View.VISIBLE);
        } catch (Throwable t) { dbg("house crash " + t); }
    }

    private void hideHouse() {
        if (houseView != null) houseView.setVisibility(View.GONE);
    }

    private void openHouse() {
        js.call("window.onHouseClick && window.onHouseClick('planner');");
        String ref = "&referrer=utm_source%3Droundtrack%26utm_medium%3Dhouse_banner";
        try {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("market://details?id=" + HOUSE_PKG + ref));
            i.setPackage("com.android.vending");
            activity.startActivity(i);
        } catch (Throwable e) {
            try {
                activity.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://play.google.com/store/apps/details?id=" + HOUSE_PKG + ref)));
            } catch (Throwable ignored) { }
        }
    }

    /** Сообщить странице о неудачной загрузке — она пишет событие в аналитику. */
    private void reportFail(String format, LoadAdError e) {
        String msg = e == null ? "" : e.getMessage();
        int code = e == null ? -1 : e.getCode();
        dbg(format + " err " + code + " " + msg);
        js.call("window.onAdLoadFailed && window.onAdLoadFailed(" + q(format) + "," + code + "," + q(msg) + ");");
    }

    private void reportLoaded(String format) {
        js.call("window.onAdLoaded && window.onAdLoaded(" + q(format) + ");");
    }

    /** Если рекламе нельзя (нет согласия) — сразу свой баннер. */
    private boolean consentBlocks() {
        try { return consent != null && !consent.canRequestAds() && consent.getConsentStatus()
                == ConsentInformation.ConsentStatus.OBTAINED; }
        catch (Throwable t) { return false; }
    }

    void setBanner(boolean show) {
        dbg("setBanner " + show + " ready=" + ready);
        bannerWanted = show;
        if (!show) { hideBanner(); return; }
        if (ready) showBannerNow();
        else if (consentBlocks()) showHouse();
    }

    private void showBannerNow() {
        try {
            if (banner == null) {
                banner = new AdView(activity);
                banner.setAdUnitId(id(BANNER_ID, TEST_BANNER));
                banner.setAdSize(adaptiveSize());
                banner.setAdListener(new AdListener() {
                    @Override public void onAdLoaded() {
                        hideHouse();
                        if (banner != null) banner.setVisibility(View.VISIBLE);
                        reportLoaded("banner");
                        bannerBox.post(() -> dbg("banner loaded, box vis=" + bannerBox.getVisibility()
                                + " h=" + bannerBox.getHeight() + " padB=" + bannerBox.getPaddingBottom()
                                + " banner h=" + (banner == null ? -1 : banner.getHeight())));
                    }
                    @Override public void onAdFailedToLoad(LoadAdError e) {
                        reportFail("banner", e);
                        // реклама не пришла — убираем пустой AdView, показываем свой баннер;
                        // при следующем показе (после тренировки, при возврате) попробуем снова
                        AdView dead = banner;
                        banner = null;
                        if (dead != null) {
                            dead.setVisibility(View.GONE);
                            try { dead.destroy(); } catch (Throwable ignored) { }
                        }
                        showHouse();
                    }
                });
                if (bannerAttached != null) bannerBox.removeView(bannerAttached);
                bannerBox.addView(banner);
                bannerAttached = banner;
                banner.loadAd(new AdRequest.Builder().build());
            }
            bannerBox.setVisibility(View.VISIBLE);
        } catch (Throwable t) { dbg("banner crash " + t); }
    }

    private void hideBanner() {
        try { bannerBox.setVisibility(View.GONE); } catch (Throwable ignored) { }
    }

    private AdSize adaptiveSize() {
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int widthDp = (int) (dm.widthPixels / dm.density);
        return AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(activity, widthDp);
    }

    void onPause()   { try { if (banner != null) banner.pause(); }   catch (Throwable ignored) { } }
    void onResume()  { try { if (banner != null) banner.resume(); }  catch (Throwable ignored) { } }
    void onDestroy() { try { if (banner != null) banner.destroy(); } catch (Throwable ignored) { } }

    /* ================= Межстраничная после тренировки ================= */

    private void loadInterstitial() {
        if (!ready || inter != null || interLoading) return;
        interLoading = true;
        try {
            InterstitialAd.load(activity, id(INTERSTITIAL_ID, TEST_INTERSTITIAL),
                    new AdRequest.Builder().build(), new InterstitialAdLoadCallback() {
                        @Override public void onAdLoaded(InterstitialAd ad) {
                            dbg("interstitial loaded");
                            reportLoaded("interstitial");
                            interLoading = false;
                            inter = ad;
                        }
                        @Override public void onAdFailedToLoad(LoadAdError e) {
                            reportFail("interstitial", e);
                            interLoading = false;
                            inter = null;
                        }
                    });
        } catch (Throwable t) { interLoading = false; }
    }

    /** Показать, если объявление готово и с прошлого показа прошло 15 минут. */
    boolean showInterstitial() {
        long now = System.currentTimeMillis();
        if (inter == null) { loadInterstitial(); return false; }
        long gap = isTestMode() ? 60_000L : MIN_INTER_GAP_MS;
        if (now - prefs().getLong(K_LAST_INTER, 0) < gap) return false;
        final InterstitialAd ad = inter;
        inter = null;
        try {
            ad.setFullScreenContentCallback(new FullScreenContentCallback() {
                @Override public void onAdDismissedFullScreenContent() { loadInterstitial(); }
                @Override public void onAdFailedToShowFullScreenContent(AdError e) { loadInterstitial(); }
            });
            prefs().edit().putLong(K_LAST_INTER, now).apply();
            ad.show(activity);
            return true;
        } catch (Throwable t) {
            loadInterstitial();
            return false;
        }
    }

    /* ================= За вознаграждение ================= */

    private void loadRewarded() {
        if (!ready || rewarded != null || rewardedLoading) return;
        rewardedLoading = true;
        try {
            RewardedAd.load(activity, id(REWARDED_ID, TEST_REWARDED),
                    new AdRequest.Builder().build(), new RewardedAdLoadCallback() {
                        @Override public void onAdLoaded(RewardedAd ad) {
                            dbg("rewarded loaded");
                            reportLoaded("rewarded");
                            rewardedLoading = false;
                            rewarded = ad;
                            if (pendingRewardTag != null) {
                                String tag = pendingRewardTag;
                                pendingRewardTag = null;
                                showRewarded(tag);
                            }
                        }
                        @Override public void onAdFailedToLoad(LoadAdError e) {
                            reportFail("rewarded", e);
                            rewardedLoading = false;
                            rewarded = null;
                            if (pendingRewardTag != null) {
                                String tag = pendingRewardTag;
                                pendingRewardTag = null;
                                rewardFailed(tag);
                            }
                        }
                    });
        } catch (Throwable t) {
            rewardedLoading = false;
            if (pendingRewardTag != null) { String tag = pendingRewardTag; pendingRewardTag = null; rewardFailed(tag); }
        }
    }

    /**
     * Показать ролик за награду. Итог уходит на страницу:
     *  window.onAdReward(tag) — досмотрел, награда выдана;
     *  window.onAdRewardClosed(tag) — закрыл раньше, награды нет;
     *  window.onAdRewardFailed(tag) — ролика нет (нет сети, нет показов, нет согласия).
     */
    void showRewarded(final String tag) {
        if (!ready) { rewardFailed(tag); return; }
        if (rewarded == null) {
            pendingRewardTag = tag;
            if (!rewardedLoading) loadRewarded();
            return;
        }
        final RewardedAd ad = rewarded;
        rewarded = null;
        final boolean[] earned = { false };
        try {
            ad.setFullScreenContentCallback(new FullScreenContentCallback() {
                @Override public void onAdDismissedFullScreenContent() {
                    loadRewarded();
                    if (!earned[0]) js.call("window.onAdRewardClosed && window.onAdRewardClosed(" + q(tag) + ");");
                }
                @Override public void onAdFailedToShowFullScreenContent(AdError e) {
                    loadRewarded();
                    rewardFailed(tag);
                }
            });
            ad.show(activity, item -> {
                earned[0] = true;
                grant(tag);
                js.call("window.onAdReward && window.onAdReward(" + q(tag) + ");");
            });
        } catch (Throwable t) {
            loadRewarded();
            rewardFailed(tag);
        }
    }

    private void rewardFailed(String tag) {
        js.call("window.onAdRewardFailed && window.onAdRewardFailed(" + q(tag) + ");");
    }

    /** Награды хранит нативная часть: их не подделать правкой страницы. */
    private void grant(String tag) {
        if ("custom_sounds".equals(tag)) unlockCustomSounds();
    }

    /* ================= Свои звуки ================= */

    /** Есть ли разовый пропуск на новый свой звук (за досмотренный ролик или когда ролика нет).
     *  23.12.2026: каждый новый звук — за ролик; уже выбранные звуки играют без рекламы. */
    boolean customSoundsUnlocked() { return prefs().getBoolean(K_SOUNDS, false); }

    void unlockCustomSounds() { prefs().edit().putBoolean(K_SOUNDS, true).apply(); }

    /** Звук сохранён — пропуск израсходован. */
    void consumeSoundPass() { prefs().edit().putBoolean(K_SOUNDS, false).apply(); }

    private static String q(String s) {
        return "'" + (s == null ? "" : s.replace("\\", "").replace("'", "").replace("\n", " ").replace("\r", " ")) + "'";
    }
}
