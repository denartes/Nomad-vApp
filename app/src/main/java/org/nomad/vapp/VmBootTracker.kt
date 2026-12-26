// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

internal class VmBootTracker(
    private val nonce: String,
    private val expectedRootUuid: String? = null,
    val recoveryBoot: Boolean = false
) {
    init {
        require(expectedRootUuid == null || expectedRootUuid.matches(
            Regex("[A-Fa-f0-9]{8}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{12}")
        ))
    }

    enum class Phase {
        STARTING, KERNEL, USERSPACE, SHELL, READY, UNHEALTHY, RECOVERY, FAILED, STOPPING, STOPPED
    }

    data class Observation(val phase: Phase?, val sendProbe: Boolean = false)

    private val marker = "NOMAD_VM_READY_$nonce"
    private val failedMarker = "NOMAD_VM_UNHEALTHY_$nonce"
    val hasPersistentRoot: Boolean = expectedRootUuid != null
    private val recent = StringBuilder()
    private var probes = 0
    private var awaitingProbe = false
    @Volatile var phase = Phase.STARTING
        private set

    fun isGuestHealthy(): Boolean = phase == Phase.READY
    @Synchronized
    fun probeAttempts(): Int = probes

    @Synchronized
    fun isAwaitingProbe(): Boolean = awaitingProbe

    val probeCommand: String
        get() = mutableListOf(
            "ok=1",
            "t() { n=\$1; shift; if \"\$@\"; then " +
                "echo \"Health check PASS: \$n\"; else " +
                "echo \"Health check FAIL: \$n\"; ok=0; fi; }",
            "t init test -x /sbin/init",
            "t alpine-root test -r /etc/alpine-release",
            "t alpine-base sh -c \"grep -Eq '^alpine-base([<>=~].*)?\\\$' /etc/apk/world\"",
            "t openrc test -x /sbin/openrc",
            "p=\$(readlink -f /proc/1/exe 2>/dev/null)",
            "i=\$(readlink -f /sbin/init 2>/dev/null)",
            "o=\$(readlink -f /sbin/openrc-init 2>/dev/null)",
            "if [ -n \"\$p\" ] && { [ \"\$p\" = \"\$i\" ] || " +
                "{ [ -x /sbin/openrc-init ] && [ \"\$p\" = \"\$o\" ]; }; }; " +
                "then echo \"PASS: PID 1 executable (\$p)\"; " +
                "else echo \"FAIL: PID 1 executable (\${p:-unknown}, init=\${i:-unknown})\"; ok=0; fi",
            "case \"\$(cat /proc/1/comm 2>/dev/null)\" in init|openrc-init) " +
                "echo 'PASS: PID 1 name';; *) echo 'FAIL: PID 1 name'; ok=0;; esac",
            "t pid1-root test -r /proc/1/root/etc/alpine-release",
            "for utility in apk ip mount readlink grep blkid; do " +
                "t \"utility \$utility\" command -v \"\$utility\"; done"
        ).apply {
            if (expectedRootUuid != null) {
                add(
                    "d=\$(awk '\$2==\"/\"{print \$1;exit}' /proc/mounts); " +
                        "if b=\$(blkid \"\$d\" 2>/dev/null); then " +
                        "u=\$(printf '%s\\n' \"\$b\"|sed -n 's/.*UUID=\"\\([^\"]*\\)\".*/\\1/p'); " +
                        "ty=\$(printf '%s\\n' \"\$b\"|sed -n 's/.*TYPE=\"\\([^\"]*\\)\".*/\\1/p'); " +
                        "case \"\$d:\$ty:\$u\" in " +
                        "/dev/vda*:ext4:$expectedRootUuid) " +
                        "echo 'PASS: persistent ext4 root';; " +
                        "*::*|*::*) echo 'FAIL: missing/unsupported root UUID or TYPE'; ok=0;; " +
                        "/dev/vda*:ext4:*) echo 'FAIL: root UUID mismatch'; ok=0;; " +
                        "*) echo 'FAIL: root TYPE unsupported'; ok=0;; esac; " +
                        "else echo 'FAIL: root blkid failed'; ok=0; fi"
                )
            }
            add(
                "if [ \"\$ok\" = 1 ]; then printf '\\n%s%s\\n' 'NOMAD_VM_READY_' '$nonce'; " +
                    "__nomad_status=0; else printf '\\n%s%s\\n' 'NOMAD_VM_UNHEALTHY_' '$nonce'; " +
                    "__nomad_status=1; fi; " +
                    "printf '\\n%s%s_%s\\n' 'NOMAD_VM_PROBE_EXIT_' '$nonce' \"\$__nomad_status\""
            )
        }.joinToString("; ", postfix = "\n")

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
                Phase.UNHEALTHY
            SHELL_PROMPT.containsMatchIn(output) -> Phase.SHELL
            output.contains("Run /init as init process") ||
                output.contains("Welcome to Alpine Linux") || output.contains("login:") ->
                Phase.USERSPACE
            output.contains("Linux version ") -> Phase.KERNEL
            else -> null
        }
        if (next == Phase.UNHEALTHY) {
            return scheduleProbeOrFail()
        }
        if (next == null || next.ordinal <= phase.ordinal) return Observation(null)
        phase = next
        if (next == Phase.SHELL) {
            return scheduleProbeOrFail()
        }
        if (next == Phase.READY || next == Phase.UNHEALTHY || next == Phase.RECOVERY) {
            awaitingProbe = false
        }
        return Observation(next)
    }

    @Synchronized
    fun readinessProbeTimedOut(): Observation {
        if (phase != Phase.SHELL || !awaitingProbe) return Observation(null)
        return scheduleProbeOrFail()
    }

    private fun scheduleProbeOrFail(): Observation {
        recent.setLength(0)
        if (probes >= MAX_PROBES) {
            phase = Phase.UNHEALTHY
            awaitingProbe = false
            return Observation(Phase.UNHEALTHY)
        }
        probes++
        phase = Phase.SHELL
        awaitingProbe = true
        return Observation(Phase.SHELL, true)
    }

    private fun hasCompleteLine(text: String, value: String): Boolean =
        text.split('\n').dropLast(1).any { it.trimEnd('\r') == value }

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
        private val SHELL_PROMPT =
            Regex(
                "(?m)(?:^|[\\r\\n])(?:[A-Za-z0-9_.@-]+:[^\\r\\n]{0,72}[#\\$]|" +
                    "(?:~|/|[A-Za-z0-9_.-]+(?:/[^\\r\\n ]*)?)[ \\t]*[#\\$])[ \\t]{0,4}$"
            )
    }
}
