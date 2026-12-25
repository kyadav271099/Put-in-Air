package com.putair.putair

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadOriginPolicyTest {
    private val page = "https://www.example.com"
    private fun cookies(url: String, method: String = "POST") = UploadOriginPolicy.cookiesAllowed(page, url, method)

    @Test fun ownSiteAndSubdomainsGetCookies() {
        assertEquals(true, cookies("https://www.example.com/upload"))
        assertEquals(true, cookies("https://upload.example.com/f", "PUT"))
    }

    @Test fun otherSitesNeverGetCookies() {
        assertEquals(false, cookies("https://bank.test/account"))
        assertEquals(false, cookies("https://notexample.com/x"))
        assertEquals(false, cookies("https://example.com.evil.test/x"))
    }

    @Test fun readingAndTricksAreRefused() {
        assertNull(cookies("https://www.example.com/me", "GET"))
        assertNull(cookies("https://evil.test\\@www.example.com/"))
        assertNull(cookies("https://user@bank.test/"))
        assertNull(cookies("http://bank.test/"))
        assertNull(cookies("file:///etc/hosts"))
        listOf("localhost", "192.168.1.1", "10.0.0.2", "127.1", "2130706433", "0x7f.0.0.1", "[::1]").forEach {
            assertNull(it, cookies("https://$it/x"))
        }
    }

    @Test fun repliesFollowCors() {
        val other = "https://files.cdn.test/u"
        assertFalse(UploadOriginPolicy.canReadReply(page, other, false, ""))
        assertTrue(UploadOriginPolicy.canReadReply(page, other, false, "*"))
        assertFalse(UploadOriginPolicy.canReadReply(page, "https://api.example.com/u", true, "*"))
        assertTrue(UploadOriginPolicy.canReadReply(page, "$page/u", true, ""))
    }

    @Test fun pageCannotSetIdentityHeaders() {
        assertFalse(UploadOriginPolicy.isAllowedHeader("Cookie"))
        assertFalse(UploadOriginPolicy.isAllowedHeader("Origin"))
        assertTrue(UploadOriginPolicy.isAllowedHeader("Authorization"))
    }
}
