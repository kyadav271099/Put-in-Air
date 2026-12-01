package com.putair.putair

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Fast local disk + LRU memory cache for Browser Home Screen favorite icons.
 * Icons are stored strictly under `filesDir/favicons/<sha256_host>.png` so Home Screen
 * tiles render instantaneously at 120fps with zero network lag on recomposition.
 */
object FaviconCache {
    private val memoryCache = LruCache<String, ImageBitmap>(64)

    fun fileForUrl(context: Context, url: String): File {
        val dir = File(context.filesDir, "favicons").apply { mkdirs() }
        val host = NativeBridge.normalizeHost(url).ifEmpty { url.trim().lowercase() }
        val hash = sha256Short(host)
        return File(dir, "$hash.png")
    }

    fun getCachedImageBitmap(iconPath: String): ImageBitmap? {
        if (iconPath.isBlank()) return null
        memoryCache.get(iconPath)?.let { return it }
        val file = File(iconPath)
        if (!file.exists() || file.length() < 32L) return null
        val decoded = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() ?: return null
        val img = decoded.asImageBitmap()
        memoryCache.put(iconPath, img)
        return img
    }

    fun invalidate(iconPath: String) {
        memoryCache.remove(iconPath)
    }

    /**
     * Immediately persists a live Bitmap provided by `WebChromeClient.onReceivedIcon`.
     */
    fun saveBitmapForUrl(context: Context, pageUrl: String, bitmap: Bitmap): String? {
        return runCatching {
            val dest = fileForUrl(context, pageUrl)
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 92, out)
                out.flush()
            }
            if (tmp.renameTo(dest)) {
                memoryCache.put(dest.absolutePath, bitmap.asImageBitmap())
                dest.absolutePath
            } else {
                tmp.delete()
                null
            }
        }.getOrNull()
    }

    /**
     * Lightweight JVM fallback fetcher ONLY invoked when native `libputair_rust.so`
     * isn't bundled yet in preview builds; in native builds Rust `reqwest` handles
     * Tor-aware `<link rel="apple-touch-icon">` + `/favicon.ico` fetching directly.
     */
    fun fetchPreviewFavicon(context: Context, pageUrl: String, destFile: File): String? {
        return runCatching {
            val base = URL(pageUrl)
            if (base.host.lowercase().endsWith(".onion")) return null
            val faviconUrl = URL(base.protocol, base.host, base.port, "/favicon.ico")
            val conn = (faviconUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 8000
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode !in 200..299) return null
                val ct = conn.contentType.orEmpty().lowercase()
                if (ct.contains("text/html")) return null
                val bytes = conn.inputStream.use { it.readBytes() }
                if (bytes.size !in 32..(512 * 1024)) return null
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
                saveBitmapForUrl(context, pageUrl, decoded)
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }
}
