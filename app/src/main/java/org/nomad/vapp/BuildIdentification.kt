// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import java.security.MessageDigest

internal object BuildIdentification {
    private val recoveryScriptSha256 by lazy {
        sha256(AlpineInstallCommands.mountInstalledBoot)
    }
    private val installationScriptSha256 by lazy {
        sha256(AlpineInstallCommands.installSystem)
    }

    fun summary(): String = buildString {
        appendLine("Application ID: ${BuildConfig.APPLICATION_ID}")
        appendLine("Application version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("Git commit SHA: ${BuildConfig.GIT_COMMIT_SHA}")
        appendLine("GitHub Actions run ID: ${BuildConfig.GITHUB_ACTIONS_RUN_ID}")
        appendLine("Build timestamp: ${BuildConfig.BUILD_TIMESTAMP}")
        appendLine(
            "Debug signing certificate SHA-256: ${BuildConfig.NOMAD_DEBUG_SIGNING_CERT_SHA256}"
        )
        appendLine("Recovery script SHA-256: $recoveryScriptSha256")
        append("Installation script SHA-256: $installationScriptSha256")
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
