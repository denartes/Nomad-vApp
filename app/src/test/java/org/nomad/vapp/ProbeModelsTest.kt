package org.nomad.vapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeModelsTest {
    @Test
    fun diagnosticsIncludeCapturedProcessOutputAndExitStatus() {
        val spec = ProbeSpec("probe", "Probe", "execve")
        val result = ProbeResult(
            spec,
            ProbeState.FAILED,
            "System call: execve(path)\nstdout:\nchild output\nstderr:\nloader error\nexit_status=127\n",
            15
        )

        val diagnostics = result.diagnostics()
        assertTrue(diagnostics.contains("Test identifier: probe"))
        assertTrue(diagnostics.contains("System calls attempted: execve(path)"))
        assertTrue(diagnostics.contains("Standard output:\nchild output"))
        assertTrue(diagnostics.contains("Standard error:\nloader error"))
        assertTrue(diagnostics.contains("Exit status: 127"))
        assertTrue(diagnostics.contains("Execution duration: 15ms"))
    }

    @Test
    fun diagnosticsMarkProcessFieldsNotApplicableForMetadataOnlyProbe() {
        val result = ProbeResult(
            ProbeSpec("environment", "Environment", "Android APIs"),
            ProbeState.PASSED,
            "API=35\n",
            3
        )

        val diagnostics = result.diagnostics()
        assertTrue(diagnostics.contains("System calls attempted: <none reported>"))
        assertTrue(diagnostics.contains("Standard output: <not applicable; no child process>"))
        assertTrue(diagnostics.contains("Standard error: <not applicable; no child process>"))
        assertTrue(diagnostics.contains("Exit status: <not applicable; no child process>"))
    }

    @Test
    fun catalogIncludesQemuHengeRuntimeInspectionWithoutClaimingExecution() {
        val probe = ProbeCatalog.all.single { it.id == "qemu-henge" }

        assertTrue(probe.title.contains("QEMU-Henge"))
        assertTrue(probe.mechanism.contains("bounded version output"))
    }

    @Test
    fun qemuHengeVersionMarkerRecognizesPinnedBuildVersion() {
        assertEquals(
            "henge-11.1.3-deadbeef42",
            qemuHengeVersionMarker("QEMU emulator version 11.1.3 (henge-11.1.3-deadbeef42)")
        )
        assertNull(qemuHengeVersionMarker("QEMU emulator version 11.1.3"))
    }
}
