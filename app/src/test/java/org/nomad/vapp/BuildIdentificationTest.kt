// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import org.junit.Assert.assertTrue
import org.junit.Test

class BuildIdentificationTest {
    @Test
    fun buildSummaryIncludesIdentityAndChecksumsForBootScripts() {
        val summary = BuildIdentification.summary()

        assertTrue(summary.contains("Application ID: org.nomad.vapp"))
        assertTrue(summary.contains("Application version:"))
        assertTrue(summary.contains("Git commit SHA:"))
        assertTrue(summary.contains("GitHub Actions run ID:"))
        assertTrue(summary.contains("Build timestamp:"))
        assertTrue(summary.contains("Debug signing certificate SHA-256:"))
        assertTrue(
            summary.contains(
                "Recovery script SHA-256: " +
                    java.security.MessageDigest.getInstance("SHA-256")
                        .digest(AlpineInstallCommands.mountInstalledBoot.toByteArray())
                        .joinToString("") { "%02x".format(it) }
            )
        )
        assertTrue(
            summary.contains(
                "Installation script SHA-256: " +
                    java.security.MessageDigest.getInstance("SHA-256")
                        .digest(AlpineInstallCommands.installSystem.toByteArray())
                        .joinToString("") { "%02x".format(it) }
            )
        )
    }
}
