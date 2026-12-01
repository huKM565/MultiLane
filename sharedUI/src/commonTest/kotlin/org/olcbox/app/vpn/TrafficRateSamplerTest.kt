package org.olcbox.app.vpn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrafficRateSamplerTest {
    @Test
    fun firstReadingDoesNotCountTrafficFromBeforeSampling() {
        assertNull(TrafficRateSampler().sample(TrafficCounters(5_000_000, 200_000), 10_000))
    }

    @Test
    fun ratesUseTheActualElapsedTimeInBothDirections() {
        val sampler = TrafficRateSampler()
        sampler.sample(TrafficCounters(5_000_000, 200_000), 10_000)
        assertEquals(TrafficCounters(2_048, 512), sampler.sample(TrafficCounters(5_003_072, 200_768), 11_500))
        assertEquals(TrafficCounters(0, 0), sampler.sample(TrafficCounters(5_003_072, 200_768), 12_500))
    }

    @Test
    fun restartedCountersEstablishANewBaseline() {
        val sampler = TrafficRateSampler()
        sampler.sample(TrafficCounters(1_000_000, 300_000), 1_000)
        assertNull(sampler.sample(TrafficCounters(40, 10), 2_000))
        assertEquals(TrafficCounters(200, 50), sampler.sample(TrafficCounters(240, 60), 3_000))
    }

    @Test
    fun unavailableCountersDoNotLeaveAnOldRateOrAverageAcrossTheGap() {
        val sampler = TrafficRateSampler()
        sampler.sample(TrafficCounters(0, 0), 1_000)
        assertEquals(TrafficCounters(1_000, 100), sampler.sample(TrafficCounters(1_000, 100), 2_000))
        assertNull(sampler.sample(null, 3_000))
        assertNull(sampler.sample(TrafficCounters(50_000, 5_000), 30_000))
        assertEquals(TrafficCounters(20, 10), sampler.sample(TrafficCounters(50_020, 5_010), 31_000))
    }

    @Test
    fun nonIncreasingTimeDoesNotProduceAnInvalidRate() {
        val sampler = TrafficRateSampler()
        sampler.sample(TrafficCounters(0, 0), 1_000)
        assertNull(sampler.sample(TrafficCounters(100, 10), 1_000))
        assertNull(sampler.sample(TrafficCounters(200, 20), 900))
        assertEquals(TrafficCounters(1_000, 100), sampler.sample(TrafficCounters(1_200, 120), 1_900))
    }
}
