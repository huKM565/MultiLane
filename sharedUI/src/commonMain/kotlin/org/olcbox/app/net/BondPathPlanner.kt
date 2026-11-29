package org.olcbox.app.net

import org.olcbox.app.data.model.BondRoomConfig
import org.olcbox.app.data.model.LocationConfig

data class BondPathPlan(
    val paths: List<BondRoomConfig>,
    val ports: List<Int>,
)

fun planBondPaths(config: LocationConfig, allocatePort: () -> Int): BondPathPlan {
    val normalized = config.normalized()
    require(normalized.bondVlessLink != null) { "a bonded location requires a VLESS link" }
    val paths = normalized.bondedPaths()
    require(paths.isNotEmpty()) { "a bonded location requires a room" }
    val ports = mutableSetOf<Int>()
    paths.forEach { _ ->
        require(generateSequence { allocatePort() }.take(64).any(ports::add)) {
            "could not allocate distinct room ports"
        }
    }
    return BondPathPlan(paths, ports.toList())
}
