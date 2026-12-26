// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import java.util.Base64
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class GuestCommandProtocolTest {
    private val deviceToken = "9d347afc76004a028e1962e7be680bdb"
    private val deviceResponse =
        "NOMAD_BEGIN_9d347afc76004a028e1962e7be680bdb\n" +
            "TGludXggbG9jYWxob3N0IDYuMTIuMTE1LTAtdmlydCAjMS1BbHBpbmUgU01QIFBSRUVNUFRfRFlOQU1JQyAyMDI2LTExLTAxIDEwOjM0OjA2IGFhcmNoNjQgTGludXgK\n" +
            "NOMAD_STDERR_9d347afc76004a028e1962e7be680bdb\n\n" +
            "NOMAD_EXIT_9d347afc76004a028e1962e7be680bdb_0\n"

    @Test
    fun capturedDeviceResponseCompletesAcrossAllFragmentSizesAndCrLf() {
        for (lineEnding in listOf("\n", "\r\n")) {
            val response = deviceResponse.replace("\n", lineEnding)
            for (size in 1..response.length) {
                val capture = GuestCommandCapture(deviceToken)
                response.chunked(size).forEach { capture.accept(it) }
                val result = checkNotNull(capture.await(10))
                assertEquals(
                    "Linux localhost 6.12.115-0-virt #1-Alpine SMP PREEMPT_DYNAMIC 2026-11-01 10:34:06 aarch64 Linux\n",
                    result.stdout
                )
                assertEquals("", result.stderr)
                assertEquals(0, result.exitCode)
            }
        }
    }

    @Test
    fun ignoresEchoAndHandlesFragmentedAnsiInProtocol() {
        val capture = GuestCommandCapture(deviceToken)
        val input = GuestCommandCapture.shellCommand(deviceToken, "uname -a") +
            "echo NOMAD_BEGIN_${deviceToken} not a marker\r\n" +
            deviceResponse.replace("NOMAD_", "NOM\u001b[31mAD_").replace("\n", "\r\n")
        input.chunked(2).forEach { capture.accept(it) }
        assertEquals(0, capture.await(10)?.exitCode)
        assertTrue(capture.await(10)!!.stdout.startsWith("Linux localhost"))
    }

    @Test
    fun completesAsSoonAsExitMarkerIsTerminated() {
        val capture = GuestCommandCapture(deviceToken)
        assertNull(capture.accept(deviceResponse.dropLast(1)))
        assertEquals(0, capture.accept("\n")?.exitCode)
        assertEquals(0, capture.await(0)?.exitCode)
    }

    @Test
    fun handlesEmptyStreamsAndNonzeroExitInOneRead() {
        val capture = GuestCommandCapture(deviceToken)
        val result = capture.accept(
            "NOMAD_BEGIN_$deviceToken\r\n\r\nNOMAD_STDERR_$deviceToken\r\n\r\n" +
                "NOMAD_EXIT_${deviceToken}_17\r\n"
        )
        assertEquals("", result?.stdout)
        assertEquals("", result?.stderr)
        assertEquals(17, result?.exitCode)
        assertEquals(17, capture.await(10)?.exitCode)
    }

    @Test
    fun timeoutAndCancellationAreDistinctAndCancellationIsTerminal() {
        val capture = GuestCommandCapture(deviceToken)
        assertNull(capture.await(1))
        assertTrue(capture.abort("Cancelled"))
        assertEquals("Cancelled", assertThrows(IllegalStateException::class.java) {
            capture.await(10)
        }.message)
        assertNull(capture.accept(deviceResponse))
    }

    @Test
    fun cancellationAfterCompletionDoesNotOverrideResult() {
        val capture = GuestCommandCapture(deviceToken)
        capture.accept(deviceResponse)
        assertFalse(capture.abort("Cancelled"))
        assertEquals(0, capture.await(10)?.exitCode)
    }

    @Test
    fun responseIsCapturedAcrossChunksWithSeparateStreamsAndExitCode() {
        val token = "0123456789abcdef0123456789abcdef"
        val stdout = Base64.getEncoder().encodeToString("installed\n".toByteArray())
        val stderr = Base64.getEncoder().encodeToString("warning\n".toByteArray())
        val response = "command echo\nNOMAD_BEGIN_$token\n$stdout" +
            "\nNOMAD_STDERR_$token\n$stderr\nNOMAD_EXIT_${token}_17\n"
        val capture = GuestCommandCapture(token)

        response.chunked(7).forEach { capture.accept(it) }

        val result = capture.await(10)
        assertEquals("installed\n", result?.stdout)
        assertEquals("warning\n", result?.stderr)
        assertEquals(17, result?.exitCode)
    }

    @Test
    fun shellRequestEncodesCommandAndDoesNotExposeMarkersInEchoedInput() {
        val token = "0123456789abcdef0123456789abcdef"
        val command = GuestCommandCapture.shellCommand(token, "printf 'line one\\nline two'")

        assertTrue(command.contains("base64 -d"))
        assertTrue(command.contains("printf %s '"))
        assertFalse(command.contains("NOMAD_BEGIN_$token"))
        assertFalse(command.contains("line one"))
        assertTrue(command.endsWith("\n"))
    }

    @Test
    fun rejectsOversizedCommandsAndResponses() {
        assertThrows(IllegalArgumentException::class.java) {
            GuestCommandCapture.shellCommand(
                "0123456789abcdef0123456789abcdef",
                "x".repeat(2049)
            )
        }
        val capture = GuestCommandCapture("0123456789abcdef0123456789abcdef", 8)
        capture.accept("x".repeat(1100))
        assertThrows(IllegalStateException::class.java) {
            capture.await(10)
        }
    }

    @Test
    fun streamedInstallerOutputIsDeliveredBeforeFinalStatus() {
        val token = "0123456789abcdef0123456789abcdef"
        val line = "Installing alpine-base"
        val encoded = Base64.getEncoder().encodeToString(line.toByteArray())
        val progress = ByteArrayOutputStream()
        val capture = GuestCommandCapture(token, 128) {
            progress.write(it.toByteArray())
        }

        val input = "shell echo\r\nNOMAD_PRO\u001b[32mGRESS_${token}_$encoded\r\n"
        input.chunked(2).forEach { capture.accept(it) }
        assertEquals("Installing alpine-base\n", progress.toString())
        assertEquals(17, capture.accept("NOMAD_STREAM_EXIT_${token}_17\r\n")?.exitCode)
        assertEquals("Installing alpine-base\n", capture.await(10)?.stdout)
    }

    @Test
    fun installerHealthProbeChecksBaseInitPidAndUtilities() {
        val tracker = VmBootTracker("test")
        assertTrue(tracker.probeCommand.length <= 2048)
        assertTrue(tracker.probeCommand.contains("test -x /sbin/init"))
        assertTrue(tracker.probeCommand.contains("alpine-base"))
        assertTrue(tracker.probeCommand.contains("/proc/1/comm"))
        assertTrue(tracker.probeCommand.contains("/proc/1/exe"))
        assertTrue(tracker.probeCommand.contains("/proc/1/root/etc/alpine-release"))
        assertTrue(tracker.probeCommand.contains("in apk ip mount readlink grep blkid"))
        assertTrue(AlpineInstallCommands.networkDiagnostics.contains("DNS exit status"))
        assertTrue(AlpineInstallCommands.networkDiagnostics.contains("Raw TCP exit status"))
        assertTrue(AlpineInstallCommands.networkDiagnostics.contains("Repository TCP exit status"))
        assertTrue(AlpineInstallCommands.networkDiagnostics.contains("HTTPS exit status"))
        assertTrue(AlpineInstallCommands.networkDiagnostics.length <= 2048)
        assertTrue(AlpineInstallCommands.mountInstalledBoot.length <= 2048)
    }

    @Test
    fun streamingShellRequestCarriesTokenAndEnforcesCommandLimit() {
        val token = "0123456789abcdef0123456789abcdef"
        val command = GuestCommandCapture.streamingShellCommand(token, "echo installing")
        assertTrue(command.contains("NOMAD_PROGRESS"))
        assertTrue(command.contains("NOMAD_STREAM_EXIT"))
        assertTrue(command.endsWith("\n"))
        assertThrows(IllegalArgumentException::class.java) {
            GuestCommandCapture.streamingShellCommand(token, "x".repeat(2049))
        }
        assertTrue(AlpineInstallCommands.installSystem.length <= 2048)
        assertTrue(
            GuestCommandCapture.streamingShellCommand(
                token,
                AlpineInstallCommands.installSystem
            ).length < 4096
        )
    }
}
