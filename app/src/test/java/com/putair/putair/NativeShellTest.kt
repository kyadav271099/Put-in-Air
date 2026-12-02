package com.putair.putair

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeShellTest {

    @Test
    fun `adblockCheck blocks ads and allowlists CAPTCHA challenge domains`() {
        val adRes = NativeBridge.adblockCheck(
            url = "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
            sourceUrl = "https://example.com",
            requestType = "script"
        )
        assertTrue(adRes.matched)

        val captchaRes = NativeBridge.adblockCheck(
            url = "https://challenges.cloudflare.com/turnstile/v0/api.js",
            sourceUrl = "https://example.com",
            requestType = "script"
        )
        assertFalse(captchaRes.matched)
        assertEquals("captcha_challenge_allowlist", captchaRes.allowlistedReason)
    }

    @Test
    fun `upload record progress fraction clamps cleanly`() {
        val rec = UploadRecord(
            id = "u_1",
            fileName = "archive.tar.zst",
            targetUrl = "https://upload.example.com",
            totalBytes = 1000L,
            uploadedBytes = 500L
        )
        assertEquals(0.5f, rec.progressFraction, 0.001f)
    }

    @Test
    fun `format helpers render human readable telemetry`() {
        assertEquals("1.0 KB", formatBytes(1024))
        assertEquals("1.00 MB/s", formatSpeed(1024 * 1024))
        assertEquals("1m 30s", formatEta(90))
    }

    @Test
    fun `normalizeHost strips scheme port path and www prefix consistently`() {
        assertEquals("spacebyte.in", NativeBridge.normalizeHost("https://www.SpaceByte.in:443/upload?token=1"))
        assertEquals("spacebyte.in", NativeBridge.normalizeHost("WWW.SPACEBYTE.IN/files"))
        assertEquals("example.onion", NativeBridge.normalizeHost("http://example.onion:8080/"))
        assertEquals("", NativeBridge.normalizeHost("   "))
    }

    @Test
    fun `per-site adblock toggle disables network and cosmetic blocking until re-enabled`() {
        val siteUrl = "https://www.spacebyte.in/upload"
        try {
            NativeBridge.setSiteAdblock(siteUrl, false)
            assertFalse(NativeBridge.isSiteAdblockEnabled("https://spacebyte.in"))

            val netDecision = NativeBridge.adblockCheck(
                url = "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
                sourceUrl = siteUrl,
                requestType = "script"
            )
            assertFalse(netDecision.matched)
            assertEquals("site_adblock_disabled_by_user", netDecision.allowlistedReason)

            val cosmetic = NativeBridge.adblockCosmetic(siteUrl)
            assertTrue(cosmetic.hideSelectors.isEmpty())
            assertTrue(cosmetic.injectedScript.isEmpty())

            // Re-enable and verify protection resumes
            NativeBridge.setSiteAdblock("spacebyte.in", true)
            assertTrue(NativeBridge.isSiteAdblockEnabled(siteUrl))
            val resumedDecision = NativeBridge.adblockCheck(
                url = "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
                sourceUrl = siteUrl,
                requestType = "script"
            )
            assertTrue(resumedDecision.matched)
        } finally {
            NativeBridge.setSiteAdblock(siteUrl, true)
        }
    }

    @Test
    fun `verifyNativeBridge never fakes PASS when native libraries are unavailable`() {
        val status = NativeBridge.verifyNativeBridge()
        assertFalse(status.isBound)
        assertTrue(!status.errorDetail.isNullOrBlank())
    }
}
