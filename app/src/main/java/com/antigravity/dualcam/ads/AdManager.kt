package com.antigravity.dualcam.ads

import android.app.Activity
import android.content.Context
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import com.antigravity.dualcam.R
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdLoader
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.android.gms.ads.nativead.NativeAd
import com.google.android.gms.ads.nativead.NativeAdView
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback

/**
 * Centralized Google AdMob manager (Banner, Interstitial, Rewarded) with
 * frequency capping so camera capture flows are never interrupted.
 */
object AdManager {
    private const val TAG = "DualCamAdManager"
    const val INTERSTITIAL_COOLDOWN_MS = 90_000L

    @Volatile
    private var initialized = false
    private var interstitialAd: InterstitialAd? = null
    private var rewardedAd: RewardedAd? = null
    private var lastInterstitialShownAt = 0L

    fun initialize(context: Context) {
        if (initialized) return
        try {
            MobileAds.initialize(context.applicationContext) {
                initialized = true
                preloadInterstitial(context.applicationContext)
                preloadRewarded(context.applicationContext)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "MobileAds init skipped: ${t.message}")
        }
    }

    fun attachBanner(activity: Activity, container: ViewGroup): AdView? {
        return try {
            val adView = AdView(activity).apply {
                setAdSize(AdSize.BANNER)
                adUnitId = activity.getString(R.string.admob_banner_ad_unit_id)
            }
            container.removeAllViews()
            container.addView(adView)
            adView.loadAd(AdRequest.Builder().build())
            adView
        } catch (t: Throwable) {
            Log.w(TAG, "Banner attach failed: ${t.message}")
            null
        }
    }

    fun preloadInterstitial(context: Context) {
        try {
            val unitId = context.getString(R.string.admob_interstitial_ad_unit_id)
            InterstitialAd.load(
                context.applicationContext,
                unitId,
                AdRequest.Builder().build(),
                object : InterstitialAdLoadCallback() {
                    override fun onAdLoaded(ad: InterstitialAd) {
                        interstitialAd = ad
                    }

                    override fun onAdFailedToLoad(err: LoadAdError) {
                        interstitialAd = null
                    }
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Interstitial preload failed: ${t.message}")
        }
    }

    fun canShowInterstitial(nowMs: Long = System.currentTimeMillis()): Boolean {
        return (nowMs - lastInterstitialShownAt) >= INTERSTITIAL_COOLDOWN_MS
    }

    fun showInterstitialIfReady(activity: Activity, onComplete: () -> Unit = {}) {
        val ad = interstitialAd
        val now = System.currentTimeMillis()
        if (ad == null || !canShowInterstitial(now)) {
            if (ad == null) preloadInterstitial(activity)
            onComplete()
            return
        }
        interstitialAd = null
        lastInterstitialShownAt = now
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                preloadInterstitial(activity)
                onComplete()
            }

            override fun onAdFailedToShowFullScreenContent(err: com.google.android.gms.ads.AdError) {
                preloadInterstitial(activity)
                onComplete()
            }
        }
        ad.show(activity)
    }

    fun preloadRewarded(context: Context) {
        try {
            val unitId = context.getString(R.string.admob_rewarded_ad_unit_id)
            RewardedAd.load(
                context.applicationContext,
                unitId,
                AdRequest.Builder().build(),
                object : RewardedAdLoadCallback() {
                    override fun onAdLoaded(ad: RewardedAd) {
                        rewardedAd = ad
                    }

                    override fun onAdFailedToLoad(err: LoadAdError) {
                        rewardedAd = null
                    }
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Rewarded preload failed: ${t.message}")
        }
    }

    fun showRewardedIfReady(activity: Activity, onRewarded: () -> Unit, onFallback: () -> Unit = {}) {
        val ad = rewardedAd
        if (ad == null) {
            preloadRewarded(activity)
            onFallback()
            return
        }
        rewardedAd = null
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                preloadRewarded(activity)
            }
        }
        ad.show(activity) { onRewarded() }
    }

    /**
     * Loads a Google AdMob Native Advanced ad into [container] and notifies [onLoaded]
     * so the host Activity can release the [NativeAd] in onDestroy().
     */
    fun loadNativeAd(
        activity: Activity,
        container: ViewGroup,
        onLoaded: (NativeAd) -> Unit = {}
    ) {
        try {
            val unitId = activity.getString(R.string.admob_native_ad_unit_id)
            val adLoader = AdLoader.Builder(activity, unitId)
                .forNativeAd { nativeAd ->
                    if (activity.isDestroyed || activity.isFinishing) {
                        nativeAd.destroy()
                        return@forNativeAd
                    }
                    val adView = LayoutInflater.from(activity)
                        .inflate(R.layout.layout_native_ad, container, false) as NativeAdView
                    val headlineView = adView.findViewById<TextView>(R.id.ad_headline)
                    val bodyView = adView.findViewById<TextView>(R.id.ad_body)
                    val ctaView = adView.findViewById<Button>(R.id.ad_call_to_action)
                    val iconView = adView.findViewById<ImageView>(R.id.ad_app_icon)

                    adView.headlineView = headlineView
                    adView.bodyView = bodyView
                    adView.callToActionView = ctaView
                    adView.iconView = iconView

                    headlineView.text = nativeAd.headline ?: ""
                    if (nativeAd.body != null) {
                        bodyView.visibility = View.VISIBLE
                        bodyView.text = nativeAd.body
                    } else {
                        bodyView.visibility = View.GONE
                    }
                    if (nativeAd.callToAction != null) {
                        ctaView.visibility = View.VISIBLE
                        ctaView.text = nativeAd.callToAction
                    } else {
                        ctaView.visibility = View.INVISIBLE
                    }
                    if (nativeAd.icon != null) {
                        iconView.visibility = View.VISIBLE
                        iconView.setImageDrawable(nativeAd.icon?.drawable)
                    } else {
                        iconView.visibility = View.GONE
                    }

                    adView.setNativeAd(nativeAd)
                    container.removeAllViews()
                    container.addView(adView)
                    container.visibility = View.VISIBLE
                    onLoaded(nativeAd)
                }
                .withAdListener(object : AdListener() {
                    override fun onAdFailedToLoad(err: LoadAdError) {
                        Log.w(TAG, "Native ad failed: ${err.message}")
                        container.visibility = View.GONE
                    }
                })
                .build()
            adLoader.loadAd(AdRequest.Builder().build())
        } catch (t: Throwable) {
            Log.w(TAG, "Native ad load skipped: ${t.message}")
            container.visibility = View.GONE
        }
    }
}
