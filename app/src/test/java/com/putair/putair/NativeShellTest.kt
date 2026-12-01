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
}
