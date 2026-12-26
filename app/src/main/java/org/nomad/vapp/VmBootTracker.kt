// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

internal class VmBootTracker(private val nonce: String) {
    enum class Phase {
        STARTING, KERNEL, USERSPACE, SHELL, READY, RECOVERY, FAILED, STOPPING, STOPPED
    }

    data class Observation(val phase: Phase?, val sendProbe: Boolean = false)

    private val marker = "NOMAD_VM_READY_$nonce"
    private val failedMarker = "NOMAD_VM_UNHEALTHY_$nonce"
    private val recent = StringBuilder()
    private var probes = 0
    private var awaitingProbe = false
    @Volatile var phase = Phase.STARTING
        private set

    fun isGuestHealthy(): Boolean = phase == Phase.READY

    val probeCommand: String
        get() = """
            __nomad_healthy=1
            [ -x /sbin/init ] || { echo 'Health check failed: /sbin/init missing'; __nomad_healthy=0; }
            [ -r /etc/alpine-release ] || { echo 'Health check failed: Alpine root release missing'; __nomad_healthy=0; }
            [ -r /etc/apk/world ] && grep -qx 'alpine-base' /etc/apk/world ||
                { echo 'Health check failed: alpine-base absent from APK world'; __nomad_healthy=0; }
            [ -x /sbin/openrc ] || { echo 'Health check failed: OpenRC missing'; __nomad_healthy=0; }
            __nomad_pid1=$(readlink /proc/1/exe 2>/dev/null)
            case "${'$'}__nomad_pid1" in
                /sbin/init|/sbin/openrc-init) ;;
                *) echo "Health check failed: PID 1 is ${'$'}{__nomad_pid1:-unknown}"; __nomad_healthy=0 ;;
            esac
            __nomad_pid1_comm=$(cat /proc/1/comm 2>/dev/null)
            case "${'$'}__nomad_pid1_comm" in
                init|openrc-init) ;;
                *) echo 'Health check failed: PID 1 is not Alpine init'; __nomad_healthy=0 ;;
            esac
            [ -r /proc/1/root/etc/alpine-release ] ||
                { echo 'Health check failed: PID 1 root filesystem is not Alpine'; __nomad_healthy=0; }
            for __nomad_utility in apk ip mount readlink grep; do
                command -v "${'$'}__nomad_utility" >/dev/null ||
                    { echo "Health check failed: ${'$'}__nomad_utility unavailable"; __nomad_healthy=0; }
            done
            if [ "${'$'}__nomad_healthy" = 1 ]; then
                printf '\n%s%s\n' 'NOMAD_VM_READY_' '$nonce'
            else
                printf '\n%s%s\n' 'NOMAD_VM_UNHEALTHY_' '$nonce'
            fi
        """.trimIndent() + "\n"

    @Synchronized
    fun accept(text: String): Observation {
        if (phase == Phase.STOPPING || phase == Phase.STOPPED ||
            phase == Phase.FAILED || phase == Phase.RECOVERY
        ) {
            return Observation(null)
        }
        recent.append(text)
        if (recent.length > 4096) recent.delete(0, recent.length - 4096)
        val output = recent.toString()
        val next = when {
            output.contains("Kernel panic -") -> Phase.FAILED
            output.contains("/sbin/init not found") ||
                output.contains("Launching emergency recovery shell") ||
                output.contains("Launching initramfs emergency recovery shell") ||
                output.contains("Entering emergency mode") ||
                output.contains("can't access tty; job control turned off") -> Phase.RECOVERY
            phase == Phase.SHELL && awaitingProbe && hasCompleteLine(output, marker) -> Phase.READY
            phase == Phase.SHELL && awaitingProbe && hasCompleteLine(output, failedMarker) ->
                Phase.RECOVERY
            SHELL_PROMPT.containsMatchIn(output) -> Phase.SHELL
            output.contains("Run /init as init process") ||
                output.contains("Welcome to Alpine Linux") || output.contains("login:") ->
                Phase.USERSPACE
            output.contains("Linux version ") -> Phase.KERNEL
            else -> null
        }
        if (next == Phase.SHELL && phase == Phase.SHELL && awaitingProbe) {
            awaitingProbe = false
        }
        if (next == Phase.SHELL && phase == Phase.SHELL &&
            !awaitingProbe && probes < MAX_PROBES
        ) {
            probes++
            awaitingProbe = true
            recent.setLength(0)
            return Observation(null, true)
        }
        if (next == null || next.ordinal <= phase.ordinal) return Observation(null)
        phase = next
        if (next == Phase.SHELL) {
            probes++
            awaitingProbe = true
            recent.setLength(0)
            return Observation(next, true)
        }
        if (next == Phase.READY || next == Phase.RECOVERY) awaitingProbe = false
        return Observation(next)
    }

    private fun hasCompleteLine(text: String, value: String): Boolean =
        text.lineSequence().any { it.trimEnd('\r') == value }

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
