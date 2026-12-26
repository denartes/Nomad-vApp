// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
        repeat(3) { assertTrue(tracker.accept("\nlocalhost:~# ").sendProbe) }
        assertFalse(tracker.accept("\nlocalhost:~# ").sendProbe)
        assertEquals(VmBootTracker.Phase.SHELL, tracker.phase)
        assertEquals(VmBootTracker.Phase.READY, tracker.accept("\nNOMAD_VM_READY_test\n").phase)
    }
}
