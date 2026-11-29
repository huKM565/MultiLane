package org.olcbox.app.vpn.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mobile.Runtime as OlcrtcRuntime
import org.olcbox.app.net.OlcRtcBondRuntime

class GomobileOlcRtcBondRuntime(
    private val runtime: OlcrtcRuntime,
) : OlcRtcBondRuntime {
    override fun start() = runtime.start()

    override suspend fun waitReady(timeoutMillis: Int) {
        withTimeoutOrNull(timeoutMillis.toLong()) {
            while (runtime.state() == "starting") delay(100)
        }
        runtime.waitReady(1L)
    }

    override suspend fun stop(timeoutMillis: Int) =
        withContext(Dispatchers.IO) { runtime.stop(timeoutMillis.toLong()) }

    override fun isRunning(): Boolean = runtime.isRunning()

    override fun requestOccupancy() = runtime.requestRoomOccupancy()

    override fun requestRoomState() = runtime.requestRoomState()

    override fun setDNS(servers: String) = runtime.setDNS(servers)
}
