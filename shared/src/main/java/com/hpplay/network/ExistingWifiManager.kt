package com.hpplay.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.hpplay.NANOS_PER_MILLISECOND
import com.hpplay.transport.Iap2WirelessSecurity
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * Attaches CarPlay to the Wi-Fi network the head unit is *already* joined to.
 *
 * This is the "same LAN" mode: the car and the iPhone share one external access point (a home/office
 * router, a phone hotspot, ...). Nothing is created here and nothing is asked of the user — the
 * manager simply reads whatever Wi-Fi the head unit is currently connected to and reports the
 * interface, host address, real SSID, passphrase, band and channel that the iAP2 wireless payload
 * (`0x5703`) must carry so the iPhone can join the *same* network and reach the AirPlay port.
 *
 * This manager is strictly read-only: it never switches Wi-Fi on, never scans for a better channel
 * and never reassociates. The user connects the head unit to the router first; this only reports
 * what that connection already is. Anything else (raising an AP, moving the link to 5 GHz) belongs
 * to the hotspot modes, not here — doing it here made the "joining the shared Wi-Fi" step take
 * minutes and fail on cars where the adb channel is slow or absent.
 *
 * The real passphrase is read from the system Wi-Fi store over the adb channel when it is available;
 * otherwise the (possibly masked) app-visible value is used, then the password typed in settings.
 * When none of them yields a usable password the bring-up fails with an actionable message telling
 * the user to enter it by hand (a masked/empty password would only make the iPhone drop the link).
 */
class ExistingWifiManager(
    context: Context,
    /**
     * SSID the user confirmed in settings (optional). When present it is a guard: the head unit must
     * actually be joined to this network, otherwise bring-up fails with an actionable message
     * instead of handing the iPhone an unreachable endpoint.
     */
    private val expectedSsid: String? = null,
    /**
     * Passphrase the user typed in settings (optional). Used when the automatic read fails — e.g. a
     * head unit without the adb channel, where an ordinary app only sees `"*"`.
     */
    private val fallbackPassphrase: String? = null,
) : WirelessHotspotManager {
    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(ConnectivityManager::class.java)
    private val wifiManager = appContext.getSystemService(WifiManager::class.java)
        ?: throw IllegalStateException("WifiManager is unavailable")

    @Volatile
    private var closed = false

    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "ExistingWifiManager.start must not run on the main thread"
        }
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }

        val deadlineNanos = deadlineAfter(timeoutMillis)

        var lastReason = "no active Wi-Fi connection was found"
        var noTransportSince = -1L
        while (true) {
            check(!closed) { "ExistingWifiManager is closed" }
            val attempt = tryAttach()
            attempt.info?.let { return it }
            lastReason = attempt.reason ?: lastReason

            // Failing fast on the one cause the user can fix immediately: Wi-Fi is switched off and
            // nothing is joined. Waiting the full 60 s only looks like the app hung.
            if (attempt.info == null && !wifiManagerEnabled()) {
                val now = SystemClock.elapsedRealtime()
                if (noTransportSince < 0) {
                    noTransportSince = now
                } else if (now - noTransportSince >= WIFI_OFF_GIVE_UP_MILLIS) {
                    throw IOException(
                        "The head unit's Wi-Fi is off and it is not joined to any network; " +
                            "turn Wi-Fi on and connect it to the router the phone uses",
                    )
                }
            } else {
                noTransportSince = -1
            }

            val remainingNanos = remainingNanos(deadlineNanos)
            if (remainingNanos <= 0) {
                throw IOException(
                    "Timed out after ${timeoutMillis}ms waiting for the head unit's Wi-Fi " +
                        "connection: $lastReason",
                )
            }
            sleep(minOf(remainingNanos, ATTACH_POLL_NANOS))
        }
    }

    override fun close() {
        closed = true
    }

    private fun tryAttach(): AttachAttempt {
        val connection = readWifiConnection()
            ?: return AttachAttempt(null, "no active Wi-Fi transport is up")
        if (connection.ssid == null || connection.ssid == UNKNOWN_SSID) {
            // Android reports "<unknown ssid>" when the app lacks location/scan access; it must not
            // be treated as a real SSID.
            return AttachAttempt(null, "the connected SSID is not readable yet")
        }
        val guard = expectedSsid?.takeIf { it.isNotBlank() }
        if (guard != null && connection.ssid != guard) {
            throw IOException(
                "Configured Wi-Fi SSID '$guard' does not match the connected network " +
                    "'${connection.ssid}'; check Wi-Fi settings and the saved details",
            )
        }

        val localInterface = findWifiInterface(connection.interfaceName)
            ?: return AttachAttempt(null, "the Wi-Fi interface has no usable address yet")
        val hostAddress = localInterface.address
        val frequencyMHz = connection.frequencyMHz
        val channel = frequencyMHz?.let(::wifiFrequencyMhzToChannel) ?: 0
        if (channel == 0) {
            Log.w(
                TAG,
                "Could not derive a channel for the existing Wi-Fi network; reporting iAP2 " +
                    "channel 0 (auto)",
            )
        }
        return AttachAttempt(
            info = WirelessHotspotInfo(
                ssid = connection.ssid,
                passphrase = resolvePassphrase(connection.ssid),
                security = connection.security,
                channel = channel,
                frequencyMHz = frequencyMHz,
                bssid = connection.bssid,
                interfaceName = localInterface.name,
                hostAddress = hostAddress,
                bandLabel = frequencyMHz?.let(::bandLabel) ?: "Auto",
                backend = WirelessHotspotBackend.EXISTING_WIFI,
                channelSource = ChannelSource.FRAMEWORK.label,
            ),
            reason = null,
        )
    }

    /**
     * The real passphrase of the joined network, so the iPhone can be told to join the same AP.
     *
     * A normal app only ever sees `"*"` for [WifiManager]'s pre-shared key, so the root/adb channel
     * is asked for the system Wi-Fi store first, then the (possibly masked) app-visible value, and
     * finally the password the user typed in settings. Anything masked or empty is dropped rather
     * than handed to the phone (a `"*"` passphrase makes the iPhone fail to join and drop the link).
     *
     * @throws IOException when no usable password exists at all — an empty one only fails later,
     *   on the phone, where the user sees "the phone never connected" instead of an actionable
     *   "enter the Wi-Fi password" message.
     */
    // configuredNetworks needs ACCESS_FINE_LOCATION on some builds; the call is wrapped in
    // runCatching below, so a SecurityException falls through to the manual passphrase.
    @SuppressLint("MissingPermission")
    private fun resolvePassphrase(ssid: String): String {
        runCatching {
            if (RootShell.isAvailable()) {
                val xml = RootShell.run(FiveGhzHotspotCommands.readWifiConfigStore())
                parsePsk(xml, ssid)?.let { return it }
            }
        }
        runCatching {
            @Suppress("DEPRECATION")
            wifiManager.configuredNetworks
                ?.firstOrNull { it.SSID?.trim('"') == ssid }
                ?.preSharedKey?.trim('"')
                ?.takeIf { it.isNotEmpty() && it != "*" }
                ?.let { return it }
        }
        fallbackPassphrase?.trim()?.takeIf { it.isNotEmpty() && it != "*" }?.let { return it }
        throw IOException(
            "The Wi-Fi password for '$ssid' could not be read automatically; " +
                "enter it in settings (Connection · Same Wi-Fi LAN) and try again",
        )
    }

    /** Pulls the PSK for [ssid] out of the system `WifiConfigStore.xml` body. */
    private fun parsePsk(xml: String, ssid: String): String? =
        xml.split("<Network>")
            .firstOrNull { it.contains("&quot;$ssid&quot;") }
            ?.let {
                Regex("<string name=\"PreSharedKey\">&quot;(.*?)&quot;</string>")
                    .find(it)?.groupValues?.getOrNull(1)
            }
            ?.takeIf { it.isNotEmpty() && it != "*" }

    private fun readWifiConnection(): WifiConnection? {
        val manager = connectivityManager ?: return null
        val wifiNetworks = manager.allNetworks.filter { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@filter false
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        val network = wifiNetworks.singleOrNull() ?: run {
            if (wifiNetworks.size > 1) {
                Log.i(TAG, "Existing Wi-Fi: ${wifiNetworks.size} Wi-Fi networks are up; waiting")
            }
            return null
        }
        val linkProperties = manager.getLinkProperties(network) ?: return null
        val wifiInfo = currentWifiInfo() ?: return null
        val bssid = wifiInfo.bssid?.lowercase()?.takeIf { BSSID.matches(it) }
        val frequencyMHz = wifiInfo.frequency.takeIf { it > 0 }
        return WifiConnection(
            ssid = unquote(wifiInfo.ssid),
            bssid = bssid,
            interfaceName = linkProperties.interfaceName,
            frequencyMHz = frequencyMHz,
            security = securityFor(bssid, unquote(wifiInfo.ssid)),
        )
    }

    @SuppressLint("MissingPermission")
    private fun currentWifiInfo() = try {
        wifiManager.connectionInfo
    } catch (_: SecurityException) {
        null
    }

    /**
     * Security of the connected network, read from the matching scan result. The head unit's own
     * connection info does not expose it on every ROM, and an unknown value must not be advertised
     * as "open": the reference app sends WPA/WPA2 as the safe default, and so do we.
     */
    private fun securityFor(bssid: String?, ssid: String?): Iap2WirelessSecurity {
        val results = try {
            wifiManager.scanResults
        } catch (_: SecurityException) {
            null
        } ?: return DEFAULT_SECURITY
        val match = results.firstOrNull { result ->
            (bssid == null || result.BSSID.equals(bssid, ignoreCase = true)) &&
                (ssid == null || result.SSID == ssid)
        } ?: return DEFAULT_SECURITY
        return mapScanSecurity(match.capabilities)
    }

    private fun mapScanSecurity(capabilities: String?): Iap2WirelessSecurity {
        val value = capabilities ?: return DEFAULT_SECURITY
        return when {
            value.contains("SAE") && value.contains("PSK") -> Iap2WirelessSecurity.WPA3_TRANSITION
            value.contains("SAE") -> Iap2WirelessSecurity.WPA3_ONLY
            value.contains("WPA2") || value.contains("WPA") -> Iap2WirelessSecurity.WPA_WPA2
            value.contains("WEP") -> Iap2WirelessSecurity.WEP
            value.contains("ESS") -> Iap2WirelessSecurity.NONE
            else -> DEFAULT_SECURITY
        }
    }

    private fun findWifiInterface(expectedName: String?): WifiInterface? {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (_: SocketException) {
            null
        } ?: return null
        return Collections.list(interfaces)
            .asSequence()
            .filter { networkInterface ->
                (expectedName == null || networkInterface.name == expectedName) &&
                    networkInterface.name.startsWith("wlan")
            }
            .mapNotNull { networkInterface ->
                networkInterface.usableAddress()?.let { address ->
                    WifiInterface(name = networkInterface.name, address = address)
                }
            }
            .firstOrNull()
    }

    private fun NetworkInterface.usableAddress(): InetAddress? {
        var ipv6: Inet6Address? = null
        for (address in Collections.list(inetAddresses)) {
            if (address is Inet4Address && !address.isLoopbackAddress &&
                !address.isLinkLocalAddress
            ) {
                return address
            }
            if (address is Inet6Address && address.isLinkLocalAddress && ipv6 == null) {
                ipv6 = if (address.scopeId == index) {
                    address
                } else {
                    try {
                        Inet6Address.getByAddress(null, address.address, this)
                    } catch (_: UnknownHostException) {
                        null
                    }
                }
            }
        }
        return ipv6
    }

    private fun bandLabel(frequencyMHz: Int): String = when (frequencyMHz) {
        in 2400..2500 -> "2.4 GHz"
        in 5150..5895 -> "5 GHz"
        in 5925..7125 -> "6 GHz"
        else -> "Unknown band"
    }

    private fun unquote(value: String?): String? {
        if (value == null) return null
        return if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
            value.substring(1, value.length - 1)
        } else {
            value
        }
    }

    private fun sleep(nanos: Long) {
        try {
            TimeUnit.NANOSECONDS.sleep(nanos)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while attaching to the existing Wi-Fi", interrupted)
        }
    }

    private fun deadlineAfter(timeoutMillis: Long): Long {
        val now = System.nanoTime()
        val delta = timeoutMillis * NANOS_PER_MILLISECOND
        return if (Long.MAX_VALUE - now < delta) Long.MAX_VALUE else now + delta
    }

    private fun remainingNanos(deadlineNanos: Long): Long =
        (deadlineNanos - System.nanoTime()).coerceAtLeast(0L)

    private class WifiConnection(
        val ssid: String?,
        val bssid: String?,
        val interfaceName: String?,
        val frequencyMHz: Int?,
        val security: Iap2WirelessSecurity,
    )

    /** One attach attempt: either a usable [info] or the [reason] it could not be built yet. */
    private class AttachAttempt(
        val info: WirelessHotspotInfo?,
        val reason: String?,
    )

    private class WifiInterface(
        val name: String,
        val address: InetAddress,
    )

    private companion object {
        const val TAG = "hplay-usb"
        const val UNKNOWN_SSID = "<unknown ssid>"
        val ATTACH_POLL_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(250)
        val BSSID = Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")
        val DEFAULT_SECURITY = Iap2WirelessSecurity.WPA_WPA2

        /** How long an off/not-joined Wi-Fi is retried before failing with actionable text. */
        const val WIFI_OFF_GIVE_UP_MILLIS = 5_000L
    }

    @Suppress("DEPRECATION")
    private fun wifiManagerEnabled(): Boolean = runCatching { wifiManager.isWifiEnabled }
        .getOrDefault(false)
}
