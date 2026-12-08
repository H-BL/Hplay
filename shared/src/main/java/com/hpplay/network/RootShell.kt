package com.hpplay.network

import android.os.SystemClock
import android.util.Log
import java.io.IOException

/**
 * Root shell access for the F510C "force 5 GHz hotspot" flow.
 *
 * The commands cannot run in the app process — the Wi-Fi service checks a signature-level permission
 * an ordinary app can never hold — so they are sent from a root shell instead. That shell is reached
 * over the head unit's **own adbd on loopback**, not through Magisk: the car starts adbd as `uid 0`
 * on TCP 5557 and does not ask the host to authenticate, so an in-app adb client gets root without
 * `su`. This is what keeps the feature usable where Magisk's `su` is off limits, and it degrades
 * cleanly (everything fails closed) when no adb channel is available.
 *
 * The connection is cached because the flow issues a burst of commands, but a *transport* failure
 * drops the cache and retries once: adbd can restart or move ports between commands, and without the
 * retry a single dropped socket would leave the cache pointing at a dead connection for the rest of
 * the process's life.
 */
internal object RootShell {
    private const val TAG = "hplay-usb"

    /**
     * How long a failed probe keeps every caller failing fast.
     *
     * Probing the loopback ports costs the connect timeout on each port that is filtered rather
     * than refused, and the same-LAN flow calls into here from preparation and from a polling loop.
     * Without this cache a car with no adb channel paid that timeout on every call, which made the
     * "joining the shared Wi-Fi" step look hung. [reset] clears it for the transport-error retry
     * path, which genuinely wants a fresh probe.
     */
    private const val UNAVAILABLE_COOLDOWN_MILLIS = 15_000L

    @Volatile
    private var cached: AdbLocalClient? = null

    /** Realtime uptime until which [client] fails immediately instead of probing again. */
    @Volatile
    private var unavailableUntilRealtime: Long = 0L

    /** The loopback adb port that answered, or -1 when no channel is available. */
    fun port(): Int = try {
        client().probe()
    } catch (_: IOException) {
        -1
    }

    /** True when an adb channel is present and its shell actually grants uid 0. */
    fun isAvailable(): Boolean = try {
        run(FiveGhzHotspotCommands.probeRoot()).contains("uid=0")
    } catch (_: IOException) {
        false
    }

    /**
     * Runs [command] through the adb channel and returns its combined output.
     *
     * A transport failure (the socket died, or there is no channel yet) drops the cached connection
     * and retries once, so a transient adbd restart does not break the feature until the app
     * restarts. Command failures that would fail identically on a second attempt are not retried.
     *
     * @throws IOException when the channel is unavailable or the command cannot be run.
     */
    fun run(command: String): String = try {
        client().shell(command)
    } catch (error: IOException) {
        if (!AdbChannelRetry.isTransportFailure(error)) throw error
        Log.w(TAG, "adb channel dropped (${error.javaClass.simpleName}); reconnecting once")
        reset()
        client().shell(command)
    }

    /** Forgets the cached channel so the next call re-probes; used when the channel drops. */
    fun reset() {
        cached = null
        // A transport failure means the channel state changed, so a fresh probe is warranted even
        // when a previous probe had just failed.
        unavailableUntilRealtime = 0L
    }

    private fun client(): AdbLocalClient {
        if (SystemClock.elapsedRealtime() < unavailableUntilRealtime) {
            throw IOException(AdbChannelRetry.NO_CHANNEL_MESSAGE)
        }
        val current = cached ?: synchronized(this) {
            // Probe the port adbd reports first (the 2025 model is not always on the vendor 5557),
            // then the two well-known ports. Re-probed on every reset, so a port that moved between
            // commands is picked up by the retry in [run].
            cached ?: AdbLocalClient(ports = WirelessAdbEnabler.adbPorts()).also { cached = it }
        }
        if (current.port <= 0 && current.probe() <= 0) {
            unavailableUntilRealtime = SystemClock.elapsedRealtime() + UNAVAILABLE_COOLDOWN_MILLIS
            Log.w(TAG, "no adb channel on the head unit (next probe in ${UNAVAILABLE_COOLDOWN_MILLIS}ms)")
            throw IOException(AdbChannelRetry.NO_CHANNEL_MESSAGE)
        }
        unavailableUntilRealtime = 0L
        return current
    }
}
