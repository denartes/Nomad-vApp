// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class VmBootTrackerTest {
    @Test
    fun readyRequiresResponseToShellProbeNotAnEchoOrLoginBanner() {
        val tracker = VmBootTracker("abc123")
        assertEquals(VmBootTracker.Phase.KERNEL, tracker.accept("Linux version 6.12").phase)
        assertEquals(VmBootTracker.Phase.USERSPACE, tracker.accept("Run /init as init process").phase)
        assertNull(tracker.accept("Welcome to Alpine Linux\nlogin:").phase)
        val shell = tracker.accept("\nlocalhost:~# ")
        assertEquals(VmBootTracker.Phase.SHELL, shell.phase)
        assertTrue(shell.sendProbe)
        assertNull(tracker.accept(tracker.probeCommand).phase)
        assertNull(tracker.accept("\nNOMAD_VM_READY_").phase)
        assertEquals(VmBootTracker.Phase.READY, tracker.accept("abc123\n").phase)
        assertFalse(tracker.accept("another line").sendProbe)
    }

    @Test
    fun panicAndStoppingDoNotBecomeReady() {
        val panic = VmBootTracker("test")
        assertEquals(VmBootTracker.Phase.FAILED, panic.accept("Kernel panic - not syncing").phase)
        assertNull(panic.accept("\nlocalhost:~# ").phase)
        val stopping = VmBootTracker("test")
        stopping.stop()
        assertNull(stopping.accept("Linux version 6").phase)
        stopping.stopped()
        assertEquals(VmBootTracker.Phase.STOPPED, stopping.phase)
    }

    @Test
    fun shellPromptRetriesAreBoundedWithoutAssumingReadiness() {
        val tracker = VmBootTracker("test")
        assertTrue(tracker.accept("\nlocalhost:~# ").sendProbe)
        repeat(2) { assertTrue(tracker.accept("\nNOMAD_VM_UNHEALTHY_test\n").sendProbe) }
        val exhausted = tracker.accept("\nNOMAD_VM_UNHEALTHY_test\n")
        assertFalse(exhausted.sendProbe)
        assertEquals(VmBootTracker.Phase.UNHEALTHY, exhausted.phase)
        assertFalse(tracker.isGuestHealthy())
    }

    @Test
    fun recoveryShellNeverBecomesReady() {
        val tracker = VmBootTracker("test")
        val recovery = tracker.accept(
            "/sbin/init not found in new root\nLaunching emergency recovery shell\n" +
                "sh: can't access tty; job control turned off\nlocalhost:~# "
        )
        assertEquals(VmBootTracker.Phase.RECOVERY, recovery.phase)
        assertFalse(recovery.sendProbe)
        assertFalse(tracker.isGuestHealthy())
    }

    @Test
    fun recoveryShellRevokesPreviouslyReadyGuest() {
        val tracker = VmBootTracker("test")
        tracker.accept("\nlocalhost:~# ")
        tracker.accept("\nNOMAD_VM_READY_test\n")
        assertEquals(
            VmBootTracker.Phase.RECOVERY,
            tracker.accept("Launching initramfs emergency recovery shell.\n").phase
        )
        assertFalse(tracker.isGuestHealthy())
    }

    @Test
    fun readinessMarkerMustBeWholeLineAndFollowHealthProbe() {
        val tracker = VmBootTracker("test")
        tracker.accept("\nlocalhost:~# ")
        assertNull(tracker.accept("prefix NOMAD_VM_READY_test suffix\n").phase)
        assertNull(tracker.accept("\nNOMAD_VM_READY_test").phase)
        assertEquals(VmBootTracker.Phase.READY, tracker.accept("\r\n").phase)
    }

    @Test
    fun echoedPromptsDoNotTriggerConcurrentProbes() {
        val tracker = VmBootTracker("test")
        assertTrue(tracker.accept("\nlocalhost:~# ").sendProbe)
        assertFalse(tracker.accept("\nlocalhost:~# ").sendProbe)
        assertFalse(tracker.accept(tracker.probeCommand).sendProbe)
        assertEquals(VmBootTracker.Phase.READY, tracker.accept("\nNOMAD_VM_READY_test\n").phase)
    }

    @Test
    fun serialPromptSplitAcrossChunksSchedulesReadinessProbeOnce() {
        val tracker = VmBootTracker("chunks")
        val filter = SerialTextFilter()

        assertEquals(
            VmBootTracker.Phase.KERNEL,
            tracker.accept(filter.accept("Linux version 6.12\n")).phase
        )
        assertNull(tracker.accept(filter.accept("\u001b[32mlocalhost:~")).phase)
        val prompt = tracker.accept(filter.accept("# "))

        assertEquals(VmBootTracker.Phase.SHELL, prompt.phase)
        assertTrue(prompt.sendProbe)
        assertEquals(1, tracker.probeAttempts())
        assertFalse(tracker.accept("localhost:~# ").sendProbe)
    }

    @Test
    fun bootLogLineEndingInPromptCharacterDoesNotDispatchProbe() {
        val tracker = VmBootTracker("not-a-prompt")

        assertNull(tracker.accept("Kernel warning: value is #\n").phase)
        assertFalse(tracker.accept("Boot warning #\n").sendProbe)
        assertEquals(VmBootTracker.Phase.STARTING, tracker.phase)
    }

    @Test
    fun missingProbeOutputRetriesAndEventuallyFailsClosed() {
        val tracker = VmBootTracker("timeout")
        assertTrue(tracker.accept("\nlocalhost:~# ").sendProbe)

        val secondAttempt = tracker.readinessProbeTimedOut()
        assertEquals(VmBootTracker.Phase.SHELL, secondAttempt.phase)
        assertTrue(secondAttempt.sendProbe)
        assertEquals(2, tracker.probeAttempts())

        val thirdAttempt = tracker.readinessProbeTimedOut()
        assertEquals(VmBootTracker.Phase.SHELL, thirdAttempt.phase)
        assertTrue(thirdAttempt.sendProbe)
        assertEquals(3, tracker.probeAttempts())

        val exhausted = tracker.readinessProbeTimedOut()
        assertEquals(VmBootTracker.Phase.UNHEALTHY, exhausted.phase)
        assertFalse(exhausted.sendProbe)
        assertFalse(tracker.isGuestHealthy())
    }

    @Test
    fun newTrackerAfterFullVmRestartHasNoStaleReadinessOrProbeState() {
        val oldTracker = VmBootTracker("old")
        oldTracker.accept("\nlocalhost:~# ")
        oldTracker.accept("\nNOMAD_VM_READY_old\n")
        assertTrue(oldTracker.isGuestHealthy())

        val restartedTracker = VmBootTracker("new")
        assertEquals(VmBootTracker.Phase.STARTING, restartedTracker.phase)
        assertEquals(0, restartedTracker.probeAttempts())
        assertFalse(restartedTracker.isGuestHealthy())
        assertNull(restartedTracker.accept("\nNOMAD_VM_READY_old\n").phase)
        assertTrue(restartedTracker.accept("\nlocalhost:~# ").sendProbe)
    }

    @Test
    fun failedHealthProbeCanRecoverOnRetry() {
        val tracker = VmBootTracker("test")
        tracker.accept("\nlocalhost:~# ")
        assertTrue(tracker.accept("\nNOMAD_VM_UNHEALTHY_test\n").sendProbe)
        assertFalse(tracker.isGuestHealthy())
        assertEquals(VmBootTracker.Phase.READY, tracker.accept("\nNOMAD_VM_READY_test\n").phase)
    }

    @Test
    fun busyboxInitHealthProbeReportsEachResult() {
        val root = Files.createTempDirectory("nomad-alpine-health").toFile()
        try {
            fun file(path: String) = root.resolve(path.removePrefix("/"))
            fun create(path: String, text: String = "") {
                file(path).apply {
                    checkNotNull(parentFile).mkdirs()
                    writeText(text)
                    setExecutable(true)
                }
            }
            create("/bin/busybox")
            create("/sbin/openrc")
            create("/etc/alpine-release", "3.22.8\n")
            create("/etc/apk/world", "alpine-base\n")
            create("/proc/1/comm", "init\n")
            create("/proc/1/root/etc/alpine-release", "3.22.8\n")
            create("/bin/apk")
            create("/bin/ip")
            create("/bin/blkid")
            checkNotNull(file("/sbin/init").parentFile).mkdirs()
            Files.createSymbolicLink(file("/sbin/init").toPath(), file("/bin/busybox").toPath())
            Files.createSymbolicLink(file("/proc/1/exe").toPath(), file("/bin/busybox").toPath())
            val paths = listOf(
                "/proc/1/root/etc/alpine-release", "/etc/alpine-release", "/etc/apk/world",
                "/proc/1/comm", "/proc/1/exe", "/sbin/openrc-init", "/sbin/openrc", "/sbin/init"
            )
            val pathsRegex = Regex(paths.joinToString("|") { Regex.escape(it) })
            val probe = pathsRegex.replace(VmBootTracker("test").probeCommand) {
                file(it.value).absolutePath
            }
            fun run(): String {
                val process = ProcessBuilder("sh", "-c", probe).redirectErrorStream(true).apply {
                    environment()["PATH"] = "${file("/bin").absolutePath}:/usr/bin:/bin"
                }.start()
                val output = process.inputStream.bufferedReader().readText()
                assertEquals(0, process.waitFor())
                return output
            }
            val healthy = run()
            assertTrue(healthy.contains("PASS: PID 1 executable"))
            assertTrue(healthy.contains("NOMAD_VM_READY_test"))
            assertTrue(healthy.contains("NOMAD_VM_PROBE_EXIT_test_0"))
            assertFalse(healthy.contains("Health check FAIL"))
            file("/etc/apk/world").writeText("alpine-base=3.22.8-r0\n")
            assertTrue(run().contains("NOMAD_VM_READY_test"))
            file("/proc/1/comm").writeText("sh\n")
            val unhealthy = run()
            assertTrue(unhealthy.contains("FAIL: PID 1 name"))
            assertTrue(unhealthy.contains("NOMAD_VM_UNHEALTHY_test"))
            assertTrue(unhealthy.contains("NOMAD_VM_PROBE_EXIT_test_1"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun persistentRootHealthProbeParsesBusyboxBlkidAndDistinguishesProbeFailures() {
        val root = Files.createTempDirectory("nomad-persistent-health").toFile()
        val uuid = "00299830-11af-4280-b8d9-14f48d004dbe"
        try {
            fun file(path: String) = root.resolve(path.removePrefix("/"))
            fun create(path: String, text: String = "") {
                file(path).apply {
                    checkNotNull(parentFile).mkdirs()
                    writeText(text)
                    setExecutable(true)
                }
            }
            create("/bin/busybox")
            create("/sbin/openrc")
            create("/etc/alpine-release", "3.22.8\n")
            create("/etc/apk/world", "alpine-base\n")
            create("/proc/1/comm", "init\n")
            create("/proc/1/root/etc/alpine-release", "3.22.8\n")
            create("/proc/mounts", "/dev/vda2 / ext4 rw,relatime 0 0\n")
            create("/proc/cmdline", "console=ttyAMA0 root=UUID=$uuid rootfstype=ext4\n")
            create("/bin/apk")
            create("/bin/ip")
            create(
                "/bin/blkid",
                "#!/bin/sh\nprintf '%s\\n' '/dev/vda2: UUID=\"$uuid\" TYPE=\"ext4\"'\n"
            )
            checkNotNull(file("/sbin/init").parentFile).mkdirs()
            Files.createSymbolicLink(file("/sbin/init").toPath(), file("/bin/busybox").toPath())
            Files.createSymbolicLink(file("/proc/1/exe").toPath(), file("/bin/busybox").toPath())

            val procPaths = listOf(
                "/proc/1/root/etc/alpine-release", "/etc/alpine-release", "/etc/apk/world",
                "/proc/1/comm", "/proc/1/exe", "/proc/mounts", "/proc/cmdline",
                "/sbin/openrc-init", "/sbin/openrc", "/sbin/init"
            )
            val pathsRegex = Regex(procPaths.joinToString("|") { Regex.escape(it) })
            val probe = pathsRegex.replace(VmBootTracker("persist", uuid).probeCommand) {
                file(it.value).absolutePath
            }
            fun runProbe(): String {
                val process = ProcessBuilder("sh", "-c", probe)
                    .redirectErrorStream(true)
                    .apply {
                        environment()["PATH"] = "${file("/bin").absolutePath}:/usr/bin:/bin"
                    }
                    .start()
                val output = process.inputStream.bufferedReader().readText()
                assertEquals(0, process.waitFor())
                return output
            }

            val healthy = runProbe()
            assertTrue(healthy.contains("PASS: persistent ext4 root"))
            assertTrue(healthy.contains("NOMAD_VM_READY_persist"))

            file("/bin/blkid").writeText(
                "#!/bin/sh\nprintf '%s\\n' '/dev/vda2: UUID=\"$uuid\"'\n"
            )
            file("/bin/blkid").setExecutable(true)
            val unsupported = runProbe()
            assertTrue(unsupported.contains("missing/unsupported root UUID or TYPE"))
            assertTrue(unsupported.contains("NOMAD_VM_UNHEALTHY_persist"))

            file("/bin/blkid").writeText(
                "#!/bin/sh\nprintf '%s\\n' '/dev/vda2: UUID=\"$uuid\" TYPE=\"xfs\"'\n"
            )
            file("/bin/blkid").setExecutable(true)
            val unsupportedType = runProbe()
            assertTrue(unsupportedType.contains("TYPE unsupported"))
            assertTrue(unsupportedType.contains("NOMAD_VM_UNHEALTHY_persist"))

            file("/bin/blkid").writeText("#!/bin/sh\nexit 2\n")
            file("/bin/blkid").setExecutable(true)
            val failed = runProbe()
            assertTrue(failed.contains("FAIL: root blkid failed"))
            assertTrue(failed.contains("NOMAD_VM_UNHEALTHY_persist"))
        } finally {
            root.deleteRecursively()
        }
    }
}
