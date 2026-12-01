package com.putair.putair.tor

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.resume

private val Context.torDataStore: DataStore<Preferences> by preferencesDataStore(name = "put_in_air_tor_prefs")

enum class TorConnectionState {
    DIRECT,
    ORBOT_OFF,
    CONNECTING,
    TOR_CONNECTED,
    ORBOT_NOT_INSTALLED
}

data class OrbotProbeResult(
    val isOrbotInstalled: Boolean,
    val socks5Reachable: Boolean,
    val httpProxyReachable: Boolean
) {
    val isAnyProxyReady: Boolean
        get() = socks5Reachable || httpProxyReachable
}

class OrbotProxyManager(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isTorEnabled = MutableStateFlow(false)
    val isTorEnabled: StateFlow<Boolean> = _isTorEnabled.asStateFlow()

    private val _connectionState = MutableStateFlow(TorConnectionState.DIRECT)
    val connectionState: StateFlow<TorConnectionState> = _connectionState.asStateFlow()

    private val _activeProxyEndpoint = MutableStateFlow<String?>(null)
    val activeProxyEndpoint: StateFlow<String?> = _activeProxyEndpoint.asStateFlow()

    private val _webViewProxyApplied = MutableStateFlow(false)
    val webViewProxyApplied: StateFlow<Boolean> = _webViewProxyApplied.asStateFlow()

    init {
        scope.launch {
            val savedTorEnabled = runCatching {
                context.torDataStore.data.first()[KEY_TOR_ENABLED] ?: false
            }.getOrDefault(false)
            if (savedTorEnabled) {
                setTorEnabled(true)
            } else {
                _isTorEnabled.value = false
                _connectionState.value = TorConnectionState.DIRECT
                clearWebViewProxyOverride()
            }
        }
    }

    fun isOrbotInstalled(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    ORBOT_PACKAGE_NAME,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(ORBOT_PACKAGE_NAME, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    suspend fun probeOrbotPorts(timeoutMs: Int = 1200): OrbotProbeResult = withContext(Dispatchers.IO) {
        val installed = isOrbotInstalled()
        val socksReady = isLocalPortOpen(LOCAL_PROXY_HOST, ORBOT_SOCKS5_PORT, timeoutMs)
        val httpReady = isLocalPortOpen(LOCAL_PROXY_HOST, ORBOT_HTTP_PORT, timeoutMs)
        OrbotProbeResult(
            isOrbotInstalled = installed,
            socks5Reachable = socksReady,
            httpProxyReachable = httpReady
        )
    }

    private fun isLocalPortOpen(host: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun requestOrbotStart(): Boolean {
        return try {
            val intent = Intent(ACTION_START_ORBOT).apply {
                setPackage(ORBOT_PACKAGE_NAME)
                putExtra(EXTRA_PACKAGE_NAME, context.packageName)
            }
            context.sendBroadcast(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Unable to broadcast Orbot start intent", e)
            false
        }
    }

    fun buildLaunchOrbotIntent(): Intent? {
        return context.packageManager.getLaunchIntentForPackage(ORBOT_PACKAGE_NAME)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildInstallOrbotIntent(): Intent {
        return Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://play.google.com/store/apps/details?id=$ORBOT_PACKAGE_NAME")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    suspend fun setTorEnabled(enabled: Boolean): TorConnectionState {
        _isTorEnabled.value = enabled
        runCatching {
            context.torDataStore.edit { prefs ->
                prefs[KEY_TOR_ENABLED] = enabled
            }
        }

        if (!enabled) {
            _activeProxyEndpoint.value = null
            clearWebViewProxyOverride()
            _connectionState.value = TorConnectionState.DIRECT
            return TorConnectionState.DIRECT
        }

        return ensureTorConnectedAndApplyProxy(triggerOrbotIfNeeded = true)
    }

    suspend fun ensureTorConnectedAndApplyProxy(
        triggerOrbotIfNeeded: Boolean = true,
        waitAttempts: Int = 5
    ): TorConnectionState {
        if (!_isTorEnabled.value) {
            _connectionState.value = TorConnectionState.DIRECT
            clearWebViewProxyOverride()
            return TorConnectionState.DIRECT
        }

        _connectionState.value = TorConnectionState.CONNECTING

        var probe = probeOrbotPorts()
        if (!probe.isOrbotInstalled && !probe.isAnyProxyReady) {
            // Even if Orbot package isn't found, a local Tor daemon could still listen on 9050/8118.
            // If neither is present, report ORBOT_NOT_INSTALLED clearly.
            clearWebViewProxyOverride()
            _activeProxyEndpoint.value = null
            _connectionState.value = TorConnectionState.ORBOT_NOT_INSTALLED
            return TorConnectionState.ORBOT_NOT_INSTALLED
        }

        if (!probe.isAnyProxyReady && triggerOrbotIfNeeded && probe.isOrbotInstalled) {
            requestOrbotStart()
            repeat(waitAttempts) {
                delay(1200L)
                probe = probeOrbotPorts()
                if (probe.isAnyProxyReady) return@repeat
            }
        }

        if (probe.isAnyProxyReady) {
            val proxyRule = if (probe.socks5Reachable) {
                "socks5://$LOCAL_PROXY_HOST:$ORBOT_SOCKS5_PORT"
            } else {
                "http://$LOCAL_PROXY_HOST:$ORBOT_HTTP_PORT"
            }
            _activeProxyEndpoint.value = proxyRule
            applyWebViewProxyOverride(
                socksAvailable = probe.socks5Reachable,
                httpAvailable = probe.httpProxyReachable
            )
            _connectionState.value = TorConnectionState.TOR_CONNECTED
            return TorConnectionState.TOR_CONNECTED
        } else {
            _activeProxyEndpoint.value = null
            clearWebViewProxyOverride()
            _connectionState.value = TorConnectionState.ORBOT_OFF
            return TorConnectionState.ORBOT_OFF
        }
    }

    suspend fun refreshStatus(): TorConnectionState {
        if (!_isTorEnabled.value) {
            _connectionState.value = TorConnectionState.DIRECT
            return TorConnectionState.DIRECT
        }
        return ensureTorConnectedAndApplyProxy(triggerOrbotIfNeeded = false, waitAttempts = 0)
    }

    suspend fun applyWebViewProxyOverride(
        socksAvailable: Boolean,
        httpAvailable: Boolean
    ): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            Log.w(TAG, "WebViewFeature.PROXY_OVERRIDE is not supported on this WebView version")
            _webViewProxyApplied.value = false
            return false
        }

        val builder = ProxyConfig.Builder()
        if (socksAvailable) {
            builder.addProxyRule("socks5://$LOCAL_PROXY_HOST:$ORBOT_SOCKS5_PORT")
        }
        if (httpAvailable) {
            builder.addProxyRule("http://$LOCAL_PROXY_HOST:$ORBOT_HTTP_PORT")
        }
        if (!socksAvailable && !httpAvailable) {
            builder.addProxyRule("socks5://$LOCAL_PROXY_HOST:$ORBOT_SOCKS5_PORT")
            builder.addProxyRule("http://$LOCAL_PROXY_HOST:$ORBOT_HTTP_PORT")
        }
        val proxyConfig = builder.build()

        return suspendCancellableCoroutine { continuation ->
            try {
                ProxyController.getInstance().setProxyOverride(
                    proxyConfig,
                    ContextCompat.getMainExecutor(context)
                ) {
                    _webViewProxyApplied.value = true
                    if (continuation.isActive) continuation.resume(true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to apply WebView proxy override", e)
                _webViewProxyApplied.value = false
                if (continuation.isActive) continuation.resume(false)
            }
        }
    }

    suspend fun clearWebViewProxyOverride(): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            _webViewProxyApplied.value = false
            return false
        }
        return suspendCancellableCoroutine { continuation ->
            try {
                ProxyController.getInstance().clearProxyOverride(
                    ContextCompat.getMainExecutor(context)
                ) {
                    _webViewProxyApplied.value = false
                    if (continuation.isActive) continuation.resume(true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to clear WebView proxy override", e)
                _webViewProxyApplied.value = false
                if (continuation.isActive) continuation.resume(false)
            }
        }
    }

    /**
     * Builds an OkHttpClient configured either for zero-leak Tor SOCKS5/HTTP routing
     * (never resolving .onion hostnames locally) or Direct Wi-Fi/Mobile Data with zero proxy overhead.
     */
    suspend fun buildUploadHttpClient(
        useTor: Boolean,
        forceHttp1: Boolean
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(if (useTor) 45L else 25L, TimeUnit.SECONDS)
            .writeTimeout(60L, TimeUnit.SECONDS)
            .readTimeout(60L, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false) // Managed explicitly by UploadInspectorAndFixer

        if (forceHttp1) {
            builder.protocols(listOf(Protocol.HTTP_1_1))
        }

        if (useTor) {
            val probe = probeOrbotPorts()
            if (probe.socks5Reachable || !probe.httpProxyReachable) {
                val socksProxy = Proxy(
                    Proxy.Type.SOCKS,
                    InetSocketAddress(LOCAL_PROXY_HOST, ORBOT_SOCKS5_PORT)
                )
                builder
                    .proxy(socksProxy)
                    .dns(TorNoLeakDns)
                    .socketFactory(TorSocks5SocketFactory(socksProxy))
            } else {
                val httpProxy = Proxy(
                    Proxy.Type.HTTP,
                    InetSocketAddress(LOCAL_PROXY_HOST, ORBOT_HTTP_PORT)
                )
                builder
                    .proxy(httpProxy)
                    .dns(TorNoLeakDns)
            }
        } else {
            builder
                .proxy(Proxy.NO_PROXY)
                .dns(Dns.SYSTEM)
        }

        return builder.build()
    }

    /**
     * Prevents local DNS lookups (and .onion DNS leaks) by returning a placeholder InetAddress
     * carrying the original unresolved hostname. Combined with [TorSocks5SocketFactory],
     * Java's SOCKS5 socket passes ATYP=DOMAINNAME directly to Orbot.
     */
    private object TorNoLeakDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return listOf(InetAddress.getByAddress(hostname, byteArrayOf(0, 0, 0, 0)))
        }
    }

    /**
     * Reflection-free SocketFactory that converts resolved placeholder endpoints back into
     * unresolved [InetSocketAddress] instances so SOCKS5 resolves hostnames (including .onion)
     * inside the Tor circuit rather than on the Android device.
     */
    private class TorSocks5SocketFactory(private val proxy: Proxy) : SocketFactory() {
        override fun createSocket(): Socket = UnresolvedSocksSocket(proxy)

        override fun createSocket(host: String, port: Int): Socket {
            return UnresolvedSocksSocket(proxy).apply {
                connect(InetSocketAddress.createUnresolved(host, port))
            }
        }

        override fun createSocket(
            host: String,
            port: Int,
            localHost: InetAddress?,
            localPort: Int
        ): Socket {
            return UnresolvedSocksSocket(proxy).apply {
                if (localHost != null) bind(InetSocketAddress(localHost, localPort))
                connect(InetSocketAddress.createUnresolved(host, port))
            }
        }

        override fun createSocket(host: InetAddress, port: Int): Socket {
            return UnresolvedSocksSocket(proxy).apply {
                connect(InetSocketAddress.createUnresolved(host.hostName, port))
            }
        }

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int
        ): Socket {
            return UnresolvedSocksSocket(proxy).apply {
                if (localAddress != null) bind(InetSocketAddress(localAddress, localPort))
                connect(InetSocketAddress.createUnresolved(address.hostName, port))
            }
        }

        private class UnresolvedSocksSocket(proxy: Proxy) : Socket(proxy) {
            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                val target = if (endpoint is InetSocketAddress) {
                    InetSocketAddress.createUnresolved(endpoint.hostString, endpoint.port)
                } else {
                    endpoint
                }
                super.connect(target, timeout)
            }
        }
    }

    companion object {
        private const val TAG = "OrbotProxyManager"
        const val ORBOT_PACKAGE_NAME = "org.torproject.android"
        const val ACTION_START_ORBOT = "org.torproject.android.intent.action.START"
        const val EXTRA_PACKAGE_NAME = "org.torproject.android.intent.extra.PACKAGE_NAME"
        const val LOCAL_PROXY_HOST = "127.0.0.1"
        const val ORBOT_SOCKS5_PORT = 9050
        const val ORBOT_HTTP_PORT = 8118

        private val KEY_TOR_ENABLED = booleanPreferencesKey("tor_mode_enabled")

        fun isOnionHost(urlOrHost: String): Boolean {
            val normalized = urlOrHost.lowercase().trim()
            val host = runCatching { Uri.parse(normalized).host ?: normalized }.getOrDefault(normalized)
            return host.endsWith(".onion")
        }
    }
}
