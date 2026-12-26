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

    val probeCommand: String
        get() = mutableListOf(
            "__nomad_ok=1",
            "__nomad_test() { __nomad_name=\$1; shift; if \"\$@\"; then " +
                "echo \"Health check PASS: \$__nomad_name\"; else " +
                "echo \"Health check FAIL: \$__nomad_name\"; __nomad_ok=0; fi; }",
            "__nomad_test init test -x /sbin/init",
            "__nomad_test alpine-root test -r /etc/alpine-release",
            "__nomad_test alpine-base sh -c " +
                "\"grep -Eq '^alpine-base([<>=~].*)?\\\$' /etc/apk/world\"",
            "__nomad_test openrc test -x /sbin/openrc",
            "__nomad_pid1=\$(readlink -f /proc/1/exe 2>/dev/null)",
            "__nomad_init=\$(readlink -f /sbin/init 2>/dev/null)",
            "__nomad_openrc=\$(readlink -f /sbin/openrc-init 2>/dev/null)",
            "if [ -n \"\$__nomad_pid1\" ] && " +
                "{ [ \"\$__nomad_pid1\" = \"\$__nomad_init\" ] || " +
                "{ [ -x /sbin/openrc-init ] && [ \"\$__nomad_pid1\" = \"\$__nomad_openrc\" ]; }; }; " +
                "then echo \"PASS: PID 1 executable (\$__nomad_pid1)\"; " +
                "else echo \"FAIL: PID 1 executable (\${__nomad_pid1:-unknown}, init=\${__nomad_init:-unknown})\"; __nomad_ok=0; fi",
            "case \"\$(cat /proc/1/comm 2>/dev/null)\" in init|openrc-init) " +
                "echo 'PASS: PID 1 name';; *) " +
                "echo 'FAIL: PID 1 name'; __nomad_ok=0;; esac",
            "__nomad_test pid1-root test -r /proc/1/root/etc/alpine-release",
            "for __nomad_utility in apk ip mount readlink grep blkid; do " +
                "__nomad_test \"utility \$__nomad_utility\" command -v \"\$__nomad_utility\"; done"
        ).apply {
            if (expectedRootUuid != null) {
                add(
                    "__nomad_dev=\$(awk '\$2==\"/\"{print \$1;exit}' /proc/mounts); " +
                        "if __nomad_info=\$(blkid \"\$__nomad_dev\" 2>/dev/null); then " +
                        "__nomad_uuid=\$(printf '%s\\n' \"\$__nomad_info\"|sed -n 's/.*UUID=\"\\([^\"]*\\)\".*/\\1/p'); " +
                        "__nomad_type=\$(printf '%s\\n' \"\$__nomad_info\"|sed -n 's/.*TYPE=\"\\([^\"]*\\)\".*/\\1/p'); " +
                        "case \"\$__nomad_dev:\$__nomad_type:\$__nomad_uuid\" in " +
                        "/dev/vda*:ext4:$expectedRootUuid) " +
                        "echo 'PASS: persistent ext4 root';; " +
                        "*::*|*::*) echo 'FAIL: missing/unsupported root UUID or TYPE'; __nomad_ok=0;; " +
                        "/dev/vda*:ext4:*) echo 'FAIL: root UUID mismatch'; __nomad_ok=0;; " +
                        "*) echo 'FAIL: root TYPE unsupported'; __nomad_ok=0;; esac; " +
                        "else echo 'FAIL: root blkid failed'; __nomad_ok=0; fi"
                )
            }
            add(
                "if [ \"\$__nomad_ok\" = 1 ]; then printf '\\n%s%s\\n' 'NOMAD_VM_READY_' '$nonce'; " +
                    "else printf '\\n%s%s\\n' 'NOMAD_VM_UNHEALTHY_' '$nonce'; fi"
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
        if (next == Phase.UNHEALTHY && probes < MAX_PROBES) {
            probes++
            recent.setLength(0)
            return Observation(Phase.SHELL, true)
        }
        if (next == null || next.ordinal <= phase.ordinal) return Observation(null)
        phase = next
        if (next == Phase.SHELL) {
            probes++
            awaitingProbe = true
            recent.setLength(0)
            return Observation(next, true)
        }
        if (next == Phase.READY || next == Phase.UNHEALTHY || next == Phase.RECOVERY) {
            awaitingProbe = false
        }
        return Observation(next)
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
        private val SHELL_PROMPT = Regex("(?m)(?:^|[\\r\\n])[^\\r\\n]{0,80}[#\\$] ?$")
    }
}
