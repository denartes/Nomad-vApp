package org.nomad.vapp

import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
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
    fun cortexDiagnosticsExtendTheExistingProbeCatalog() {
        val identifiers = ProbeCatalog.all.map(ProbeSpec::id)

        assertTrue(identifiers.containsAll(listOf(
            "environment",
            "jni",
            "linux-static",
            "linux-glibc",
            "cortex-runtime",
            "cortex-integrity",
            "debian-provision",
            "cortex-prepare",
            "cortex-static",
            "cortex-glibc",
            "debian-identification",
            "cortex-shell",
            "cortex-children",
            "cortex-paths",
            "cortex-temp-files",
            "cortex-persistence",
            "debian-packages",
            "cortex-termination"
        )))
        assertEquals(identifiers.size, identifiers.toSet().size)
    }
}
