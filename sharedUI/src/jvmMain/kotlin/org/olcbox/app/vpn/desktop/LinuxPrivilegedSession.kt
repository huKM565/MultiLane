package org.olcbox.app.vpn.desktop

import org.olcbox.app.desktop.DesktopPaths
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal data class LinuxPrivilegePlan(
    val name: String,
    val prefix: List<String>,
    val extraEnv: Map<String, String> = emptyMap(),
    val nonInteractive: Boolean = false
)

internal class LinuxPrivilegedSession(
    private val sessionDirProvider: () -> Path = {
        DesktopPaths.appDataDir().resolve("priv").resolve("session-${ProcessHandle.current().pid()}")
    },
    private val scriptPathProvider: () -> Path = {
        DesktopPaths.appDataDir().resolve("linux-priv-helper.sh")
    },
    private val planProvider: () -> List<LinuxPrivilegePlan> = LinuxPrivilege::elevationPlans,
    private val authTimeoutMs: Long = AUTH_TIMEOUT_MS,
    private val commandTimeoutMs: Long = COMMAND_TIMEOUT_MS,
) {
    private val lock = Any()
    private val nextId = AtomicInteger(1)
    private var helperProcess: Process? = null
    private var helperWriter: BufferedWriter? = null
    private var helperLines: LinkedBlockingQueue<String>? = null
    private var helperReaderThread: Thread? = null
    private var activeSessionDir: Path? = null

    fun isAlive(): Boolean = synchronized(lock) {
        helperProcess?.isAlive == true
    }

    fun ensureStarted(): Unit = synchronized(lock) {
        if (helperProcess?.isAlive == true) return
        cleanupDeadSessionLocked()

        val sessionDir = sessionDirProvider()
        Files.createDirectories(sessionDir)
        runCatching {
            Files.setPosixFilePermissions(sessionDir, PosixFilePermissions.fromString("rwx------"))
        }
        val scriptPath = scriptPathProvider()
        Files.createDirectories(scriptPath.parent)
        Files.writeString(scriptPath, HELPER_SCRIPT, StandardCharsets.UTF_8)
        runCatching {
            scriptPath.toFile().setExecutable(true, true)
        }

        val plans = planProvider()
        if (plans.isEmpty()) {
            error(
                "Linux TUN requires administrator privileges, but neither pkexec nor sudo was found on PATH"
            )
        }

        var lastFailure: String? = null
        var sawMissingAgent = false
        for (plan in plans) {
            val attempt = tryStartWithPlanLocked(plan, scriptPath, sessionDir)
            if (attempt.started) {
                activeSessionDir = sessionDir
                return
            }
            if (attempt.cancelled) {
                error("Administrator authentication was cancelled")
            }
            if (attempt.missingAgent) {
                sawMissingAgent = true
            }
            if (!attempt.detail.isNullOrBlank()) {
                lastFailure = "${plan.name}: ${attempt.detail}"
            }
        }

        if (sawMissingAgent) {
            error(
                "Linux TUN requires administrator privileges, but no polkit authentication agent or graphical askpass helper is available. Start a polkit agent or launch MultiLane with sudo."
            )
        }
        error(
            buildString {
                append("Failed to start privileged Linux TUN helper")
                if (!lastFailure.isNullOrBlank()) {
                    append(": ").append(lastFailure)
                }
            }
        )
    }

    fun run(command: List<String>): Pair<Int, String> = synchronized(lock) {
        require(command.isNotEmpty()) { "privileged command cannot be empty" }
        ensureStarted()
        val dir = activeSessionDir ?: error("privileged session directory is missing")
        val id = nextId.getAndIncrement()
        val outFile = dir.resolve("proc-$id.out")
        Files.write(outFile, ByteArray(0))
        try {
            writeRequestLocked("RUN $id ${command.size}", command)
            val reply = readReplyLocked("DONE $id ", commandTimeoutMs)
            val exitCode = reply.removePrefix("DONE $id ").trim().toIntOrNull() ?: 1
            val output = runCatching { Files.readString(outFile, StandardCharsets.UTF_8) }.getOrDefault("")
            exitCode to output
        } finally {
            runCatching { Files.deleteIfExists(outFile) }
        }
    }

    fun spawn(command: List<String>): Process = synchronized(lock) {
        require(command.isNotEmpty()) { "privileged command cannot be empty" }
        ensureStarted()
        val dir = activeSessionDir ?: error("privileged session directory is missing")
        val id = nextId.getAndIncrement()
        val outFile = dir.resolve("proc-$id.out")
        val pidFile = dir.resolve("proc-$id.pid")
        val exitFile = dir.resolve("proc-$id.exit")
        Files.deleteIfExists(pidFile)
        Files.deleteIfExists(exitFile)
        Files.write(outFile, ByteArray(0))
        writeRequestLocked("SPAWN $id ${command.size}", command)
        val reply = readReplyLocked("SPAWNED $id ", commandTimeoutMs)
        val pid = reply.removePrefix("SPAWNED $id ").trim().toLongOrNull() ?: 0L
        LinuxHelperProcess(
            id = id,
            pidValue = pid,
            outFile = outFile,
            exitFile = exitFile,
            isSessionAlive = ::isAlive,
            stopById = ::stopSpawned
        )
    }

    fun stopSpawned(id: Int) {
        synchronized(lock) {
            if (helperProcess?.isAlive != true) return
            runCatching {
                writeRequestLocked("STOP $id", emptyList())
                readReplyLocked("STOPPED $id", STOP_TIMEOUT_MS)
            }
        }
    }

    fun close() = synchronized(lock) {
        val process = helperProcess
        if (process != null && process.isAlive) {
            runCatching {
                writeRequestLocked("QUIT", emptyList())
                process.waitFor(3, TimeUnit.SECONDS)
            }
            if (process.isAlive) {
                process.destroy()
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(1, TimeUnit.SECONDS)
                }
            }
        }
        cleanupDeadSessionLocked()
    }

    private data class StartAttempt(
        val started: Boolean,
        val cancelled: Boolean = false,
        val missingAgent: Boolean = false,
        val detail: String? = null
    )

    private fun tryStartWithPlanLocked(
        plan: LinuxPrivilegePlan,
        scriptPath: Path,
        sessionDir: Path
    ): StartAttempt {
        val fullCommand = plan.prefix + listOf("/bin/sh", scriptPath.toString(), sessionDir.toString())
        val builder = ProcessBuilder(fullCommand).redirectErrorStream(true)
        builder.environment()["NO_PROXY"] = "127.0.0.1,localhost"
        builder.environment()["no_proxy"] = "127.0.0.1,localhost"
        plan.extraEnv.forEach { (k, v) -> builder.environment()[k] = v }

        val process = try {
            builder.start()
        } catch (e: Exception) {
            return StartAttempt(started = false, detail = e.message)
        }

        val queue = LinkedBlockingQueue<String>()
        val readerThread = Thread({
            try {
                BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        queue.put(line)
                    }
                }
            } catch (_: Exception) {
            } finally {
                queue.offer(EOF_SENTINEL)
            }
        }, "multilane-priv-helper-reader").apply {
            isDaemon = true
            start()
        }

        val timeoutMs = if (plan.nonInteractive) NON_INTERACTIVE_TIMEOUT_MS else authTimeoutMs
        val deadline = System.currentTimeMillis() + timeoutMs
        val preReadyLines = mutableListOf<String>()
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtMost(200L).coerceAtLeast(1L)
            val line = try {
                queue.poll(remaining, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                process.destroyForcibly()
                Thread.currentThread().interrupt()
                return StartAttempt(started = false, cancelled = true, detail = "interrupted")
            } ?: continue

            if (line == READY_LINE) {
                helperProcess = process
                helperWriter = BufferedWriter(OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8))
                helperLines = queue
                helperReaderThread = readerThread
                return StartAttempt(started = true)
            }
            if (line == EOF_SENTINEL) {
                val exitCode = runCatching {
                    process.waitFor(2, TimeUnit.SECONDS)
                    process.exitValue()
                }.getOrDefault(-1)
                val output = preReadyLines.joinToString("\n").trim()
                val cancelled = isAuthenticationCancelled(plan.name, exitCode, output)
                val missingAgent = isMissingAuthAgent(output)
                return StartAttempt(
                    started = false,
                    cancelled = cancelled,
                    missingAgent = missingAgent,
                    detail = output.ifBlank { "exited with code $exitCode" }
                )
            }
            preReadyLines += line
        }

        process.destroyForcibly()
        return StartAttempt(
            started = false,
            detail = "timed out waiting for administrator authentication"
        )
    }

    private fun writeRequestLocked(header: String, args: List<String>) {
        val writer = helperWriter ?: error("privileged helper is not running")
        try {
            writer.write(header)
            writer.newLine()
            for (arg in args) {
                require('\n' !in arg && '\r' !in arg) { "privileged argument cannot contain line breaks" }
                writer.write(arg)
                writer.newLine()
            }
            writer.flush()
        } catch (e: Exception) {
            cleanupDeadSessionLocked()
            throw IllegalStateException("privileged helper communication failed: ${e.message}", e)
        }
    }

    private fun readReplyLocked(prefix: String, timeoutMs: Long): String {
        val queue = helperLines ?: error("privileged helper is not running")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtMost(200L).coerceAtLeast(1L)
            val line = queue.poll(remaining, TimeUnit.MILLISECONDS) ?: continue
            if (line == EOF_SENTINEL) {
                cleanupDeadSessionLocked()
                error("privileged helper exited unexpectedly")
            }
            if (line.startsWith(prefix)) {
                return line
            }
        }
        error("timed out waiting for privileged helper response ($prefix)")
    }

    private fun cleanupDeadSessionLocked() {
        runCatching { helperWriter?.close() }
        helperWriter = null
        helperLines = null
        helperReaderThread = null
        helperProcess = null
        activeSessionDir?.let { dir ->
            runCatching {
                if (Files.exists(dir)) {
                    Files.walk(dir).use { paths ->
                        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                    }
                }
            }
        }
        activeSessionDir = null
    }

    internal companion object {
        const val AUTH_TIMEOUT_MS = 120_000L
        const val COMMAND_TIMEOUT_MS = 30_000L
        const val STOP_TIMEOUT_MS = 10_000L
        const val NON_INTERACTIVE_TIMEOUT_MS = 3_000L
        private const val READY_LINE = "READY"
        private const val EOF_SENTINEL = "\u0000EOF\u0000"

        internal fun isAuthenticationCancelled(planName: String, exitCode: Int, output: String): Boolean {
            val lower = output.lowercase()
            if (lower.contains("request dismissed") ||
                lower.contains("dismissed") ||
                lower.contains("cancelled") ||
                lower.contains("canceled") ||
                lower.contains("no password was provided")
            ) {
                return true
            }
            return planName == "pkexec" && exitCode == 126 && !isMissingAuthAgent(output)
        }

        internal fun isMissingAuthAgent(output: String): Boolean {
            val lower = output.lowercase()
            return lower.contains("no authentication agent found") ||
                lower.contains("cannot launch daemon") ||
                lower.contains("cannot open display") ||
                lower.contains("unable to connect to")
        }

        internal val HELPER_SCRIPT = """
            #!/bin/sh
            set -u
            umask 022
            export NO_PROXY="127.0.0.1,localhost"
            export no_proxy="127.0.0.1,localhost"
            session_dir="${'$'}1"
            mkdir -p "${'$'}session_dir"

            stop_pid_file() {
              pf="${'$'}1"
              [ -f "${'$'}pf" ] || return 0
              pid=${'$'}(cat "${'$'}pf" 2>/dev/null || true)
              [ -n "${'$'}pid" ] || return 0
              if kill -0 "${'$'}pid" 2>/dev/null; then
                kill -INT "${'$'}pid" 2>/dev/null || true
                t=0
                while [ "${'$'}t" -lt 15 ] && kill -0 "${'$'}pid" 2>/dev/null; do
                  sleep 0.1
                  t=${'$'}((t + 1))
                done
                if kill -0 "${'$'}pid" 2>/dev/null; then
                  kill -TERM "${'$'}pid" 2>/dev/null || true
                  t=0
                  while [ "${'$'}t" -lt 15 ] && kill -0 "${'$'}pid" 2>/dev/null; do
                    sleep 0.1
                    t=${'$'}((t + 1))
                  done
                fi
                if kill -0 "${'$'}pid" 2>/dev/null; then
                  kill -KILL "${'$'}pid" 2>/dev/null || true
                fi
              fi
            }

            cleanup_all() {
              for pf in "${'$'}session_dir"/proc-*.pid; do
                [ -f "${'$'}pf" ] || continue
                stop_pid_file "${'$'}pf"
              done
            }

            trap 'cleanup_all; exit 0' TERM INT HUP EXIT

            printf 'READY\n'

            while IFS= read -r header; do
              [ -n "${'$'}header" ] || continue
              set -- ${'$'}header
              op="${'$'}{1:-}"
              case "${'$'}op" in
                QUIT)
                  cleanup_all
                  printf 'BYE\n'
                  exit 0
                  ;;
                PING)
                  printf 'PONG\n'
                  ;;
                RUN)
                  id="${'$'}2"
                  argc="${'$'}3"
                  out_file="${'$'}session_dir/proc-${'$'}id.out"
                  i=0
                  set --
                  while [ "${'$'}i" -lt "${'$'}argc" ]; do
                    IFS= read -r arg || exit 0
                    set -- "${'$'}@" "${'$'}arg"
                    i=${'$'}((i + 1))
                  done
                  rc=0
                  "${'$'}@" >"${'$'}out_file" 2>&1 </dev/null || rc=${'$'}?
                  printf 'DONE %s %s\n' "${'$'}id" "${'$'}rc"
                  ;;
                SPAWN)
                  id="${'$'}2"
                  argc="${'$'}3"
                  out_file="${'$'}session_dir/proc-${'$'}id.out"
                  pid_file="${'$'}session_dir/proc-${'$'}id.pid"
                  exit_file="${'$'}session_dir/proc-${'$'}id.exit"
                  i=0
                  set --
                  while [ "${'$'}i" -lt "${'$'}argc" ]; do
                    IFS= read -r arg || exit 0
                    set -- "${'$'}@" "${'$'}arg"
                    i=${'$'}((i + 1))
                  done
                  (
                    "${'$'}@" >"${'$'}out_file" 2>&1 </dev/null &
                    child_pid=${'$'}!
                    printf '%s\n' "${'$'}child_pid" >"${'$'}pid_file.tmp"
                    mv -f "${'$'}pid_file.tmp" "${'$'}pid_file"
                    rc=0
                    wait "${'$'}child_pid" || rc=${'$'}?
                    printf '%s\n' "${'$'}rc" >"${'$'}exit_file.tmp"
                    mv -f "${'$'}exit_file.tmp" "${'$'}exit_file"
                  ) &
                  w=0
                  while [ ! -f "${'$'}pid_file" ] && [ "${'$'}w" -lt 200 ]; do
                    sleep 0.01
                    w=${'$'}((w + 1))
                  done
                  spid=${'$'}(cat "${'$'}pid_file" 2>/dev/null || printf '0')
                  printf 'SPAWNED %s %s\n' "${'$'}id" "${'$'}spid"
                  ;;
                STOP)
                  id="${'$'}2"
                  stop_pid_file "${'$'}session_dir/proc-${'$'}id.pid"
                  printf 'STOPPED %s\n' "${'$'}id"
                  ;;
              esac
            done
        """.trimIndent()
    }
}

internal class LinuxHelperProcess(
    private val id: Int,
    private val pidValue: Long,
    private val outFile: Path,
    private val exitFile: Path,
    private val isSessionAlive: () -> Boolean,
    private val stopById: (Int) -> Unit,
) : Process() {
    private val stream = FollowedFile(outFile, alive = ::isAlive)

    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

    override fun getInputStream(): InputStream = stream

    override fun getErrorStream(): InputStream = InputStream.nullInputStream()

    override fun waitFor(): Int {
        while (isAlive) {
            Thread.sleep(50)
        }
        return readExitCode()
    }

    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        val deadline = System.nanoTime() + unit.toNanos(timeout)
        while (isAlive) {
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0L) return false
            Thread.sleep(minOf(50L, TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)))
        }
        return true
    }

    override fun exitValue(): Int {
        if (isAlive) throw IllegalThreadStateException("process has not exited")
        return readExitCode()
    }

    override fun destroy() {
        stopById(id)
    }

    override fun destroyForcibly(): Process {
        stopById(id)
        return this
    }

    override fun isAlive(): Boolean {
        if (Files.exists(exitFile)) return false
        return isSessionAlive()
    }

    override fun pid(): Long = pidValue

    override fun toHandle(): ProcessHandle =
        if (pidValue > 0L) {
            ProcessHandle.of(pidValue).orElseThrow {
                UnsupportedOperationException("process handle is unavailable")
            }
        } else {
            throw UnsupportedOperationException("process handle is unavailable")
        }

    private fun readExitCode(): Int {
        return runCatching {
            Files.readString(exitFile, StandardCharsets.UTF_8).trim().toInt()
        }.getOrDefault(1)
    }
}
