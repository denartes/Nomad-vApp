package org.nomad.vapp

import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.UUID

private object CortexProcessIdentity {
    val value: String = UUID.randomUUID().toString()
}

class ProbeRunner(private val context: Context) {
    private val nativeProbe by lazy { NativeProbe(context) }
    private val cortexBackend by lazy { CortexRuntimeBackend(context) }

    fun run(spec: ProbeSpec, onProgress: (String) -> Unit = {}): ProbeResult {
        val started = System.nanoTime()
        val (state, details) = try {
            execute(spec, onProgress)
        } catch (failure: Throwable) {
            ProbeState.FAILED to "Unexpected probe error: ${failure.javaClass.name}: " +
                "${failure.message ?: "<no message>"}\n"
        }
        val duration = (System.nanoTime() - started) / 1_000_000
        return ProbeResult(spec, state, details, duration)
    }

    private fun execute(spec: ProbeSpec, onProgress: (String) -> Unit): Pair<ProbeState, String> = when (spec.id) {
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
        "cortex-runtime" -> testCortexRuntime()
        "cortex-integrity" -> testCortexIntegrity()
        "debian-provision" -> testDebianProvisioning(onProgress)
        "cortex-prepare" -> testCortexPreparation(onProgress)
        "cortex-static" -> testCortexLinuxElf("linux-static", "LINUX_STATIC_OK", onProgress)
        "cortex-glibc" -> testCortexLinuxElf(
            "linux-glibc-dynamic", "LINUX_GLIBC_DYNAMIC_OK", onProgress
        )
        "debian-identification" -> testDebianIdentification(onProgress)
        "cortex-shell" -> testCortexShell(onProgress)
        "cortex-children" -> testCortexChildren(onProgress)
        "cortex-paths" -> testCortexPathTranslation(onProgress)
        "cortex-temp-files" -> testCortexTemporaryFiles(onProgress)
        "cortex-persistence" -> testCortexPersistence(onProgress)
        "debian-packages" -> testDebianPackageDatabase(onProgress)
        "cortex-termination" -> testCortexTermination(onProgress)
        else -> ProbeState.NOT_TESTED to "Unknown test identifier: ${spec.id}\n"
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

    private fun testCortexRuntime(): Pair<ProbeState, String> {
        if (Build.SUPPORTED_ABIS.none { it == "arm64-v8a" }) {
            return ProbeState.UNSUPPORTED to "This APK contains only the ARM64 Cortex runtime.\n"
        }
        if (!cortexBackend.isAvailable()) {
            return ProbeState.FAILED to "Cortex v1.30.12 runtime libraries are missing from " +
                "${context.applicationInfo.nativeLibraryDir}.\n"
        }
        val result = cortexBackend.version()
        val output = formatCortexExecution(result)
        val reportsVersion = result.standardOutput.contains(CortexRuntimeBackend.RUNTIME_VERSION) ||
            result.standardError.contains(CortexRuntimeBackend.RUNTIME_VERSION)
        return state(result.exitStatus == 0 && !result.timedOut && reportsVersion, output)
    }

    private fun testCortexIntegrity(): Pair<ProbeState, String> {
        if (!cortexBackend.isAvailable()) {
            return ProbeState.FAILED to "Cortex runtime components are unavailable.\n"
        }
        val results = cortexBackend.verifyRuntimeLibraries()
        val passed = results.all { (_, status) -> status.startsWith("verified:") }
        return state(
            passed,
            "Runtime version=${CortexRuntimeBackend.RUNTIME_VERSION}\n" +
                results.joinToString(separator = "\n") { (name, status) ->
                    "SHA-256 library=$name $status"
                } + "\n"
        )
    }

    private fun testDebianProvisioning(onProgress: (String) -> Unit): Pair<ProbeState, String> {
        val provisioner = CortexRootfsProvisioner(context, onProgress)
        val rootfs = provisioner.provision()
        val passed = provisioner.isProvisioned(rootfs) && provisioner.imageLayerIsVerified()
        return state(
            passed,
            "Rootfs path=${rootfs.absolutePath}\n" +
                "Original OS image path=${File(context.filesDir, "os-images/debian-12-arm64-rootfs-layer.tar.gz").absolutePath}\n" +
                "Pinned Debian manifest=${CortexRootfsProvisioner.IMAGE_MANIFEST_DIGEST}\n" +
                "Pinned layer=${CortexRootfsProvisioner.IMAGE_LAYER_DIGEST}\n" +
                "Image digest verified=${provisioner.imageLayerIsVerified()}\n"
        )
    }

    private fun testCortexPreparation(onProgress: (String) -> Unit): Pair<ProbeState, String> {
        val provisioner = CortexRootfsProvisioner(context, onProgress)
        if (!provisioner.isProvisioned()) {
            return ProbeState.NOT_TESTED to
                "Debian 12 rootfs is not provisioned; run the Debian provisioning test first.\n"
        }
        val result = cortexBackend.prepareRootfs(provisioner.rootfs)
        return state(
            result.exitStatus == 0 && !result.timedOut,
            "Cortex --prepare modifies the private rootfs (hook installation, glibc syscall " +
                "patching and absolute-link preparation).\n" + formatCortexExecution(result)
        )
    }

    private fun testCortexLinuxElf(
        assetName: String,
        expectedOutput: String,
        onProgress: (String) -> Unit
    ): Pair<ProbeState, String> {
        val provisioner = CortexRootfsProvisioner(context, onProgress)
        if (!provisioner.isProvisioned()) {
            return ProbeState.NOT_TESTED to
                "Debian 12 rootfs is not provisioned; run the Debian provisioning test first.\n"
        }
        val binary = copyAsset(assetName)
        val integrity = verifyAsset(binary)
        if (!integrity.first) {
            return ProbeState.FAILED to "Probe ELF integrity verification failed.\n${integrity.second}"
        }
        val info = ElfInspector.inspect(binary)
        if (info.machine != ELF_MACHINE_AARCH64 ||
            (assetName == "linux-static" && info.interpreter != null) ||
            (assetName == "linux-glibc-dynamic" &&
                info.interpreter != "/lib/ld-linux-aarch64.so.1")
        ) {
            return ProbeState.FAILED to
                "Probe ELF architecture or interpreter did not match the expected ARM64 test.\n" +
                "${info.describe()}\n${integrity.second}"
        }
        val guestBinary = File(provisioner.rootfs, "tmp/nomad-${assetName}-cortex")
        guestBinary.parentFile?.mkdirs()
        binary.inputStream().use { input ->
            FileOutputStream(guestBinary).use { output -> input.copyTo(output) }
        }
        val chmod = nativeProbe.nativeChmod(guestBinary.absolutePath, OWNER_RWX)
        if (!chmod.contains("return=0")) {
            return ProbeState.FAILED to "Cortex probe ELF could not be made executable.\n" +
                "${info.describe()}\n${integrity.second}$chmod"
        }
        val command = "/tmp/${guestBinary.name}"
        val result = cortexBackend.execute(
            LinuxExecutionRequest(provisioner.rootfs, command, timeoutMs = EXEC_TIMEOUT_MS.toLong())
        )
        val passed = result.exitStatus == 0 && !result.timedOut &&
            result.standardOutput.contains(expectedOutput)
        return state(
            passed,
            "Guest ELF=$command\nRootfs path=${provisioner.rootfs.absolutePath}\n" +
                "${info.describe()}\n${integrity.second}$chmod" +
                formatCortexExecution(result)
        )
    }

    private fun testDebianIdentification(onProgress: (String) -> Unit): Pair<ProbeState, String> {
        val rootfs = requireProvisionedRootfs(onProgress)
            ?: return notProvisioned()
        val result = cortexShell(
            rootfs,
            listOf("-c", "cat /etc/os-release"),
            timeoutMs = EXEC_TIMEOUT_MS.toLong()
        )
        val passed = result.exitStatus == 0 && !result.timedOut &&
            result.standardOutput.contains("ID=debian") &&
            result.standardOutput.contains("VERSION_ID=\"12\"")
        return state(passed, formatCortexExecution(result))
    }

    private fun testCortexShell(onProgress: (String) -> Unit): Pair<ProbeState, String> {
        val rootfs = requireProvisionedRootfs(onProgress) ?: return notProvisioned()
        val result = cortexBackend.execute(
            LinuxExecutionRequest(
                rootfs = rootfs,
                executable = "/bin/sh",
                arguments = listOf(
                    "-c",
                    "IFS= read -r input; printf '%s|%s|%s' " +
                        "\"\$NOMAD_CORTEX_ENV\" \"\$PWD\" \"\$input\""
                ),
                environment = mapOf("NOMAD_CORTEX_ENV" to "guest-visible"),
                workingDirectory = "/tmp",
                standardInput = "stdin-visible\n".toByteArray(),
                timeoutMs = EXEC_TIMEOUT_MS.toLong()
            )
        )
        val passed = result.exitStatus == 0 && !result.timedOut &&
            result.standardOutput == "guest-visible|/tmp|stdin-visible"
        return state(passed, formatCortexExecution(result))
    }

    private fun testCortexChildren(onProgress: (String) -> Unit): Pair<ProbeState, String> {
        val rootfs = requireProvisionedRootfs(onProgress) ?: return notProvisioned()
        val result = cortexShell(
            rootfs,
            listOf("-c", "/bin/sh -c 'printf CHILD_PROCESS_OK'"),
            timeoutMs = EXEC_TIMEOUT_MS.toLong()
        )
        val passed = result.exitStatus == 0 && !result.timedOut &&
            result.standardOutput == "CHILD_PROCESS_OK"
        return state(passed, formatCortexExecution(result))
    }

    private fun testCortexPathTranslation(onProgress: (String) -> Unit): Pair<ProbeState, String> {
        val rootfs = requireProvisionedRootfs(onProgress) ?: return notProvisioned()
        val result = cortexShell(
            rootfs,
            listOf("-c", "test -r /etc/os-release && test -x /usr/bin/env && pwd"),
            workingDirectory = "/tmp"
        )
        val passed = result.exitStatus == 0 && !result.timedOut &&
            result.standardOutput.trim() == "/tmp"
        return state(
            passed,
            "Checks guest absolute paths /etc/os-release and /usr/bin/env while cwd is /tmp.\n" +
                formatCortexExecution(result)
        )
    }

    private fun testCortexTemporaryFiles(onProgress: (String) -> Unit): Pair<ProbeState, String> {
        val rootfs = requireProvisionedRootfs(onProgress) ?: return notProvisioned()
        val guestPath = "/tmp/nomad-cortex-temp-${System.currentTimeMillis()}"
        val result = cortexShell(
            rootfs,
            listOf(
                "-c",
                "printf TEMP_FILE_OK > '$guestPath' && " +
                    "test \"\$(cat '$guestPath')\" = TEMP_FILE_OK && " +
                    "rm '$guestPath' && test ! -e '$guestPath' && printf TEMP_FILE_REMOVED"
            )
        )
        val passed = result.exitStatus == 0 && !result.timedOut &&
            result.standardOutput == "TEMP_FILE_REMOVED" &&
            !File(rootfs, guestPath.removePrefix("/")).exists()
        return state(passed, formatCortexExecution(result))
    }

    private fun testCortexPersistence(onProgress: (String) -> Unit): Pair<ProbeState, String> {
        val rootfs = requireProvisionedRootfs(onProgress) ?: return notProvisioned()
        val preferences = context.getSharedPreferences(PERSISTENCE_PREFS, Context.MODE_PRIVATE)
        val currentPid = Process.myPid()
        val currentInstance = CortexProcessIdentity.value
        val previousPid = preferences.getInt(PERSISTENCE_PID_KEY, -1)
        val previousInstance = preferences.getString(PERSISTENCE_INSTANCE_KEY, null)
        val guestFile = "/tmp/nomad-cortex-persistent-probe"
        val restarted = previousInstance != null && previousInstance != currentInstance
        val result = if (restarted) {
            cortexShell(rootfs, listOf("-c", "cat '$guestFile'"))
        } else {
            cortexShell(
                rootfs,
                listOf("-c", "printf PERSISTENT_GUEST_FILE > '$guestFile' && cat '$guestFile'")
            )
        }
        val savedInstance = preferences.edit()
            .putInt(PERSISTENCE_PID_KEY, currentPid)
            .putString(PERSISTENCE_INSTANCE_KEY, currentInstance)
            .commit()
        if (!savedInstance) {
            return ProbeState.FAILED to
                "Could not persist the app process identity needed to verify restart persistence.\n" +
                formatCortexExecution(result)
        }
        if (!restarted) {
            val persisted = result.exitStatus == 0 && result.standardOutput == "PERSISTENT_GUEST_FILE"
            return (if (persisted) ProbeState.NOT_TESTED else ProbeState.FAILED) to
                "The persistent guest file was ${if (persisted) "written" else "not written"} in " +
                "Android process PID=$currentPid. Restart the app and rerun this probe to verify " +
                "cross-process persistence; this run cannot claim restart persistence.\n" +
                formatCortexExecution(result)
        }
        val passed = result.exitStatus == 0 && !result.timedOut &&
            result.standardOutput == "PERSISTENT_GUEST_FILE"
        return state(
            passed,
            "Previous Android process PID=$previousPid current PID=$currentPid; " +
                "persistent guest file=$guestFile\n" + formatCortexExecution(result)
        )
    }

    private fun testDebianPackageDatabase(onProgress: (String) -> Unit): Pair<ProbeState, String> {
        val rootfs = requireProvisionedRootfs(onProgress) ?: return notProvisioned()
        val result = cortexShell(
            rootfs,
            listOf("-c", "test -r /var/lib/dpkg/status && head -n 1 /var/lib/dpkg/status")
        )
        val passed = result.exitStatus == 0 && !result.timedOut &&
            result.standardOutput.startsWith("Package:")
        return state(passed, formatCortexExecution(result))
    }

    private fun testCortexTermination(onProgress: (String) -> Unit): Pair<ProbeState, String> {
        val rootfs = requireProvisionedRootfs(onProgress) ?: return notProvisioned()
        val result = cortexBackend.execute(
            LinuxExecutionRequest(
                rootfs = rootfs,
                executable = "/bin/sh",
                arguments = listOf("-c", "sleep 30 & echo CHILD_PID=\$!; wait"),
                timeoutMs = TERMINATION_TIMEOUT_MS
            )
        )
        val childPid = result.standardOutput.lineSequence()
            .firstOrNull { it.startsWith("CHILD_PID=") }
            ?.substringAfter('=')
            ?.toIntOrNull()
        val childProcess = childPid?.let { File("/proc/$it") }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (childProcess?.exists() == true && System.nanoTime() < deadline) {
            Thread.sleep(50)
        }
        val childGone = childPid != null && childProcess?.exists() == false
        val passed = result.timedOut && result.exitStatus == null &&
            result.terminatedChildCount > 0 && childGone
        return state(
            passed,
            "Observed guest child PID=${childPid ?: "<not captured>"} " +
                "present_after_cleanup=${childProcess?.exists() ?: "<unknown>"}\n" +
                formatCortexExecution(result)
        )
    }

    private fun cortexShell(
        rootfs: File,
        arguments: List<String>,
        workingDirectory: String = "/",
        timeoutMs: Long = LinuxExecutionRequest.DEFAULT_TIMEOUT_MS
    ): LinuxExecutionResult = cortexBackend.execute(
        LinuxExecutionRequest(
            rootfs = rootfs,
            executable = "/bin/sh",
            arguments = arguments,
            workingDirectory = workingDirectory,
            timeoutMs = timeoutMs
        )
    )

    private fun requireProvisionedRootfs(onProgress: (String) -> Unit): File? {
        val provisioner = CortexRootfsProvisioner(context, onProgress)
        return provisioner.rootfs.takeIf(provisioner::isProvisioned)
    }

    private fun notProvisioned() =
        ProbeState.NOT_TESTED to
            "Debian 12 rootfs is not provisioned; run the Debian provisioning test first.\n"

    private fun formatCortexExecution(result: LinuxExecutionResult): String = buildString {
        appendLine("Execution mechanism: Cortex v${CortexRuntimeBackend.RUNTIME_VERSION} standalone launcher")
        appendLine("Actual command arguments (JSON): ${org.json.JSONArray(result.command)}")
        appendLine("Android process PID=${result.hostPid ?: "<unavailable>"}")
        appendLine("Elapsed time: ${result.durationMs}ms")
        appendLine("Timed out: ${result.timedOut}")
        appendLine("Terminated child processes observed: ${result.terminatedChildCount}")
        appendLine("Output truncated: ${result.outputTruncated}")
        appendLine("stdout:")
        appendLine(result.standardOutput)
        appendLine("stderr:")
        appendLine(result.standardError)
        appendLine("exit_status=${result.exitStatus ?: "<not exited or timed out>"}")
        result.failure?.let { appendLine("Failure: $it") }
        result.inputFailure?.let { appendLine("Standard input failure: $it") }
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
        private const val TERMINATION_TIMEOUT_MS = 750L
        private const val PERSISTENCE_PREFS = "cortex_diagnostics"
        private const val PERSISTENCE_PID_KEY = "last_cortex_persistence_probe_pid"
        private const val PERSISTENCE_INSTANCE_KEY = "last_cortex_persistence_probe_instance"
        private const val ELF_MACHINE_AARCH64 = 183
        private const val OWNER_RWX = 0x1c0
    }
}
