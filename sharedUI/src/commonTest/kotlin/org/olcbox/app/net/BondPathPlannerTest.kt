package org.olcbox.app.net

import org.olcbox.app.data.model.BondRoomConfig
import org.olcbox.app.data.model.LocationConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BondPathPlannerTest {
    @Test
    fun fiveRoomProfileKeepsEveryPathAndAllocatesOneDistinctPortPerRoom() {
        val paths = mixedPaths().take(5)
        val config = config(paths)
        val available = ArrayDeque((21081..21085).toList())

        val plan = planBondPaths(config) { available.removeFirst() }

        assertEquals(paths, plan.paths)
        assertEquals((21081..21085).toList(), plan.ports)
        assertEquals(
            List(4) { "jitsi" } + "vkcalls",
            plan.paths.map { it.provider }
        )
        assertEquals(
            List(4) { "datachannel" } + "vp8channel",
            plan.paths.map { it.transport }
        )
    }

    @Test
    fun plannerRetriesAnAlreadyAllocatedPortAndKeepsAllOneThousandRooms() {
        val paths = (1..1000).map {
            BondRoomConfig("room-$it", "a".repeat(64), "jitsi", "datachannel")
        }
        val ports = (21081..22080).toList()
        val available = ArrayDeque(listOf(ports.first()) + ports)

        val plan = planBondPaths(config(paths)) { available.removeFirst() }

        assertEquals(paths, plan.paths)
        assertEquals(ports, plan.ports)
    }

    @Test
    fun duplicatePortThatCannotBeReplacedFailsInsteadOfSharingAnEndpoint() {
        val config = config(mixedPaths().take(4))

        assertFailsWith<IllegalArgumentException> {
            planBondPaths(config) { 21081 }
        }
    }

    @Test
    fun ordinarySingleRoomProfileCannotBePlannedAsABond() {
        assertFailsWith<IllegalArgumentException> {
            planBondPaths(LocationConfig(id = "single", key = "key")) { 21081 }
        }
    }

    private fun config(paths: List<BondRoomConfig>) = LocationConfig(
        name = "Multi",
        id = paths.first().room,
        key = paths.first().key,
        bypassProvider = paths.first().provider,
        transport = paths.first().transport,
        bondVlessLink = "vless://11111111-1111-1111-1111-111111111111@127.0.0.1:10000" +
            "?security=none&encryption=none#VLESS",
        bondedRoomConfigs = paths,
    )

    private fun mixedPaths(): List<BondRoomConfig> {
        val mamba = (1..4).map { BondRoomConfig("m$it", "a".repeat(64), "jitsi", "datachannel") }
        val vk = (1..4).map { BondRoomConfig("v$it", "b".repeat(64), "vkcalls", "vp8channel") }
        val telemost = (1..4).map { BondRoomConfig("t$it", "c".repeat(64), "telemost", "vp8channel") }
        return mamba + vk + telemost
    }
}
