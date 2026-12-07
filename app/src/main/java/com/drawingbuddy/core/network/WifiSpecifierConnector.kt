package com.drawingbuddy.core.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import androidx.annotation.RequiresApi
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

data class HotspotLink(
    val network: Network,
    val gatewayIpv4: String?,
)

@Singleton
class WifiSpecifierConnector @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    private var activeCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var activeNetwork: Network? = null
    @Volatile private var activeSsid: String? = null
    @Volatile private var activePassword: String? = null
    @Volatile private var activeWpa3: Boolean = false
    @Volatile private var activeOnLost: (() -> Unit)? = null

    suspend fun ensureConnected(
        ssid: String,
        password: String,
        wpa3: Boolean = false,
        onNetworkLost: () -> Unit,
    ): HotspotLink {
        val existing = activeNetwork
        if (existing != null &&
            activeSsid == ssid &&
            activePassword == password &&
            activeWpa3 == wpa3
        ) {
            val props = runCatching { connectivityManager.getLinkProperties(existing) }.getOrNull()
            if (hasUsableIpv4(props)) {
                activeOnLost = onNetworkLost
                runCatching { connectivityManager.bindProcessToNetwork(existing) }
                return HotspotLink(
                    network = existing,
                    gatewayIpv4 = extractGatewayIpv4(props),
                )
            }
            disconnect()
        }
        return connect(ssid, password, wpa3, onNetworkLost)
    }

    suspend fun connect(
        ssid: String,
        password: String,
        wpa3: Boolean = false,
        onNetworkLost: () -> Unit,
    ): HotspotLink {
        disconnect()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw UnsupportedOperationException("WifiNetworkSpecifier requires Android 10 (API 29) or higher")
        }
        return connectApi29(ssid, password, wpa3, onNetworkLost)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun connectApi29(
        ssid: String,
        password: String,
        wpa3: Boolean,
        onNetworkLost: () -> Unit,
    ): HotspotLink = suspendCancellableCoroutine { cont ->
        activeSsid = ssid
        activePassword = password
        activeWpa3 = wpa3
        activeOnLost = onNetworkLost

        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .apply {
                if (wpa3) {
                    setWpa3Passphrase(password)
                } else {
                    setWpa2Passphrase(password)
                }
            }
            .build()

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var fallbackRunnable: Runnable? = null

        val callback = object : ConnectivityManager.NetworkCallback() {
            private fun finishIfReady(
                network: Network,
                linkProperties: android.net.LinkProperties? = null,
            ) {
                if (activeCallback !== this || !cont.isActive) return
                fallbackRunnable?.let { mainHandler.removeCallbacks(it) }
                fallbackRunnable = null
                activeNetwork = network
                runCatching { connectivityManager.bindProcessToNetwork(network) }
                val resolvedProps = linkProperties
                    ?: runCatching { connectivityManager.getLinkProperties(network) }.getOrNull()
                if (cont.isActive) {
                    cont.resume(
                        HotspotLink(
                            network = network,
                            gatewayIpv4 = extractGatewayIpv4(resolvedProps),
                        ),
                    )
                }
            }

            override fun onAvailable(network: Network) {
                if (activeCallback !== this) return
                val props = runCatching { connectivityManager.getLinkProperties(network) }.getOrNull()
                if (isLinkReady(props)) {
                    finishIfReady(network, props)
                    return
                }
                fallbackRunnable?.let { mainHandler.removeCallbacks(it) }
                val fallback = Runnable {
                    if (activeCallback === this && cont.isActive) {
                        finishIfReady(network)
                    }
                }
                fallbackRunnable = fallback
                mainHandler.postDelayed(fallback, LINK_PROPERTIES_WAIT_MS)
            }

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: android.net.LinkProperties,
            ) {
                if (activeCallback !== this) return
                if (isLinkReady(linkProperties)) {
                    finishIfReady(network, linkProperties)
                }
            }

            override fun onUnavailable() {
                fallbackRunnable?.let { mainHandler.removeCallbacks(it) }
                fallbackRunnable = null
                if (activeCallback !== this) return
                activeCallback = null
                activeNetwork = null
                runCatching { connectivityManager.bindProcessToNetwork(null) }
                if (cont.isActive) {
                    cont.resumeWithException(IOException("Unable to join hotspot $ssid"))
                }
            }

            override fun onLost(network: Network) {
                fallbackRunnable?.let { mainHandler.removeCallbacks(it) }
                fallbackRunnable = null
                if (activeCallback !== this && activeNetwork !== network) return
                if (activeNetwork == network) {
                    activeNetwork = null
                }
                runCatching { connectivityManager.bindProcessToNetwork(null) }
                if (cont.isActive && activeCallback === this) {
                    activeCallback = null
                    cont.resumeWithException(IOException("Hotspot connection lost"))
                } else {
                    activeOnLost?.invoke()
                }
            }
        }

        activeCallback = callback
        cont.invokeOnCancellation {
            fallbackRunnable?.let { mainHandler.removeCallbacks(it) }
            fallbackRunnable = null
            if (activeCallback === callback && activeNetwork == null) {
                disconnect()
            }
        }

        try {
            // Omit finite requestNetwork timeout so Android's companion chooser sheet is never
            // prematurely cancelled while waiting for user approval or WPA2/DHCP setup.
            connectivityManager.requestNetwork(request, callback)
        } catch (e: Exception) {
            fallbackRunnable?.let { mainHandler.removeCallbacks(it) }
            fallbackRunnable = null
            if (activeCallback === callback) {
                activeCallback = null
                activeNetwork = null
            }
            if (cont.isActive) cont.resumeWithException(e)
        }
    }

    fun hasLocalNetworkPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            PackageManager.PERMISSION_GRANTED

    fun rebindProcessToActiveNetwork() {
        val network = activeNetwork ?: return
        runCatching { connectivityManager.bindProcessToNetwork(network) }
    }

    fun disconnect() {
        val cb = activeCallback
        activeCallback = null
        activeNetwork = null
        activeSsid = null
        activePassword = null
        activeWpa3 = false
        activeOnLost = null
        if (cb != null) {
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        runCatching { connectivityManager.bindProcessToNetwork(null) }
    }

    private fun isLinkReady(linkProperties: android.net.LinkProperties?): Boolean {
        return hasUsableIpv4(linkProperties) && extractGatewayIpv4(linkProperties) != null
    }

    private fun extractGatewayIpv4(linkProperties: android.net.LinkProperties?): String? {
        if (linkProperties == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dhcp = linkProperties.dhcpServerAddress
                ?.takeIf { !it.isLoopbackAddress && !it.isAnyLocalAddress }
                ?.hostAddress
            if (dhcp != null) return dhcp
        }
        return linkProperties.routes.firstNotNullOfOrNull { route ->
            (route.gateway as? java.net.Inet4Address)
                ?.takeIf { !it.isLoopbackAddress && !it.isAnyLocalAddress }
                ?.hostAddress
        }
    }

    private fun hasUsableIpv4(linkProperties: android.net.LinkProperties?): Boolean {
        if (linkProperties == null) return false
        return linkProperties.linkAddresses.any { addr ->
            val inet = addr.address
            inet is java.net.Inet4Address && !inet.isLoopbackAddress
        }
    }

    companion object {
        private const val LINK_PROPERTIES_WAIT_MS = 2_500L
    }
}
