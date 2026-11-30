package zel.net.server.handlers

import zel.net.server.proxy.IpLiteral
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class ConnectPace(
    private val perMinute: Int,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private class Tally(
        val connects: Double,
        val at: Long,
    )

    private val tallies = ConcurrentHashMap<String, Tally>()

    fun admits(address: String): Boolean {
        if (perMinute <= 0 || IpLiteral.isLoopback(address)) return true
        val now = nanoTime()
        val line = IpLiteral.subscriber(address)
        if (!tallies.containsKey(line) && !hasRoom(now)) return true
        var admitted = false
        tallies.compute(line) { _, known ->
            val standing = known?.let { standing(it, now) } ?: 0.0
            admitted = standing <= perMinute - 1
            if (admitted) Tally(standing + 1, now) else known
        }
        return admitted
    }

    private fun standing(
        tally: Tally,
        now: Long,
    ): Double = (tally.connects - (now - tally.at).toDouble() * perMinute / MINUTE_NANOS).coerceAtLeast(0.0)

    private fun hasRoom(now: Long): Boolean {
        if (tallies.size < MAX_LINES) return true
        tallies.values.removeIf { standing(it, now) <= 0.0 }
        return tallies.size < MAX_LINES
    }

    companion object {
        const val KEY = "network.connections.per_address.per_minute"
        const val PER_MINUTE = 60
        private const val MAX_LINES = 65_536
        private val MINUTE_NANOS = TimeUnit.MINUTES.toNanos(1).toDouble()
    }
}
