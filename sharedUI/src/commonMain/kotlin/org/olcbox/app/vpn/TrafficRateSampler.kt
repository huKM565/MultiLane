package org.olcbox.app.vpn

internal class TrafficRateSampler {
    private var previous: TrafficCounters? = null
    private var previousAt = 0L

    fun sample(counters: TrafficCounters?, atMillis: Long): TrafficCounters? {
        val before = previous
        val elapsed = atMillis - previousAt
        previous = counters
        previousAt = atMillis
        if (counters == null || before == null || elapsed <= 0L) return null
        if (counters.bytesIn < before.bytesIn || counters.bytesOut < before.bytesOut) return null
        return TrafficCounters(
            bytesIn = ((counters.bytesIn - before.bytesIn).toDouble() * 1_000 / elapsed).toLong(),
            bytesOut = ((counters.bytesOut - before.bytesOut).toDouble() * 1_000 / elapsed).toLong()
        )
    }
}
