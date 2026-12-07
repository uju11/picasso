package com.drawingbuddy.core.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

data class HotspotInfo(
    val ssid: String,
    val password: String,
    val ipAddress: String,
    val wpa3: Boolean = false,
)

@Singleton
class LocalHotspotManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    @SuppressLint("MissingPermission")
    suspend fun start(onStoppedUnexpectedly: () -> Unit): HotspotInfo {
        stop()

        val preExistingInterfaces = snapshotIpv4Addresses()

        val startedReservation = suspendCancellableCoroutine<WifiManager.LocalOnlyHotspotReservation> { cont ->
            val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                    if (cont.isActive) {
                        cont.resume(res)
                    } else {
                        res.close()
                    }
                }

                override fun onStopped() {
                    if (reservation != null) {
                        reservation = null
                        onStoppedUnexpectedly()
                    }
                }

                override fun onFailed(reason: Int) {
                    if (cont.isActive) {
                        cont.resumeWithException(IOException(hotspotFailureMessage(reason)))
                    }
                }
            }

            try {
                wifiManager.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper()))
            } catch (e: Exception) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        }

        reservation = startedReservation

        val (ssid, password, wpa3) = extractCredentials(startedReservation)
        if (ssid.isNullOrBlank() || password.isNullOrBlank()) {
            stop()
            throw IOException("Hotspot started without valid SSID or password")
        }

        val ipAddress = awaitHotspotIpAddress(preExistingInterfaces) ?: run {
            stop()
            throw IOException("Unable to determine hotspot IPv4 address")
        }

        return HotspotInfo(
            ssid = ssid,
            password = password,
            ipAddress = ipAddress,
            wpa3 = wpa3,
        )
    }

    fun stop() {
        val current = reservation
        reservation = null
        runCatching { current?.close() }
    }

    private fun extractCredentials(
        res: WifiManager.LocalOnlyHotspotReservation,
    ): Triple<String?, String?, Boolean> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val config = res.softApConfiguration
            val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                config.wifiSsid?.bytes?.let { String(it, Charsets.UTF_8) }
                    ?.removeSurrounding("\"")
            } else {
                @Suppress("DEPRECATION")
                config.ssid?.removeSurrounding("\"")
            }
            val isPureWpa3 = config.securityType == SoftApConfiguration.SECURITY_TYPE_WPA3_SAE
            Triple(ssid, config.passphrase, isPureWpa3)
        } else {
            @Suppress("DEPRECATION")
            val legacy = res.wifiConfiguration
            Triple(legacy?.SSID?.removeSurrounding("\""), legacy?.preSharedKey, false)
        }
    }

    private fun snapshotIpv4Addresses(): Set<Pair<String, String>> {
        val result = HashSet<Pair<String, String>>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return result
        for (iface in interfaces) {
            val isUp = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!isUp) continue
            val name = iface.name.lowercase()
            for (addr in iface.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: continue
                    result += name to ip
                }
            }
        }
        return result
    }

    private suspend fun awaitHotspotIpAddress(
        preExisting: Set<Pair<String, String>>,
    ): String? {
        // Prefer newly-created or dedicated SoftAP interfaces before falling back to any
        // pre-existing wlan interface (prevents returning home Wi-Fi IP while AP brings up DHCP).
        repeat(20) {
            findHotspotIpv4(preExisting = preExisting, allowExistingFallback = false)?.let { return it }
            delay(150L)
        }
        repeat(8) {
            findHotspotIpv4(preExisting = preExisting, allowExistingFallback = true)?.let { return it }
            delay(150L)
        }
        return null
    }

    private fun findHotspotIpv4(
        preExisting: Set<Pair<String, String>>,
        allowExistingFallback: Boolean,
    ): String? {
        val candidates = mutableListOf<Pair<Int, String>>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
        for (iface in interfaces) {
            val isUp = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!isUp) continue

            val name = iface.name.lowercase()
            val isDedicatedAp = name.startsWith("ap") ||
                name.contains("softap") ||
                name.contains("swlan") ||
                name.startsWith("sap")
            val isWifiLike = isDedicatedAp ||
                name.startsWith("wlan") ||
                name.startsWith("p2p") ||
                name.contains("wifi")
            if (!isWifiLike) continue

            val basePriority = when {
                isDedicatedAp -> 0
                name.startsWith("p2p") -> 1
                else -> 2
            }

            for (addr in iface.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: continue
                    val isNew = (name to ip) !in preExisting
                    if (!allowExistingFallback && !isNew && !isDedicatedAp) {
                        continue
                    }
                    var score = basePriority * 10
                    if (!isNew) score += 40
                    if (!ip.startsWith("192.168.")) score += 5
                    if (!ip.endsWith(".1")) score += 3
                    candidates += score to ip
                }
            }
        }
        return candidates.minByOrNull { it.first }?.second
    }

    private fun hotspotFailureMessage(reason: Int): String = when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
            "LocalOnlyHotspot failed (no channel; ensure Wi-Fi and Location are enabled)"
        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
            "LocalOnlyHotspot disallowed by device policy"
        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
            "LocalOnlyHotspot incompatible with current Wi-Fi state"
        else -> "LocalOnlyHotspot failed ($reason)"
    }
}
