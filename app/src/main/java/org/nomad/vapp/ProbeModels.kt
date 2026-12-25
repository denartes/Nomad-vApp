package org.nomad.vapp

enum class ProbeState(val label: String) {
    NOT_TESTED("Not tested"),
    RUNNING("Running"),
    PASSED("Passed"),
    FAILED("Failed"),
    UNSUPPORTED("Unsupported")
}

data class ProbeSpec(val id: String, val title: String, val mechanism: String)

data class ProbeResult(
    val spec: ProbeSpec,
    val state: ProbeState,
    val details: String,
    val durationMs: Long
) {
    fun diagnostics(): String = buildString {
        appendLine("Test identifier: ${spec.id}")
        appendLine("Execution mechanism: ${spec.mechanism}")
        appendLine("State: ${state.label}")
        appendLine("Execution duration: ${durationMs}ms")
        val systemCalls = details.lineSequence()
            .filter { it.startsWith("System call:") || it.startsWith("System calls:") }
            .map { it.substringAfter(':').trim() }
            .toList()
        appendLine(
            "System calls attempted: " +
                (systemCalls.takeIf { it.isNotEmpty() }?.joinToString("; ")
                    ?: "<none reported>")
        )
        appendLine("Relevant file paths, return values, errno, and failure details: see below.")
        val stdoutMarker = "stdout:\n"
        val stderrMarker = "\nstderr:\n"
        val outputStart = details.indexOf(stdoutMarker)
        if (outputStart >= 0) {
            val stdoutStart = outputStart + stdoutMarker.length
            val stderrStart = details.indexOf(stderrMarker, stdoutStart)
            val stdout = if (stderrStart >= 0) {
                details.substring(stdoutStart, stderrStart)
            } else {
                details.substring(stdoutStart)
            }
            appendLine("Standard output:")
            appendLine(stdout)
            if (stderrStart >= 0) {
                val stderrStartIndex = stderrStart + stderrMarker.length
                val exitStart = details.indexOf("\nexit_status=", stderrStartIndex)
                appendLine("Standard error:")
                appendLine(
                    if (exitStart >= 0) details.substring(stderrStartIndex, exitStart)
                    else details.substring(stderrStartIndex)
                )
            } else {
                appendLine("Standard error: <not captured>")
            }
            val exitStatus = details.lineSequence()
                .firstOrNull { it.startsWith("exit_status=") }
                ?.substringAfter('=')
            appendLine("Exit status: ${exitStatus ?: "<not captured>"}")
        } else {
            appendLine("Standard output: <not applicable; no child process>")
            appendLine("Standard error: <not applicable; no child process>")
            val childStatus = details.lineSequence()
                .firstOrNull { it.startsWith("child-exit-status=") }
                ?.substringAfter('=')
            appendLine("Exit status: ${childStatus ?: "<not applicable; no child process>"}")
        }
        append(details)
        if (!details.endsWith("\n")) appendLine()
    }
}

object ProbeCatalog {
    val all = listOf(
        ProbeSpec("environment", "Environment inspection", "Android APIs and procfs metadata"),
        ProbeSpec("jni", "JNI native execution", "JNI call into the packaged ARM64 shared library"),
        ProbeSpec("apk-executable", "APK-packaged executable", "execve from extracted nativeLibraryDir"),
        ProbeSpec("files-dir", "Writable filesDir execution", "copy + chmod + execve from filesDir"),
        ProbeSpec("cache-dir", "Writable cacheDir execution", "copy + chmod + execve from cacheDir"),
        ProbeSpec("code-cache-dir", "Writable codeCacheDir execution", "copy + chmod + execve from codeCacheDir"),
        ProbeSpec("mappings", "Executable memory mappings", "mmap, mprotect, file mapping and memfd"),
        ProbeSpec("ptrace", "Child process tracing", "fork, ptrace, waitpid and syscall-stop observation"),
        ProbeSpec("linux-static", "Static Linux ELF", "execve a freestanding statically linked ARM64 Linux ELF"),
        ProbeSpec("linux-glibc", "Dynamic glibc Linux ELF", "execve a dynamically linked glibc ARM64 Linux ELF"),
        ProbeSpec("glibc-linker", "Explicit glibc interpreter", "invoke ELF PT_INTERP directly when present"),
        ProbeSpec("android-linker", "Explicit linker experiment", "invoke Android linker64 with the glibc ELF"),
        ProbeSpec("proot-loader", "PRoot-compatible loader", "loader availability inspection; no PRoot binary bundled"),
        ProbeSpec("userspace-loader", "Userspace ELF loader", "loader availability inspection; no ELF loader bundled"),
        ProbeSpec("qemu-user", "QEMU user-mode", "loader availability inspection; no QEMU binary bundled"),
        ProbeSpec("cortex-runtime", "Cortex runtime and version", "Cortex v1.30.12 standalone ARM64 launcher"),
        ProbeSpec("cortex-integrity", "Cortex runtime library integrity", "SHA-256 verification of extracted Cortex ARM64 libraries"),
        ProbeSpec("debian-provision", "Debian 12 ARM64 rootfs provisioning", "Pinned official Debian OCI image with digest verification"),
        ProbeSpec("cortex-prepare", "Cortex rootfs compatibility preparation", "Cortex --prepare updates the Debian runtime filesystem"),
        ProbeSpec("cortex-static", "Cortex static ARM64 execution", "Cortex standalone launcher and ELF runner"),
        ProbeSpec("cortex-glibc", "Cortex dynamically linked glibc execution", "Cortex standalone launcher with Debian glibc"),
        ProbeSpec("debian-identification", "Debian distribution identification", "Cortex shell reading Debian /etc/os-release"),
        ProbeSpec("cortex-shell", "Cortex shell, arguments and environment", "Cortex ProcessBuilder with guest cwd and environment"),
        ProbeSpec("cortex-children", "Cortex child-process creation", "Nested shell process through Cortex"),
        ProbeSpec("cortex-paths", "Cortex filesystem path translation", "Cortex preload hook translating guest absolute paths"),
        ProbeSpec("cortex-temp-files", "Cortex temporary file lifecycle", "Guest file creation, read and deletion"),
        ProbeSpec("cortex-persistence", "Rootfs persistence across app restart", "Persistent guest file verified after process restart"),
        ProbeSpec("debian-packages", "Debian package database access", "Cortex access to /var/lib/dpkg/status"),
        ProbeSpec("cortex-termination", "Cortex process termination and cleanup", "Timeout, child termination and /proc cleanup verification")
    )
}
