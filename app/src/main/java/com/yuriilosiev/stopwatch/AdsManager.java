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
    private static final String K_SOUNDS = "custom_sounds_unlocked";
    private static final long MIN_INTER_GAP_MS = 15L * 60 * 1000;

    interface Js { void call(String script); }

    private final Activity activity;
    private final FrameLayout bannerBox;
    private final Js js;
    private final AtomicBoolean started = new AtomicBoolean(false);

    private ConsentInformation consent;
    private volatile boolean ready = false;
    private AdView banner;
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

    boolean isTestMode() {
        boolean debuggable = (activity.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        return debuggable || prefs().getBoolean(K_TEST, false);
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
    String debugLog() {
        synchronized (log) { return android.text.TextUtils.join("\n", log); }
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

    void setBanner(boolean show) {
        dbg("setBanner " + show + " ready=" + ready);
        bannerWanted = show;
        if (!show) { hideBanner(); return; }
        if (ready) showBannerNow();
    }

    private void showBannerNow() {
        try {
            if (banner == null) {
                banner = new AdView(activity);
                banner.setAdUnitId(id(BANNER_ID, TEST_BANNER));
                banner.setAdSize(adaptiveSize());
                banner.setAdListener(new AdListener() {
                    @Override public void onAdLoaded() {
                        bannerBox.post(() -> dbg("banner loaded, box vis=" + bannerBox.getVisibility()
                                + " h=" + bannerBox.getHeight() + " padB=" + bannerBox.getPaddingBottom()
                                + " banner h=" + banner.getHeight()));
                    }
                    @Override public void onAdFailedToLoad(LoadAdError e) {
                        dbg("banner err " + e.getCode() + " " + e.getMessage());
                    }
                });
                bannerBox.removeAllViews();
                bannerBox.addView(banner);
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
                            interLoading = false;
                            inter = ad;
                        }
                        @Override public void onAdFailedToLoad(LoadAdError e) {
                            dbg("interstitial err " + e.getCode() + " " + e.getMessage());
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
                            rewardedLoading = false;
                            rewarded = ad;
                            if (pendingRewardTag != null) {
                                String tag = pendingRewardTag;
                                pendingRewardTag = null;
                                showRewarded(tag);
                            }
                        }
                        @Override public void onAdFailedToLoad(LoadAdError e) {
                            dbg("rewarded err " + e.getCode() + " " + e.getMessage());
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

    /** Открыты ли свои звуки. Кто уже поставил свой звук до рекламы — открыто навсегда. */
    boolean customSoundsUnlocked() {
        if (prefs().getBoolean(K_SOUNDS, false)) return true;
        for (int i = 1; i <= 3; i++) {
            String name = SoundPlayer.customName(activity, String.valueOf(i));
            if (name != null && !name.isEmpty()) { unlockCustomSounds(); return true; }
        }
        return false;
    }

    void unlockCustomSounds() { prefs().edit().putBoolean(K_SOUNDS, true).apply(); }

    private static String q(String s) {
        return "'" + (s == null ? "" : s.replace("\\", "").replace("'", "").replace("\n", " ").replace("\r", " ")) + "'";
    }
}
