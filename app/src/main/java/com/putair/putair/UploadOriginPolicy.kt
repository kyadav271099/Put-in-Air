package com.putair.putair

/**
 * What a web page may ask the native upload engine to do. The page is untrusted, so these
 * rules mirror what the browser itself would allow. Pure Kotlin so it can be unit tested.
 */
object UploadOriginPolicy {
    private val METHODS = setOf("POST", "PUT", "PATCH")
    private val HEADERS_SET_BY_APP =
        setOf("cookie", "cookie2", "origin", "referer", "host", "content-length", "connection")
    private val URL_PATTERN = Regex("^(https?)://([A-Za-z0-9._\\-]+|\\[[0-9A-Fa-f:.]+])(:\\d{1,5})?([/?#].*)?$", RegexOption.IGNORE_CASE)

    data class Target(val scheme: String, val host: String, val origin: String)

    fun parse(url: String?): Target? {
        // Spaces, control characters and backslashes are read differently by different URL parsers.
        if (url == null || url.any { it <= ' ' || it == '\\' }) return null
        val match = URL_PATTERN.matchEntire(url) ?: return null
        val scheme = match.groupValues[1].lowercase()
        val host = match.groupValues[2].lowercase().trimEnd('.')
        val port = match.groupValues[3].removePrefix(":").toIntOrNull()
        val defaultPort = if (scheme == "https") 443 else 80
        val suffix = if (port == null || port == defaultPort) "" else ":$port"
        return Target(scheme, host, "$scheme://$host$suffix")
    }

    fun originOf(url: String?): String? = parse(url)?.origin

    fun isAllowedHeader(name: String): Boolean {
        val lower = name.lowercase()
        return lower !in HEADERS_SET_BY_APP && !lower.startsWith("proxy-") && !lower.startsWith("sec-")
    }

    /** Returns null if the request is refused, otherwise whether cookies may be attached. */
    fun cookiesAllowed(pageOrigin: String, targetUrl: String, method: String): Boolean? {
        val page = parse(pageOrigin) ?: return null
        val target = parse(targetUrl) ?: return null
        if (method.uppercase() !in METHODS) return null
        if (page.origin == target.origin) return true
        if (isLocalNetwork(target.host)) return null
        if (page.scheme == "https" && target.scheme != "https") return null
        val base = page.host.removePrefix("www.")
        return base.contains('.') && (target.host == base || target.host.endsWith(".$base"))
    }

    /** The browser's CORS rule: may this page read the reply? */
    fun canReadReply(pageOrigin: String, targetUrl: String, sentCookies: Boolean, allowOrigin: String): Boolean {
        if (originOf(targetUrl) == pageOrigin) return true
        if (allowOrigin == pageOrigin) return true
        return !sentCookies && allowOrigin == "*"
    }

    private fun isLocalNetwork(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
        if (host.startsWith("[")) {
            val ip = host.removeSurrounding("[", "]")
            return ip.startsWith("::") || ip.startsWith("fc") || ip.startsWith("fd") || ip.startsWith("fe8") ||
                ip.startsWith("fe9") || ip.startsWith("fea") || ip.startsWith("feb")
        }
        val last = host.substringAfterLast('.')
        val looksNumeric = last.all { it.isDigit() } || last.startsWith("0x")
        if (!looksNumeric) return false
        // Only plain dotted addresses are accepted; shortened or hex forms are refused.
        val parts = host.split('.')
        if (parts.size != 4) return true
        val n = parts.map { p ->
            if (p.length > 1 && p.startsWith("0")) return true
            p.toIntOrNull()?.takeIf { it in 0..255 } ?: return true
        }
        return n[0] == 0 || n[0] == 10 || n[0] == 127 ||
            (n[0] == 100 && n[1] in 64..127) ||
            (n[0] == 169 && n[1] == 254) ||
            (n[0] == 172 && n[1] in 16..31) ||
            (n[0] == 192 && n[1] == 168)
    }
}
