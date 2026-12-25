package org.nomad.vapp

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.os.Process as AndroidProcess
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal interface LinuxExecutionBackend {
    fun isAvailable(): Boolean
    fun execute(request: LinuxExecutionRequest): LinuxExecutionResult
}

internal data class LinuxExecutionRequest(
    val rootfs: File,
    val executable: String,
    val arguments: List<String> = emptyList(),
    val environment: Map<String, String> = emptyMap(),
    val workingDirectory: String = "/",
    val guestUser: String = "0:0",
    val standardInput: ByteArray = byteArrayOf(),
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 10_000L
    }
}

internal data class LinuxExecutionResult(
    val command: List<String>,
    val hostPid: Int?,
    val standardOutput: String,
    val standardError: String,
    val exitStatus: Int?,
    val timedOut: Boolean,
    val durationMs: Long,
    val terminatedChildCount: Int,
    val failure: String? = null,
    val outputTruncated: Boolean = false,
    val inputFailure: String? = null
)

internal class CortexRuntimeBackend(
    private val context: Context
) : LinuxExecutionBackend {
    private val nativeLibraryDirectory = File(context.applicationInfo.nativeLibraryDir)
    private val runner = File(nativeLibraryDirectory, RUNNER_NAME)
    private val processLauncher = File(nativeLibraryDirectory, PROCESS_LAUNCHER_NAME)

    override fun isAvailable(): Boolean =
        runner.isFile && runner.canExecute() &&
            processLauncher.isFile && processLauncher.canExecute() &&
            File(nativeLibraryDirectory, EXEC_NAME).isFile &&
            File(nativeLibraryDirectory, HOOK_NAME).isFile

    override fun execute(request: LinuxExecutionRequest): LinuxExecutionResult {
        require(isAvailable()) { "Cortex v$RUNTIME_VERSION ARM64 runtime is unavailable." }
        validateRequest(request)
        val command = buildList {
            add(runner.absolutePath)
            add("--rootfs")
            add(request.rootfs.absolutePath)
            add("--user")
            add(request.guestUser)
            add("--cwd")
            add(request.workingDirectory)
            request.environment.forEach { (name, value) ->
                add("--env")
                add("$name=$value")
            }
            add("--")
            add(request.executable)
            addAll(request.arguments)
        }
        return run(command, request.standardInput, request.timeoutMs)
    }

    fun version(): LinuxExecutionResult {
        require(isAvailable()) { "Cortex v$RUNTIME_VERSION ARM64 runtime is unavailable." }
        return run(listOf(runner.absolutePath, "--version"), byteArrayOf(), VERSION_TIMEOUT_MS)
    }

    fun prepareRootfs(rootfs: File, timeoutMs: Long = PREPARE_TIMEOUT_MS): LinuxExecutionResult {
        require(isAvailable()) { "Cortex v$RUNTIME_VERSION ARM64 runtime is unavailable." }
        require(rootfs.isDirectory) { "Rootfs directory does not exist: ${rootfs.absolutePath}" }
        return run(
            listOf(runner.absolutePath, "--rootfs", rootfs.absolutePath, "--prepare"),
            byteArrayOf(),
            timeoutMs
        )
    }

    fun verifyRuntimeLibraries(): List<Pair<String, String>> {
        val expected = context.assets.open("cortex-runtime/SHA256SUMS")
            .bufferedReader().useLines { lines ->
                lines.mapNotNull { line ->
                    val fields = line.trim().split(Regex("\\s+"), limit = 2)
                    if (fields.size == 2) fields[1] to fields[0] else null
                }.toMap()
            }
        return REQUIRED_LIBRARY_NAMES.map { name ->
            val file = File(nativeLibraryDirectory, name)
            val actual = if (file.isFile) sha256(file) else "<missing>"
            name to if (actual.equals(expected[name], ignoreCase = true)) "verified:$actual"
            else "mismatch expected=${expected[name] ?: "<missing>"} actual=$actual"
        }
    }

    private fun validateRequest(request: LinuxExecutionRequest) {
        require(request.rootfs.isDirectory) {
            "Rootfs directory does not exist: ${request.rootfs.absolutePath}"
        }
        require(request.executable.isNotBlank() && '\u0000' !in request.executable) {
            "Executable path must not be empty or contain NUL."
        }
        require(request.arguments.none { '\u0000' in it }) {
            "Arguments must not contain NUL."
        }
        require(request.workingDirectory.startsWith('/') && '\u0000' !in request.workingDirectory) {
            "Working directory must be an absolute guest path."
        }
        require(request.guestUser.matches(Regex("[0-9]+:[0-9]+(?:,[0-9]+)*"))) {
            "Guest user must be UID:GID[,GROUP...]; guest IDs do not grant Android privileges."
        }
        require(request.timeoutMs > 0) { "Execution timeout must be positive." }
        request.environment.forEach { (name, value) ->
            require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && '\u0000' !in value) {
                "Invalid environment variable: $name"
            }
            require(!name.startsWith("LD_") && !name.startsWith("CORTEX_")) {
                "LD_* and CORTEX_* variables are reserved by the Cortex runtime."
            }
        }
    }

    private fun run(
        command: List<String>,
        standardInput: ByteArray,
        timeoutMs: Long
    ): LinuxExecutionResult {
        val startedAt = System.nanoTime()
        val pidFile = File.createTempFile("nomad-cortex-", ".pid", context.cacheDir)
        pidFile.delete()
        val hostCommand = buildList {
            add(processLauncher.absolutePath)
            add("--pid-file")
            add(pidFile.absolutePath)
            add("--")
            addAll(command)
        }
        val process = try {
            ProcessBuilder(hostCommand).start()
        } catch (failure: Exception) {
            pidFile.delete()
            return LinuxExecutionResult(
                command, null, "", "", null, false, elapsedMs(startedAt), 0,
                "Unable to start Cortex: ${failure.javaClass.simpleName}: ${failure.message}"
            )
        }

        val stdout = StreamCapture(process.inputStream)
        val stderr = StreamCapture(process.errorStream)
        val outputThread = Thread(stdout, "cortex-stdout").apply { start() }
        val errorThread = Thread(stderr, "cortex-stderr").apply { start() }
        val inputFailure = arrayOfNulls<String>(1)
        val inputThread = Thread({
            try {
                process.outputStream.use { it.write(standardInput) }
            } catch (failure: Exception) {
                inputFailure[0] = "${failure.javaClass.simpleName}: ${failure.message}"
            }
        }, "cortex-stdin").apply { start() }

        var timedOut = false
        var interrupted = false
        var exitStatus: Int? = null
        var terminatedChildren = 0
        var hostPid: Int? = null
        try {
            hostPid = readPid(pidFile)
            if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                exitStatus = process.exitValue()
                hostPid = hostPid ?: readPid(pidFile)
            } else {
                timedOut = true
                hostPid = hostPid ?: awaitHostPid(pidFile, process, PID_FILE_TIMEOUT_MS)
                if (hostPid != null) terminatedChildren = terminateDescendants(hostPid.toLong())
                process.destroyForcibly()
                process.waitFor(PROCESS_CLEANUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
        } catch (failure: InterruptedException) {
            interrupted = true
            timedOut = true
            hostPid = hostPid ?: awaitHostPid(pidFile, process, PID_FILE_TIMEOUT_MS)
            if (hostPid != null) terminatedChildren = terminateDescendants(hostPid.toLong())
            process.destroyForcibly()
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.closeQuietly()
            process.errorStream.closeQuietly()
            process.outputStream.closeQuietly()
            if (outputThread.joinQuietly(OUTPUT_JOIN_TIMEOUT_MS)) interrupted = true
            if (errorThread.joinQuietly(OUTPUT_JOIN_TIMEOUT_MS)) interrupted = true
            if (inputThread.joinQuietly(INPUT_JOIN_TIMEOUT_MS)) interrupted = true
            pidFile.delete()
            if (interrupted) Thread.currentThread().interrupt()
        }
        return LinuxExecutionResult(
            command = command,
            hostPid = hostPid,
            standardOutput = stdout.text(),
            standardError = stderr.text(),
            exitStatus = exitStatus,
            timedOut = timedOut,
            durationMs = elapsedMs(startedAt),
            terminatedChildCount = terminatedChildren,
            outputTruncated = stdout.truncated || stderr.truncated,
            inputFailure = inputFailure[0]
        )
    }

    private fun readPid(pidFile: File): Int? = try {
        pidFile.readText().toIntOrNull()?.takeIf { it > 0 }
    } catch (_: Exception) {
        null
    }

    @Throws(InterruptedException::class)
    private fun awaitHostPid(pidFile: File, process: Process, timeoutMs: Long): Int? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        var pid = readPid(pidFile)
        while (pid == null && process.isAlive && System.nanoTime() < deadline) {
            Thread.sleep(PID_POLL_INTERVAL_MS)
            pid = readPid(pidFile)
        }
        return pid
    }

    private fun terminateDescendants(rootPid: Long): Int {
        val descendants = linkedSetOf<Int>()
        fun collect(parentPid: Int, depth: Int) {
            if (depth >= MAX_PROCESS_TREE_DEPTH || descendants.size >= MAX_PROCESSES_TO_CLEAN) return
            val children = File("/proc/$parentPid/task").listFiles().orEmpty()
                .flatMap { task ->
                    try {
                        File(task, "children").readText().trim().split(Regex("\\s+"))
                            .mapNotNull(String::toIntOrNull)
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            children.forEach { childPid ->
                if (childPid > 0 && childPid != AndroidProcess.myPid() &&
                    descendants.add(childPid)
                ) {
                    collect(childPid, depth + 1)
                }
            }
        }
        collect(rootPid.toInt(), 0)
        try {
            Os.kill(-rootPid.toInt(), OsConstants.SIGKILL)
        } catch (_: Exception) {
            // Fall back to the observed same-UID process tree.
        }
        var attempts = 0
        while (attempts < PROCESS_GROUP_CLEANUP_ATTEMPTS) {
            collect(rootPid.toInt(), 0)
            descendants.toList().forEach { collect(it, 1) }
            val liveDescendants = descendants.filter { File("/proc/$it").exists() }
            try {
                Os.kill(-rootPid.toInt(), OsConstants.SIGKILL)
            } catch (_: Exception) {
                // Individual same-UID cleanup below remains available.
            }
            killSameUidProcesses(liveDescendants)
            attempts++
            try {
                Thread.sleep(PROCESS_GROUP_CLEANUP_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        collect(rootPid.toInt(), 0)
        descendants.toList().forEach { collect(it, 1) }
        killSameUidProcesses(descendants.toList())
        return descendants.size
    }

    private fun killSameUidProcesses(processes: List<Int>) {
        processes.asReversed().forEach { pid ->
            try {
                val uid = File("/proc/$pid/status").useLines { lines ->
                    lines.firstOrNull { it.startsWith("Uid:") }
                        ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
                }
                if (uid == AndroidProcess.myUid()) AndroidProcess.killProcess(pid)
            } catch (_: Exception) {
                // The process may have exited before cleanup reached it.
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun elapsedMs(startedAt: Long) = (System.nanoTime() - startedAt) / 1_000_000

    private fun Closeable.closeQuietly() {
        try {
            close()
        } catch (_: Exception) {
            // Closing pipes after forcibly stopping a process is best effort.
        }
    }

    private fun Thread.joinQuietly(timeoutMs: Long): Boolean = try {
        join(timeoutMs)
        false
    } catch (_: InterruptedException) {
        true
    }

    private class StreamCapture(private val input: InputStream) : Runnable {
        private val output = ByteArrayOutputStream()
        private val lock = Any()
        private val wasTruncated = AtomicBoolean(false)

        override fun run() {
            input.use { stream ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    synchronized(lock) {
                        val remaining = MAX_CAPTURE_BYTES - output.size()
                        if (remaining > 0) output.write(buffer, 0, minOf(count, remaining))
                        if (count > remaining) wasTruncated.set(true)
                    }
                }
            }
        }

        fun text(): String = synchronized(lock) {
            output.toString(Charsets.UTF_8.name())
        }

        val truncated: Boolean
            get() = wasTruncated.get()
    }

    companion object {
        const val RUNTIME_VERSION = "1.30.12"
        const val RUNNER_NAME = "libcortex-run.so"
        private const val PROCESS_LAUNCHER_NAME = "libnomad_cortex_process_launcher.so"
        private const val EXEC_NAME = "libcortex-exec.so"
        private const val HOOK_NAME = "libcortex-hook.so"
        private val REQUIRED_LIBRARY_NAMES = listOf(RUNNER_NAME, EXEC_NAME, HOOK_NAME)
        private const val MAX_CAPTURE_BYTES = 1_048_576
        private const val VERSION_TIMEOUT_MS = 5_000L
        private const val PREPARE_TIMEOUT_MS = 120_000L
        private const val PROCESS_CLEANUP_TIMEOUT_MS = 2_000L
        private const val OUTPUT_JOIN_TIMEOUT_MS = 2_000L
        private const val INPUT_JOIN_TIMEOUT_MS = 1_000L
        private const val PID_FILE_TIMEOUT_MS = 500L
        private const val PID_POLL_INTERVAL_MS = 5L
        private const val PROCESS_GROUP_CLEANUP_ATTEMPTS = 4
        private const val PROCESS_GROUP_CLEANUP_INTERVAL_MS = 25L
        private const val MAX_PROCESS_TREE_DEPTH = 32
        private const val MAX_PROCESSES_TO_CLEAN = 256
    }
}
