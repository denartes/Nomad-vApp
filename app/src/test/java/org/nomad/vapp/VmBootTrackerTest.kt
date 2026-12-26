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
            assertTrue(healthy.contains("Health check PASS: PID 1 executable"))
            assertTrue(healthy.contains("NOMAD_VM_READY_test"))
            assertFalse(healthy.contains("Health check FAIL"))
            file("/etc/apk/world").writeText("alpine-base=3.22.8-r0\n")
            assertTrue(run().contains("NOMAD_VM_READY_test"))
            file("/proc/1/comm").writeText("sh\n")
            val unhealthy = run()
            assertTrue(unhealthy.contains("Health check FAIL: PID 1 name"))
            assertTrue(unhealthy.contains("NOMAD_VM_UNHEALTHY_test"))
        } finally {
            root.deleteRecursively()
        }
    }
}
