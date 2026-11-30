package zel.security

import zel.net.server.proxy.IpLiteral
import java.util.concurrent.ConcurrentHashMap

class UnnamedQuota(
    private val perAddress: () -> Int,
) {
    private class Window(
        val start: Int,
        val used: Int,
    )

    private val windows = ConcurrentHashMap<String, Window>()

    fun takes(
        address: String?,
        now: Int,
    ): Boolean {
        val most = perAddress()
        if (most <= 0) return false
        val line = IpLiteral.subscriber(address.orEmpty())
        if (!windows.containsKey(line) && !hasRoom(now)) return false
        var taken = false
        windows.compute(line) { _, held ->
            val current = held?.takeIf { now - it.start < WINDOW_SECONDS } ?: Window(now, 0)
            if (current.used < most) {
                taken = true
                Window(current.start, current.used + 1)
            } else {
                current
            }
        }
        return taken
    }

    private fun hasRoom(now: Int): Boolean {
        if (windows.size < MAX_LINES) return true
        windows.values.removeIf { now - it.start >= WINDOW_SECONDS }
        return windows.size < MAX_LINES
    }

    private companion object {
        const val WINDOW_SECONDS = 3600
        const val MAX_LINES = 4096
    }
}
