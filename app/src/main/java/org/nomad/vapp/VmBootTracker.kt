// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

internal class VmBootTracker(private val nonce: String) {
    enum class Phase { STARTING, KERNEL, USERSPACE, SHELL, READY, FAILED, STOPPING, STOPPED }

    data class Observation(val phase: Phase?, val sendProbe: Boolean = false)

    private val marker = "NOMAD_VM_READY_$nonce"
    private val recent = StringBuilder()
    private var probes = 0
    @Volatile var phase = Phase.STARTING
        private set

    val probeCommand: String
        get() = "printf '\\n%s%s\\n' 'NOMAD_VM_READY_' '$nonce'\n"

    @Synchronized
    fun accept(text: String): Observation {
        if (phase == Phase.STOPPING || phase == Phase.STOPPED || phase == Phase.FAILED) {
            return Observation(null)
        }
        recent.append(text)
        if (recent.length > 4096) recent.delete(0, recent.length - 4096)
        val output = recent.toString()
        val next = when {
            output.contains("Kernel panic -") -> Phase.FAILED
            phase == Phase.SHELL && output.contains(marker) -> Phase.READY
            SHELL_PROMPT.containsMatchIn(output) -> Phase.SHELL
            output.contains("Run /init as init process") ||
                output.contains("Welcome to Alpine Linux") || output.contains("login:") ->
                Phase.USERSPACE
            output.contains("Linux version ") -> Phase.KERNEL
            else -> null
        }
        if (next == Phase.SHELL && phase == Phase.SHELL && probes < MAX_PROBES) {
            probes++
            recent.setLength(0)
            return Observation(null, true)
        }
        if (next == null || next.ordinal <= phase.ordinal) return Observation(null)
        phase = next
        if (next == Phase.SHELL) {
            probes++
            recent.setLength(0)
            return Observation(next, true)
        }
        return Observation(next)
    }

    @Synchronized
    fun stop() {
        phase = Phase.STOPPING
    }

    @Synchronized
    fun stopped() {
        phase = Phase.STOPPED
    }

    companion object {
        private const val MAX_PROBES = 3
        private val SHELL_PROMPT = Regex("(?m)(?:^|[\\r\\n])[^\\r\\n]{0,80}[#\\$] ?$")
    }
}
