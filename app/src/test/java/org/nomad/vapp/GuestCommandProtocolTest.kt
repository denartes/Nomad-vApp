// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import java.util.Base64
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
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
        assertFalse(Regex("(?m)^NOMAD_BEGIN_$token$").containsMatchIn(command))
        assertFalse(command.contains("line one"))
        assertTrue(command.endsWith("\n"))
    }

    @Test
    fun binaryBootAssetExportPreservesEveryByte() {
        val token = "0123456789abcdef0123456789abcdef"
        val bytes = ByteArray(65_536) { (it % 256).toByte() }
        val encoded = Base64.getEncoder().encodeToString(bytes)
        val capture = GuestCommandCapture(token, bytes.size)
        val response = "NOMAD_BEGIN_$token\n$encoded\n" +
            "NOMAD_STDERR_$token\n\nNOMAD_EXIT_${token}_0\n"
        response.chunked(997).forEach(capture::accept)
        val result = capture.await(1000)
        assertTrue(bytes.contentEquals(result?.stdoutBytes))
        assertEquals(0, result?.exitCode)
    }

    @Test
    fun largeScriptsUseBoundedAcknowledgedChunksAndVerifyAssembledBytes() {
        val token = "0123456789abcdef0123456789abcdef"
        for (size in listOf(1024, 2048, 4096, 65536)) {
            val script = "x".repeat(size)
            val transport = GuestCommandCapture.transport(token, script)
            assertTrue("size $size should use guest-side assembly", transport.uploadPath != null)
            assertTrue(transport.uploadRequests.size > 1)
            assertTrue(
                "size $size request line exceeded the serial limit",
                (transport.uploadRequests + listOfNotNull(transport.verifyRequest) +
                    transport.executeRequest).all {
                    it.toByteArray(Charsets.UTF_8).size <= 1024
                }
            )
            assertTrue(transport.uploadRequests.first().contains("NOMAD_UPLOAD_ACK_${token}_0"))
            val assembled = transport.uploadRequests.drop(1).flatMap { request ->
                val encoded = Regex("printf %s '([A-Za-z0-9+/=]+)'")
                    .find(request)?.groupValues?.get(1)
                    ?: error("Missing encoded upload chunk")
                Base64.getDecoder().decode(encoded).asList()
            }.toByteArray()
            assertTrue(script.toByteArray().contentEquals(assembled))
            val expectedDigest = MessageDigest.getInstance("SHA-256").digest(assembled)
                .joinToString("") { "%02x".format(it) }
            val verification = checkNotNull(transport.verifyRequest)
            assertTrue(verification.contains("wc -c"))
            assertTrue(verification.contains(expectedDigest))
            assertTrue(verification.contains("NOMAD_UPLOAD_ACK_${token}_"))
            val execution = transport.executeRequest
            val encodedCommand = Regex("printf %s '([A-Za-z0-9+/=]+)'")
                .find(execution)?.groupValues?.get(1)
                ?: error("Missing structured execution payload")
            val executionCommand = String(Base64.getDecoder().decode(encodedCommand))
            assertTrue(executionCommand.contains("sh '${transport.uploadPath}'"))
            assertTrue(executionCommand.contains("rm -f '${transport.uploadPath}'"))
        }
    }

    @Test
    fun streamingInstallUsesTheSameBoundedVerifiedTransfer() {
        val token = "0123456789abcdef0123456789abcdef"
        val transport = GuestCommandCapture.transport(
            token,
            "echo installing\n".repeat(512),
            streamOutput = true
        )
        assertTrue(transport.uploadPath != null)
        assertTrue(transport.verifyRequest?.contains("sha256sum") == true)
        assertTrue(transport.executeRequest.contains("NOMAD_PROGRESS"))
        assertTrue(transport.executeRequest.contains("NOMAD_STREAM_EXIT"))
        assertTrue(
            (transport.uploadRequests + listOfNotNull(transport.verifyRequest) +
                transport.executeRequest).all {
                it.toByteArray(Charsets.UTF_8).size <= 1024
            }
        )
    }

    @Test
    fun uploadAcknowledgementsAreFragmentTolerantAndContinuationFailsImmediately() {
        val token = "0123456789abcdef0123456789abcdef"
        val capture = GuestCommandCapture(token)
        capture.beginUpload()
        "command echo\r\nNOMAD_UPLOAD_ACK_${token}_0\r\n".chunked(3)
            .forEach(capture::accept)
        capture.awaitUploadAck(0, 100)
        "NOMAD_UPLOAD_ACK_${token}_1\n".chunked(2).forEach(capture::accept)
        capture.awaitUploadAck(1, 100)

        val failed = GuestCommandCapture(token)
        failed.beginUpload()
        failed.accept("incomplete quote\n> ")
        assertThrows(IllegalStateException::class.java) {
            failed.awaitUploadAck(1, 1000)
        }

        val checksumFailure = GuestCommandCapture(token)
        checksumFailure.beginUpload()
        checksumFailure.accept("NOMAD_UPLOAD_FAIL_$token\n")
        assertThrows(IllegalStateException::class.java) {
            checksumFailure.awaitUploadAck(1, 1000)
        }

        val truncated = GuestCommandCapture(token)
        truncated.beginUpload()
        truncated.accept("printf %s '" + "x".repeat(1100) + "> ")
        assertThrows(IllegalStateException::class.java) {
            truncated.awaitUploadAck(1, 1000)
        }

        val missingAck = GuestCommandCapture(token)
        missingAck.beginUpload()
        val timeout = assertThrows(IllegalStateException::class.java) {
            missingAck.awaitUploadAck(1, 5)
        }
        assertTrue(timeout.message.orEmpty().contains("not acknowledged"))

        val cancelled = GuestCommandCapture(token)
        cancelled.beginUpload()
        val cancellationFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val waiter = Thread {
            try {
                cancelled.awaitUploadAck(1, 60_000)
            } catch (failure: Throwable) {
                cancellationFailure.set(failure)
            }
        }
        waiter.start()
        Thread.sleep(10)
        cancelled.abort("Transfer cancelled.")
        waiter.join(1000)
        assertFalse(waiter.isAlive)
        assertTrue(cancellationFailure.get()?.message.orEmpty().contains("Transfer cancelled"))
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
        capture.accept("x".repeat(5000))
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
        assertTrue(tracker.probeCommand.contains("for utility in apk ip mount readlink grep blkid"))
        val persistentProbe = VmBootTracker(
            "test",
            "00299830-11af-4280-b8d9-14f48d004dbe"
        ).probeCommand
        assertTrue(persistentProbe.contains("blkid \"\$d\""))
        assertTrue(persistentProbe.contains("sed -n"))
        assertFalse(persistentProbe.contains("blkid -s"))
        assertFalse(persistentProbe.contains("blkid -o"))
        assertTrue(AlpineInstallCommands.networkDiagnostics.contains("DNS exit status"))
        assertTrue(AlpineInstallCommands.networkDiagnostics.contains("Raw TCP exit status"))
        assertTrue(AlpineInstallCommands.networkDiagnostics.contains("Repository TCP exit status"))
        assertTrue(AlpineInstallCommands.networkDiagnostics.contains("HTTPS exit status"))
        assertTrue(AlpineInstallCommands.networkDiagnostics.length <= 2048)
        val recoveryTransfer = GuestCommandCapture.transport(
            "0123456789abcdef0123456789abcdef",
            AlpineInstallCommands.mountInstalledBoot
        )
        assertTrue(recoveryTransfer.uploadPath != null)
        assertTrue(
            (recoveryTransfer.uploadRequests + listOfNotNull(recoveryTransfer.verifyRequest) +
                recoveryTransfer.executeRequest).all {
                it.toByteArray(Charsets.UTF_8).size <= 1024
            }
        )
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
