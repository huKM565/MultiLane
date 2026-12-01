package org.olcbox.app.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class OlcRtcBondTest {
    @Test
    fun bondRejectsNoRuntimes() {
        assertFailsWith<IllegalArgumentException> { OlcRtcBond(emptyList()) }
    }

    @Test
    fun bondStartsOneRuntime() = runTest {
        val bond = OlcRtcBond(listOf(FakeRuntime()))

        assertEquals(listOf(0), bond.start(backgroundScope, 35_000))
        bond.stop(5_000)
    }

    @Test
    fun aLaterRoomStartsTheBondWhileTheFirstIsStillJoining() = runTest {
        val firstGate = CompletableDeferred<Unit>()
        val runtimes = listOf(FakeRuntime(firstGate), FakeRuntime(), FakeRuntime())
        val bond = OlcRtcBond(runtimes)
        val started = async { bond.start(backgroundScope, 35_000) }

        runCurrent()
        assertTrue(started.isCompleted)
        assertTrue(started.await().all { it in listOf(1, 2) })
        assertEquals(listOf(1, 2), bond.activeIndexes())
        assertTrue(runtimes[0].running)

        firstGate.complete(Unit)
        runCurrent()
        assertEquals(listOf(0, 1, 2), bond.activeIndexes())
        bond.stop(5_000)
    }

    @Test
    fun allTwelveRoomsBecomeReadyWithoutWaitingForTheWatchdog() = runTest {
        val gates = List(12) { CompletableDeferred<Unit>() }
        val bond = OlcRtcBond(gates.map(::FakeRuntime))
        val started = async { bond.start(backgroundScope, 35_000) }

        runCurrent()
        gates.last().complete(Unit)
        runCurrent()
        assertEquals(listOf(11), started.await())

        gates.dropLast(1).forEach { it.complete(Unit) }
        runCurrent()
        assertEquals((0..11).toList(), bond.readyRooms.value.sorted())
        bond.stop(5_000)
    }

    @Test
    fun laterRoomsStartEvenWhenTheFirstSixteenAreAllWaiting() = runTest {
        val pending = List(16) { FakeRuntime(CompletableDeferred()) }
        val bond = OlcRtcBond(pending + FakeRuntime())
        val started = async { bond.start(backgroundScope, 35_000) }

        runCurrent()
        assertTrue(started.isCompleted)
        assertEquals(listOf(16), started.await())
        bond.stop(5_000)
    }

    @Test
    fun aFailedRoomRetriesWhileOtherRoomsAreStillJoining() = runTest {
        val firstGate = CompletableDeferred<Unit>()
        val recovering = FakeRuntime().apply { failReady = true }
        val runtimes = listOf(FakeRuntime(firstGate), recovering, FakeRuntime())
        val bond = OlcRtcBond(runtimes)

        assertEquals(listOf(2), bond.start(backgroundScope, 35_000))
        recovering.failReady = false
        advanceTimeBy(4_000)
        runCurrent()

        assertEquals(listOf(1, 2), bond.activeIndexes())
        assertEquals(2, recovering.startCalls)
        bond.stop(5_000)
    }

    @Test
    fun aRoomThatStopsRejoinsWithoutRestartingTheRemainingRoom() = runTest {
        val runtimes = List(2) { FakeRuntime() }
        val bond = OlcRtcBond(runtimes)
        bond.start(backgroundScope, 35_000)
        runCurrent()
        runtimes[0].running = false
        assertEquals(listOf(1), bond.activeIndexes())

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(0, 1), bond.activeIndexes())
        assertEquals(listOf(2, 1), runtimes.map { it.startCalls })
        bond.stop(5_000)
    }

    @Test
    fun noReadyRoomsStopTheWholePool() = runTest {
        val runtimes = List(4) { FakeRuntime().apply { failReady = true } }
        val bond = OlcRtcBond(runtimes)

        assertFailsWith<IllegalStateException> { bond.start(backgroundScope, 35_000) }

        assertTrue(runtimes.none { it.running })
        assertFalse(bond.isRunning())
    }

    @Test
    fun stopCancelsPendingJoinsAndRetries() = runTest {
        val waiting = FakeRuntime(CompletableDeferred())
        val failed = FakeRuntime().apply { failReady = true }
        val runtimes = listOf(waiting, failed, FakeRuntime())
        val bond = OlcRtcBond(runtimes)
        bond.start(backgroundScope, 35_000)
        runCurrent()

        bond.stop(5_000)
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(emptyList(), bond.activeIndexes())
        assertTrue(runtimes.none { it.running })
        assertEquals(listOf(1, 1, 1), runtimes.map { it.startCalls })
    }

    @Test
    fun stopAttemptsEveryRuntimeWhenOneFails() = runTest {
        val runtimes = List(4) { FakeRuntime() }
        val bond = OlcRtcBond(runtimes)
        bond.start(backgroundScope, 35_000)
        runCurrent()
        runtimes[1].failStop = true

        assertFailsWith<IllegalStateException> { bond.stop(5_000) }

        assertEquals(List(4) { 5_000 }, runtimes.map { it.stopTimeout })
        assertTrue(runtimes.none { it.running })
    }

    @Test
    fun dnsUpdateAttemptsEveryRuntimeWhenOneFails() {
        val runtimes = List(4) { FakeRuntime() }
        runtimes[1].failDns = true
        val bond = OlcRtcBond(runtimes)

        assertFailsWith<IllegalStateException> { bond.setDNS("1.1.1.1:53") }

        assertEquals(List(4) { "1.1.1.1:53" }, runtimes.map { it.dns })
    }

    @Test
    fun occupancyReplayRequestsOnlyActiveRooms() = runTest {
        val runtimes = List(4) { FakeRuntime() }
        val bond = OlcRtcBond(runtimes)
        bond.start(backgroundScope, 35_000)
        runCurrent()
        runtimes[3].running = false

        bond.requestOccupancy()

        assertEquals(listOf(1, 1, 1, 0), runtimes.map { it.occupancyRequests })
        bond.stop(5_000)
    }

    @Test
    fun standbyParksExcessRoomsWithoutRetriesAndRestoresAllOnWake() = runTest {
        val runtimes = List(6) { FakeRuntime() }
        val bond = OlcRtcBond(runtimes)
        bond.start(backgroundScope, 35_000)
        runCurrent()
        assertEquals((0..5).toList(), bond.activeIndexes())

        val kept = bond.setStandby(enabled = true, keepCount = 2, stopTimeoutMillis = 5_000)
        runCurrent()
        assertEquals(listOf(0, 1), kept)
        assertEquals(listOf(0, 1), bond.activeIndexes())
        assertEquals(listOf(true, true, false, false, false, false), runtimes.map { it.running })

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(listOf(0, 1), bond.activeIndexes())
        assertEquals(listOf(1, 1, 1, 1, 1, 1), runtimes.map { it.startCalls })

        bond.setStandby(enabled = false)
        runCurrent()
        assertEquals((0..5).toList(), bond.activeIndexes())
        assertEquals(listOf(1, 1, 2, 2, 2, 2), runtimes.map { it.startCalls })
        bond.stop(5_000)
    }

    @Test
    fun standbyPrefersAlreadyActiveRoomsWhenSelectingKeptSubset() = runTest {
        val gates = List(4) { i -> if (i < 2) CompletableDeferred<Unit>() else null }
        val runtimes = gates.map(::FakeRuntime)
        val bond = OlcRtcBond(runtimes)
        bond.start(backgroundScope, 35_000)
        runCurrent()
        assertEquals(listOf(2, 3), bond.activeIndexes())

        val kept = bond.setStandby(enabled = true, keepCount = 2, stopTimeoutMillis = 5_000)
        runCurrent()
        assertEquals(listOf(2, 3), kept)
        assertEquals(listOf(2, 3), bond.activeIndexes())
        assertEquals(listOf(false, false, true, true), runtimes.map { it.running })

        gates[0]?.complete(Unit)
        gates[1]?.complete(Unit)
        runCurrent()
        assertEquals(listOf(2, 3), bond.activeIndexes())

        bond.setStandby(enabled = false)
        runCurrent()
        assertEquals((0..3).toList(), bond.activeIndexes())
        bond.stop(5_000)
    }

    private class FakeRuntime(
        private val readyGate: CompletableDeferred<Unit>? = null,
    ) : OlcRtcBondRuntime {
        var running = false
        var failReady = false
        var failStop = false
        var failDns = false
        var startCalls = 0
        var stopTimeout = 0
        var occupancyRequests = 0
        var dns = ""

        override fun start() {
            startCalls++
            running = true
        }

        override suspend fun waitReady(timeoutMillis: Int) {
            readyGate?.await()
            check(!failReady) { "room failed" }
        }

        override suspend fun stop(timeoutMillis: Int) {
            stopTimeout = timeoutMillis
            running = false
            check(!failStop) { "room stop failed" }
        }

        override fun isRunning(): Boolean = running

        override fun requestOccupancy() {
            occupancyRequests++
        }

        override fun setDNS(servers: String) {
            dns = servers
            check(!failDns) { "room DNS update failed" }
        }
    }
}
