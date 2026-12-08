package org.olcbox.app.vpn.desktop

import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinuxPrivilegedSessionTest {
    init {
        assumeTrue(System.getProperty("os.name").startsWith("Linux"))
    }

    @Test
    fun singleHelperSessionHandlesMultipleRunsSpawnsAndSpacesInArgs() {
        val root = Files.createTempDirectory("multilane-priv-session")
        val planInvocations = AtomicInteger(0)
        val session = LinuxPrivilegedSession(
            sessionDirProvider = { root.resolve("dir with spaces/session") },
            scriptPathProvider = { root.resolve("dir with spaces/helper.sh") },
            planProvider = {
                planInvocations.incrementAndGet()
                listOf(LinuxPrivilegePlan("direct", emptyList()))
            }
        )
        try {
            val (rc1, out1) = session.run(listOf("/bin/sh", "-c", "printf '%s|%s' \"$1\" \"$2\"", "sh", "hello world", "a'b"))
            assertEquals(0, rc1)
            assertEquals("hello world|a'b", out1)

            val (rc2, out2) = session.run(listOf("/bin/sh", "-c", "echo second && exit 7"))
            assertEquals(7, rc2)
            assertEquals("second", out2.trim())

            val proc = session.spawn(listOf("/bin/sh", "-c", "echo started; sleep 30"))
            assertTrue(proc.isAlive)
            assertTrue(proc.pid() > 0L)
            val firstLine = proc.inputStream.bufferedReader().readLine()
            assertEquals("started", firstLine)

            proc.destroy()
            assertTrue(proc.waitFor(5, TimeUnit.SECONDS))
            assertFalse(proc.isAlive)

            assertEquals(1, planInvocations.get())
        } finally {
            session.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun spawnWaitsForSlowElevationBeforeReturning() {
        val root = Files.createTempDirectory("multilane-priv-slow-auth")
        val fakeElevator = root.resolve("slow-pkexec.sh")
        Files.writeString(
            fakeElevator,
            "#!/bin/sh\nsleep 1\nexec \"\$@\"\n"
        )
        fakeElevator.toFile().setExecutable(true)

        val session = LinuxPrivilegedSession(
            sessionDirProvider = { root.resolve("session") },
            scriptPathProvider = { root.resolve("helper.sh") },
            planProvider = {
                listOf(LinuxPrivilegePlan("pkexec", listOf(fakeElevator.toString())))
            }
        )
        try {
            val startedAt = System.currentTimeMillis()
            val proc = session.spawn(listOf("/bin/sh", "-c", "echo ready-now"))
            val elapsed = System.currentTimeMillis() - startedAt
            assertTrue(elapsed >= 900L, "expected spawn to wait for auth delay, elapsed=$elapsed")
            val output = proc.inputStream.bufferedReader().use { it.readText() }.trim()
            assertEquals("ready-now", output)
            assertTrue(proc.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, proc.exitValue())
        } finally {
            session.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun fallsBackWhenPolkitAgentIsMissing() {
        val root = Files.createTempDirectory("multilane-priv-fallback")
        val missingAgent = root.resolve("fake-pkexec.sh")
        Files.writeString(
            missingAgent,
            "#!/bin/sh\necho 'Error executing command as another user: No authentication agent found.' >&2\nexit 127\n"
        )
        missingAgent.toFile().setExecutable(true)

        val session = LinuxPrivilegedSession(
            sessionDirProvider = { root.resolve("session") },
            scriptPathProvider = { root.resolve("helper.sh") },
            planProvider = {
                listOf(
                    LinuxPrivilegePlan("pkexec", listOf(missingAgent.toString())),
                    LinuxPrivilegePlan("sudo-askpass", emptyList())
                )
            }
        )
        try {
            val (rc, out) = session.run(listOf("/bin/sh", "-c", "echo fallback-ok"))
            assertEquals(0, rc)
            assertEquals("fallback-ok", out.trim())
        } finally {
            session.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun stopsImmediatelyWhenUserCancelsAuthentication() {
        val root = Files.createTempDirectory("multilane-priv-cancel")
        val cancelledPkexec = root.resolve("cancel-pkexec.sh")
        Files.writeString(
            cancelledPkexec,
            "#!/bin/sh\necho 'Error executing command as another user: Request dismissed' >&2\nexit 126\n"
        )
        cancelledPkexec.toFile().setExecutable(true)

        val fallbackRan = root.resolve("fallback-ran")
        val fallback = root.resolve("fallback.sh")
        Files.writeString(
            fallback,
            "#!/bin/sh\ntouch '$fallbackRan'\nexec \"\$@\"\n"
        )
        fallback.toFile().setExecutable(true)

        val session = LinuxPrivilegedSession(
            sessionDirProvider = { root.resolve("session") },
            scriptPathProvider = { root.resolve("helper.sh") },
            planProvider = {
                listOf(
                    LinuxPrivilegePlan("pkexec", listOf(cancelledPkexec.toString())),
                    LinuxPrivilegePlan("sudo-askpass", listOf(fallback.toString()))
                )
            }
        )
        try {
            val err = assertFailsWith<IllegalStateException> {
                session.ensureStarted()
            }
            assertTrue(err.message.orEmpty().contains("cancelled", ignoreCase = true))
            assertFalse(Files.exists(fallbackRan))
        } finally {
            session.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun closeTerminatesSpawnedBackgroundProcesses() {
        val root = Files.createTempDirectory("multilane-priv-close")
        val session = LinuxPrivilegedSession(
            sessionDirProvider = { root.resolve("session") },
            scriptPathProvider = { root.resolve("helper.sh") },
            planProvider = { listOf(LinuxPrivilegePlan("direct", emptyList())) }
        )
        try {
            val proc = session.spawn(listOf("/bin/sh", "-c", "sleep 60"))
            val pid = proc.pid()
            assertTrue(pid > 0L)
            assertTrue(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))

            session.close()

            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) {
                Thread.sleep(50)
            }
            assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        } finally {
            session.close()
            root.toFile().deleteRecursively()
        }
    }
}
