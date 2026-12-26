// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class GuestCommandProtocolTest {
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
}
