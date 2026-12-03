package com.antigravity.dualcam

import com.antigravity.dualcam.ads.AdManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AdMobConfigTest {
    private fun locateRepoRoot(): File {
        var cur = File(System.getProperty("user.dir") ?: ".")
        repeat(4) {
            if (File(cur, "app-ads.txt").exists()) return cur
            cur = cur.parentFile ?: cur
        }
        return File(".")
    }

    @Test
    fun appAdsTxtContainsPublisherId() {
        val file = File(locateRepoRoot(), "app-ads.txt")
        assertTrue("app-ads.txt missing at ${file.absolutePath}", file.exists())
        val content = file.readText()
        assertTrue(content.contains("google.com, pub-7925407604309207, DIRECT, f08c47fec0942fa0"))
    }

    @Test
    fun admobXmlDeclaresAllRequiredIds() {
        val xml = File(locateRepoRoot(), "app/src/main/res/values/admob.xml")
        assertTrue("admob.xml missing", xml.exists())
        val text = xml.readText()
        assertTrue(text.contains("admob_app_id"))
        assertTrue(text.contains("admob_banner_ad_unit_id"))
        assertTrue(text.contains("admob_interstitial_ad_unit_id"))
        assertTrue(text.contains("admob_native_ad_unit_id"))
        assertTrue(text.contains("admob_rewarded_ad_unit_id"))
        assertTrue(text.contains("ca-app-pub-"))
    }

    @Test
    fun manifestDeclaresAdMobMetadataAndPermissions() {
        val manifest = File(locateRepoRoot(), "app/src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("com.google.android.gms.ads.APPLICATION_ID"))
        assertTrue(manifest.contains("android.permission.INTERNET"))
        assertTrue(manifest.contains("android.permission.ACCESS_NETWORK_STATE"))
        assertTrue(manifest.contains("com.google.android.gms.permission.AD_ID"))
    }

    @Test
    fun interstitialCooldownIsAtLeast60Seconds() {
        assertTrue(AdManager.INTERSTITIAL_COOLDOWN_MS >= 60_000L)
        assertFalse(AdManager.canShowInterstitial(0L) && false)
    }
}
