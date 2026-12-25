package org.nomad.vapp

import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File

class ProbeRunner(private val context: Context) {
    private val nativeProbe by lazy { NativeProbe(context) }

    fun run(spec: ProbeSpec): ProbeResult {
        val started = System.nanoTime()
        val (state, details) = try {
            execute(spec)
        } catch (failure: Throwable) {
            ProbeState.FAILED to "Unexpected probe error: ${failure.javaClass.name}: " +
                "${failure.message ?: "<no message>"}\n"
        }
        val duration = (System.nanoTime() - started) / 1_000_000
        return ProbeResult(spec, state, details, duration)
    }

    private fun execute(spec: ProbeSpec): Pair<ProbeState, String> = when (spec.id) {
        "environment" -> ProbeState.PASSED to inspectEnvironment()
        "jni" -> {
            val value = nativeProbe.nativeDeterministicResult()
            val passed = value == JNI_EXPECTED
            state(passed, "JNI service process PID=${nativeProbe.lastPid}\n" +
                "JNI native result=0x${value.toUInt().toString(16)} " +
                "expected=0x${JNI_EXPECTED.toUInt().toString(16)}\n")
        }
        "apk-executable" -> runPackagedExecutable()
        "files-dir" -> testWritableDirectory("filesDir", context.filesDir)
        "cache-dir" -> testWritableDirectory("cacheDir", context.cacheDir)
        "code-cache-dir" -> testWritableDirectory("codeCacheDir", context.codeCacheDir)
        "mappings" -> {
            val output = nativeProbe.nativeMemoryProbe(context.filesDir.absolutePath)
            val passed = listOf(
                "anonymous_exec_mapping_pass=true",
                "rw_to_rx_pass=true",
                "file_mapping_pass=true",
                "memfd_mapping_pass=true"
            ).all(output::contains)
            state(passed, "Native service PID=${nativeProbe.lastPid}\n" +
                "Paths: ${context.filesDir.absolutePath}\nSystem calls: mmap, " +
                "mprotect, open, write, memfd_create, munmap\n$output")
        }
        "ptrace" -> {
            val output = nativeProbe.nativePtraceProbe()
            state(
                output.contains("ptrace_probe_pass=true"),
                "Native service PID=${nativeProbe.lastPid}\n" +
                    "System calls: fork, ptrace(PTRACE_TRACEME, PTRACE_GETREGSET, " +
                    "PTRACE_SETREGSET, PTRACE_SYSCALL, PTRACE_CONT), waitpid, kill\n$output"
            )
        }
        "linux-static" -> runLinuxElf("linux-static", "LINUX_STATIC_OK")
        "linux-glibc" -> runLinuxElf("linux-glibc-dynamic", "LINUX_GLIBC_DYNAMIC_OK")
        "glibc-linker" -> runGlibcInterpreter()
        "android-linker" -> runAndroidLinkerExperiment()
        "proot-loader" -> unsupportedLoader("PRoot/PRoot-compatible loader", listOf("proot"))
        "userspace-loader" -> unsupportedLoader(
            "userspace ELF loader",
            listOf("elfloader", "linux-loader")
        )
        "qemu-user" -> unsupportedLoader(
            "QEMU user-mode",
            listOf("qemu-aarch64", "qemu-aarch64-static")
        )
        "qemu-henge" -> inspectQemuHenge()
        else -> ProbeState.NOT_TESTED to "Unknown test identifier: ${spec.id}\n"
    }

    private fun inspectQemuHenge(): Pair<ProbeState, String> {
        val nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir)
        val candidates = listOf(
            File(nativeLibraryDir, "qemu-system-aarch64"),
            File(nativeLibraryDir, "libqemu-system-aarch64.so")
        )
        val found = candidates.filter(File::isFile)
        if (found.isEmpty()) {
            return ProbeState.UNSUPPORTED to
                "No packaged QEMU system-emulator candidate was found. QEMU-Henge is not " +
                "integrated; VM boot, guests, disks, communication and acceleration are unavailable.\n" +
                "Inspected: ${candidates.joinToString { it.absolutePath }}\n"
        }
        val executable = found.firstOrNull(File::canExecute)
            ?: return ProbeState.NOT_TESTED to
                "Candidate artifact(s) found but none is executable: ${found.joinToString()}\n" +
                "QEMU-Henge identity, version, acceleration and VM capabilities are unverified.\n"
        val output = nativeProbe.nativeRun(arrayOf(executable.absolutePath, "--version"), QEMU_TIMEOUT_MS)
        val succeeded = output.contains("execve-result=0") &&
            output.contains("exit_status=0")
        val hengeMarker = qemuHengeVersionMarker(output)
        val state = when {
            !succeeded -> ProbeState.FAILED
            hengeMarker != null -> ProbeState.PASSED
            else -> ProbeState.NOT_TESTED
        }
        return state to buildString {
            appendLine("Candidate=${executable.absolutePath}")
            appendLine("Candidate version command completed=${succeeded}")
            appendLine("QEMU-Henge build marker=${hengeMarker ?: "<not reported>"}")
            appendLine("Marker is self-reported and does not prove Henge acceleration works.")
            appendLine("Selected acceleration backend=<not configured>")
            appendLine("Guest boot, architecture/OS, CPU/memory, disks and guest communication=<not implemented>")
            appendLine("Version command is bounded to ${QEMU_TIMEOUT_MS}ms; its output does not prove Henge support.")
            appendLine("System call: child execve(candidate, --version)")
            append(output)
        }
    }

    private fun inspectEnvironment(): String {
        val appInfo = context.applicationInfo
        val nativeDir = appInfo.nativeLibraryDir.orEmpty()
        val filesDir = context.filesDir.absolutePath
        val cacheDir = context.cacheDir.absolutePath
        val status = readText("/proc/self/status")
        val mountInfo = readText("/proc/self/mountinfo")
        return buildString {
            appendLine("Android release=${Build.VERSION.RELEASE} API=${Build.VERSION.SDK_INT}")
            appendLine("securityPatch=${Build.VERSION.SECURITY_PATCH}")
            appendLine("targetSdk=${appInfo.targetSdkVersion}")
            appendLine("manufacturer=${Build.MANUFACTURER} model=${Build.MODEL}")
            appendLine("supportedAbis=${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("kernel=${System.getProperty("os.version")}")
            appendLine("uid=${Process.myUid()} pid=${Process.myPid()}")
            appendLine("SELinux context=${readText("/proc/self/attr/current").trimOrUnavailable()}")
            appendLine("nativeLibraryDir=$nativeDir exists=${File(nativeDir).exists()} " +
                "executable=${File(nativeDir).canExecute()}")
            appendLine("filesDir=$filesDir exists=${File(filesDir).exists()} " +
                "readable=${File(filesDir).canRead()} writable=${File(filesDir).canWrite()} " +
                "executable=${File(filesDir).canExecute()}")
            appendLine("cacheDir=$cacheDir exists=${File(cacheDir).exists()} " +
                "readable=${File(cacheDir).canRead()} writable=${File(cacheDir).canWrite()} " +
                "executable=${File(cacheDir).canExecute()}")
            appendLine("codeCacheDir=${context.codeCacheDir.absolutePath}")
            appendLine("process restrictions from /proc/self/status:")
            listOf("Name:", "TracerPid:", "NoNewPrivs:", "Seccomp:", "Seccomp_filters:", "CapEff:")
                .forEach { key -> status.lineSequence().firstOrNull { it.startsWith(key) }?.let(::appendLine) }
            appendLine("most-specific mount entries for app directories:")
            listOf("nativeLibraryDir" to nativeDir, "filesDir" to filesDir, "cacheDir" to cacheDir)
                .forEach { (label, path) ->
                    val match = mountInfo.lineSequence()
                        .mapNotNull { line ->
                            val fields = line.substringBefore(" - ").split(' ')
                            val mountPoint = fields.getOrNull(4)?.replace("\\040", " ")
                                ?.replace("\\011", "\t")?.replace("\\134", "\\")
                            if (mountPoint != null &&
                                (path == mountPoint || path.startsWith("$mountPoint/"))
                            ) mountPoint.length to line else null
                        }
                        .maxByOrNull { it.first }
                    appendLine("$label mount=${match?.second ?: "<unavailable>"}")
                }
            if (mountInfo.isBlank()) appendLine("mountinfo unavailable")
        }
    }

    private fun runPackagedExecutable(): Pair<ProbeState, String> {
        val executable = File(context.applicationInfo.nativeLibraryDir, APK_EXECUTABLE)
        val output = nativeProbe.nativeRun(arrayOf(executable.absolutePath), EXEC_TIMEOUT_MS)
        return state(
            executable.isFile && executable.canExecute() &&
                output.contains("execve-result=0") && output.contains("APK_EXEC_OK") &&
                output.contains("exit_status=0"),
            "Path: ${executable.absolutePath}\nExists=${executable.exists()} " +
                "readable=${executable.canRead()} executable=${executable.canExecute()}\n" +
                "Native service PID=${nativeProbe.lastPid}\nSystem call: child execve(path)\n$output"
        )
    }

    private fun testWritableDirectory(label: String, directory: File): Pair<ProbeState, String> {
        val executable = File(directory, "nomad-apk-exec-probe")
        val packaged = File(context.applicationInfo.nativeLibraryDir, APK_EXECUTABLE)
        return try {
            packaged.inputStream().use { input ->
                executable.outputStream().use { output -> input.copyTo(output) }
            }
            val chmod = nativeProbe.nativeChmod(executable.absolutePath, OWNER_RWX)
            if (!chmod.contains("return=0")) {
                return ProbeState.FAILED to
                    "Directory=$label path=${executable.absolutePath}\n" +
                    "Native service PID=${nativeProbe.lastPid}\n$chmod" +
                    "execve was not attempted because chmod failed.\n"
            }
            val output = nativeProbe.nativeRun(arrayOf(executable.absolutePath), EXEC_TIMEOUT_MS)
            state(
                output.contains("execve-result=0") && output.contains("APK_EXEC_OK") &&
                    output.contains("exit_status=0"),
                "Directory=$label path=${executable.absolutePath}\n" +
                    "Native service PID=${nativeProbe.lastPid}\n" +
                    "copy=success $chmod readable=${executable.canRead()} " +
                    "executable=${executable.canExecute()}\nSystem call: child execve(path)\n$output"
            )
        } catch (failure: Exception) {
            ProbeState.FAILED to "Directory=$label path=${executable.absolutePath}\n" +
                "copy/chmod failed: ${failure.javaClass.simpleName}: ${failure.message}\n"
        }
    }

    private fun runLinuxElf(assetName: String, expectedOutput: String): Pair<ProbeState, String> {
        val binary = copyAsset(assetName)
        val integrity = verifyAsset(binary)
        if (!integrity.first) {
            return ProbeState.FAILED to "Path=${binary.absolutePath}\n${integrity.second}" +
                "Execution skipped because the packaged ELF did not match its build checksum.\n"
        }
        val chmod = nativeProbe.nativeChmod(binary.absolutePath, OWNER_RWX)
        if (!chmod.contains("return=0")) {
            return ProbeState.FAILED to "Path=${binary.absolutePath}\n" +
                "Native service PID=${nativeProbe.lastPid}\n$integrity$chmod" +
                "execve was not attempted because chmod failed.\n"
        }
        val info = ElfInspector.inspect(binary)
        val output = nativeProbe.nativeRun(arrayOf(binary.absolutePath), EXEC_TIMEOUT_MS)
        val success = integrity.first && info.machine == ELF_MACHINE_AARCH64 &&
            output.contains("execve-result=0") && output.contains(expectedOutput) &&
            output.contains("exit_status=0")
        val interpreterNote = if (assetName == "linux-glibc-dynamic") {
            "Expected glibc PT_INTERP=/lib/ld-linux-aarch64.so.1; " +
                "present=${File("/lib/ld-linux-aarch64.so.1").exists()}\n"
        } else {
            "Static control should have no PT_INTERP.\n"
        }
        return state(
            success && (assetName != "linux-static" || info.interpreter == null),
            "Path=${binary.absolutePath}\nNative service PID=${nativeProbe.lastPid}\n" +
                "${info.describe()}\n$interpreterNote" +
                "System call: child execve(path)\n${integrity.second}" +
                chmod +
                context.assets.open("BUILD_INFO.txt").bufferedReader().use { it.readText() } +
                "\n$output"
        )
    }

    private fun runAndroidLinkerExperiment(): Pair<ProbeState, String> {
        val binary = copyAsset("linux-glibc-dynamic")
        val integrity = verifyAsset(binary)
        if (!integrity.first) {
            return ProbeState.FAILED to "Path=${binary.absolutePath}\n${integrity.second}" +
                "Execution skipped because the packaged ELF did not match its build checksum.\n"
        }

        val linker = File("/system/bin/linker64")
        if (!linker.exists()) {
            return ProbeState.UNSUPPORTED to
                "Path=${linker.absolutePath} does not exist; explicit Android linker experiment unavailable.\n"
        }
        val output = nativeProbe.nativeRun(
            arrayOf(linker.absolutePath, binary.absolutePath),
            EXEC_TIMEOUT_MS
        )
        val passed = output.contains("execve-result=0") &&
            output.contains("LINUX_GLIBC_DYNAMIC_OK") && output.contains("exit_status=0")
        return state(
            passed,
            "Android linker path=${linker.absolutePath}; Linux ELF=${binary.absolutePath}\n" +
                "Native service PID=${nativeProbe.lastPid}\n" +
                integrity.second +
                "This tests the Android linker as an experiment, not a glibc-compatible loader.\n" +
                "System calls: child execve(linker64, glibc ELF)\n$output"
        )
    }

    private fun runGlibcInterpreter(): Pair<ProbeState, String> {
        val binary = copyAsset("linux-glibc-dynamic")
        val integrity = verifyAsset(binary)
        if (!integrity.first) {
            return ProbeState.FAILED to "Path=${binary.absolutePath}\n${integrity.second}" +
                "Execution skipped because the packaged ELF did not match its build checksum.\n"
        }
        val info = ElfInspector.inspect(binary)
        val chmod = nativeProbe.nativeChmod(binary.absolutePath, OWNER_RWX)
        if (!chmod.contains("return=0")) {
            return ProbeState.FAILED to "ELF=${binary.absolutePath}\n" +
                "Native service PID=${nativeProbe.lastPid}\n${integrity.second}$chmod" +
                "Interpreter invocation was not attempted because chmod failed.\n"
        }
        val interpreter = info.interpreter?.let(::File)
            ?: return ProbeState.FAILED to
                "Dynamic Linux ELF has no PT_INTERP; expected a glibc interpreter.\n"
        if (!interpreter.exists()) {
            return ProbeState.UNSUPPORTED to
                "ELF PT_INTERP=${interpreter.absolutePath} is absent on this device.\n" +
                "No interpreter was downloaded or substituted.\n" +
                "Native service PID=${nativeProbe.lastPid}\n${integrity.second}$chmod"
        }
        val output = nativeProbe.nativeRun(
            arrayOf(interpreter.absolutePath, binary.absolutePath),
            EXEC_TIMEOUT_MS
        )
        return state(
            output.contains("execve-result=0") && output.contains("LINUX_GLIBC_DYNAMIC_OK") &&
                output.contains("exit_status=0"),
            "ELF=${binary.absolutePath} PT_INTERP=${interpreter.absolutePath}\n" +
                "Native service PID=${nativeProbe.lastPid}\n" +
                "System calls: child execve(interpreter, ELF)\n${integrity.second}$chmod$output"
        )
    }

    private fun unsupportedLoader(
        name: String,
        candidateNames: List<String>
    ): Pair<ProbeState, String> {
        val inspected = listOf(
            File(context.filesDir, "bin"),
            File(context.applicationInfo.nativeLibraryDir)
        )
            .map { directory -> directory to directory.listFiles().orEmpty() }
        val found = inspected.flatMap { (_, files) ->
            files.filter { file ->
                candidateNames.any { candidate ->
                    file.name.equals(candidate, ignoreCase = true) ||
                        file.name.startsWith("$candidate.", ignoreCase = true)
                }
            }
        }
        return if (found.isEmpty()) {
            ProbeState.UNSUPPORTED to
                "$name is not packaged or installed. No external app or network download was attempted.\n" +
                "Inspected: ${inspected.joinToString { (directory, files) ->
                    "${directory.absolutePath} entries=${files.joinToString { it.name }}"
                }}\n"
        } else {
            ProbeState.NOT_TESTED to
                "Candidate found but automated invocation is not configured: ${found.joinToString()}\n"
        }
    }

    private fun copyAsset(name: String): File {
        val directory = File(context.filesDir, "probe-binaries")
        check(directory.exists() || directory.mkdirs()) { "Unable to create ${directory.absolutePath}" }
        val file = File(directory, name)
        context.assets.open(name).use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        return file
    }

    private fun verifyAsset(file: File): Pair<Boolean, String> {
        val expected = context.assets.open("SHA256SUMS").bufferedReader().useLines { lines ->
            lines.firstOrNull { it.trim().endsWith("  ${file.name}") }
                ?.substringBefore(' ')
        }
        val actual = java.security.MessageDigest.getInstance("SHA-256")
            .digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        return (expected != null && expected.equals(actual, ignoreCase = true)) to
            "SHA-256 path=${file.absolutePath} expected=${expected ?: "<missing>"} actual=$actual\n"
    }

    private fun readText(path: String): String = try {
        File(path).readText()
    } catch (failure: Exception) {
        "<unavailable: ${failure.javaClass.simpleName}: ${failure.message}>"
    }

    private fun String.trimOrUnavailable(): String = trim().ifEmpty { "<empty>" }

    private fun state(passed: Boolean, details: String) =
        (if (passed) ProbeState.PASSED else ProbeState.FAILED) to details

    companion object {
        private const val JNI_EXPECTED = 0x4e4f4d41
        private const val APK_EXECUTABLE = "libnomad_apk_exec.so"
        private const val EXEC_TIMEOUT_MS = 5_000
        private const val QEMU_TIMEOUT_MS = 3_000
        private const val ELF_MACHINE_AARCH64 = 183
        private const val OWNER_RWX = 0x1c0
    }
}

internal fun qemuHengeVersionMarker(output: String): String? =
    Regex("""\bhenge-[A-Za-z0-9][A-Za-z0-9._-]*""").find(output)?.value
