package org.olcbox.app.net

import android.content.Context
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android [XrayController]: execs the bundled `xray` binary (packaged as
 * libxraycore.so in jniLibs) in SOCKS-inbound mode — used for xhttp locations.
 */
class AndroidXrayController(context: Context) : XrayController {
    private val cacheDir = context.cacheDir
    private val proc = AndroidCoreProcess(
        context = context,
        soName = "libxraycore.so",
        label = "xray",
        argv = { bin, config -> listOf(bin, "run", "-c", config) },
    )

    @Volatile
    private var routingSocket: File? = null
    private var atomicRoutingSupported: Boolean? = null

    val canUpdateBondRouting: Boolean get() = routingSocket != null

    override suspend fun start(configJson: String) = startProcess(configJson, null)

    suspend fun startBond(config: (String?) -> String) {
        val supported = atomicRoutingSupported ?: supportsAtomicRouting().also { atomicRoutingSupported = it }
        val socket = if (supported) {
            File(cacheDir, "xr-${UUID.randomUUID()}.sock").takeIf { it.absolutePath.encodeToByteArray().size < 108 }
        } else {
            null
        }
        startProcess(config(socket?.absolutePath), socket)
    }

    internal suspend fun updateBondRouting(scheduling: BondScheduling): Boolean {
        val socket = routingSocket ?: return false
        val args = listOf("api", "adrules", "--server=unix://${socket.absolutePath}", "--timeout=2")
        val config = XrayConfig.buildBondRoutingUpdate(scheduling)
        try {
            invoke(args, config)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            delay(250)
            if (routingSocket != socket) return false
            invoke(args, config)
        }
        return routingSocket == socket
    }

    private suspend fun supportsAtomicRouting(): Boolean = try {
        invoke(listOf("version")).lineSequence().first().split(' ').any {
            it.endsWith("-multilane-atomic-routing")
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        false
    }

    private suspend fun invoke(args: List<String>, input: String? = null): String =
        withTimeoutOrNull(4_000L) {
            runInterruptible(Dispatchers.IO) {
                val request = input?.let { File.createTempFile("xr-routing-", ".json", cacheDir) }
                try {
                    request?.writeText(input.orEmpty())
                    val command = ProcessBuilder(
                        listOf(proc.binaryPath().absolutePath) + args + listOfNotNull(request?.absolutePath)
                    )
                        .redirectErrorStream(true)
                        .start()
                    try {
                        command.outputStream.close()
                        val exitCode = command.waitFor()
                        val output = command.inputStream.bufferedReader().use { it.readText() }.trim()
                        check(exitCode == 0) { output.ifBlank { "Xray command exited with code $exitCode" } }
                        output
                    } finally {
                        command.destroy()
                    }
                } finally {
                    request?.delete()
                }
            }
        } ?: error("Xray routing command timed out")

    @Synchronized
    private fun startProcess(configJson: String, socket: File?) {
        stopNow()
        proc.start(configJson)
        routingSocket = socket
    }

    override suspend fun stop() = stopNow()

    /** Non-suspend stop for the VpnService stop paths (which are not coroutines). */
    @Synchronized
    fun stopNow() {
        val socket = routingSocket
        routingSocket = null
        proc.stop()
        if (socket != null) {
            socket.delete()
            File(socket.absolutePath + ".lock").delete()
        }
    }
    fun isRunning(): Boolean = proc.isRunning()
    /** What the core said, for the app log when the SOCKS port never opens. */
    fun diagnostics(): String = proc.diagnostics()
}
