// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.pm.PackageManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process as AndroidProcess
import android.util.Log
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.net.Inet4Address
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit

interface LocalVmListener {
    fun onVmState(state: String)
    fun onVmOutput(text: String)
    fun onVmCommandStateChanged()
}

class LocalVmService : Service() {
    inner class LocalVmBinder : Binder() {
        fun service(): LocalVmService = this@LocalVmService
    }

    private val binder = LocalVmBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<LocalVmListener>()
    private val lock = Any()
    private val consoleLock = Any()
    private val diagnosticsLock = Any()
    private val pendingConsole = StringBuilder()
    private var consoleUpdateScheduled = false
    private var process: java.lang.Process? = null
    private var consoleInput: OutputStream? = null
    private var qmpSocket: LocalSocket? = null
    private var qmpPath: File? = null
    @Volatile private var qmpConnected = false
    private var starting = false
    @Volatile private var stopping = false
    private var commandCapture: GuestCommandCapture? = null
    @Volatile private var state = "Stopped"
    @Volatile private var logWarning: String? = null
    @Volatile private var bootTracker: VmBootTracker? = null
    @Volatile private var androidNetworkDescription = "Android network state has not been observed."
    @Volatile private var slirpUpstreamDns = "QEMU/libslirp default"
    private val logDirectory get() = File(filesDir, "vm/logs")
    private val connectivityManager get() = getSystemService(ConnectivityManager::class.java)
    private var networkCallbackRegistered = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refreshNetworkDescription(network)
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            refreshNetworkDescription(network, capabilities)
        }

        override fun onLost(network: Network) {
            refreshNetworkDescription(connectivityManager.activeNetwork)
        }
    }

    fun serialLog(): File = File(logDirectory, "guest-serial.log")
    fun emulatorLog(): File = File(logDirectory, "emulator.log")
    fun logStatus(): String = logWarning ?: "VM log capture active or complete."
    fun qmpStatus(): String = if (qmpConnected) "connected" else "not connected"
    fun networkStatus(): String =
        "$androidNetworkDescription; Guest DNS=10.0.2.3; SLIRP upstream DNS=$slirpUpstreamDns"

    override fun onBind(intent: Intent?): IBinder = binder

    fun subscribe(listener: LocalVmListener) {
        listeners += listener
        listener.onVmState(state)
    }

    fun unsubscribe(listener: LocalVmListener) {
        listeners -= listener
    }

    fun startVm(files: VmProvisioner.RuntimeFiles) {
        synchronized(lock) {
            check(process == null && !starting) { "A virtual machine is already starting or running." }
            val emulator = File(applicationInfo.nativeLibraryDir, QEMU_LIBRARY)
            check(emulator.isFile && emulator.canExecute()) {
                "The packaged ARM64 QEMU-Henge executable is missing or not executable."
            }
            check(files.kernel.isFile && files.initramfs.isFile && files.disk.isFile) {
                "The provisioned guest kernel, initramfs or persistent disk is missing."
            }
            startForeground(NOTIFICATION_ID, notification("Starting Linux VM"))
            stopping = false
            starting = true
            logWarning = null
            bootTracker = VmBootTracker(
                UUID.randomUUID().toString().replace("-", ""),
                files.rootUuid,
                files.bootRecoveryReason != null
            )
            synchronized(consoleLock) {
                pendingConsole.setLength(0)
                consoleUpdateScheduled = false
            }
            updateState(
                if (files.rootUuid == null) {
                    if (files.bootRecoveryReason == null) {
                        "Starting temporary Alpine netboot environment with QEMU-Henge…"
                    } else {
                        "Starting temporary Alpine netboot recovery environment with QEMU-Henge…"
                    }
                } else {
                    "Starting persistent Alpine guest with QEMU-Henge…"
                }
            )
            try {
                Thread({ runVm(emulator, files) }, "nomad-qemu-vm").start()
            } catch (failure: Exception) {
                starting = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                throw failure
            }
        }
    }

    internal fun executeGuestCommand(
        command: String,
        timeoutMs: Long = COMMAND_TIMEOUT_MS,
        maxOutputBytes: Int = GuestCommandCapture.DEFAULT_OUTPUT_BYTES,
        recordResult: Boolean = true,
        resultLogName: String = "guest-command.log",
        streamOutput: Boolean = false,
        stopVmOnFailure: Boolean = false,
        onProgress: (String) -> Unit = {},
        onComplete: (Result<GuestCommandResult>) -> Unit
    ) {
        val token = GuestCommandCapture.newToken()
        val progressListener: ((String) -> Unit)? = if (streamOutput) {
            { text ->
                appendCommandProgress(resultLogName, text)
                onProgress(text)
            }
        } else {
            null
        }
        val capture = GuestCommandCapture(
            token,
            maxOutputBytes,
            progressListener
        )
        try {
            val transport = GuestCommandCapture.transport(
                token,
                command,
                maxOutputBytes,
                streamOutput
            )
            synchronized(lock) {
                check(bootTracker?.phase == VmBootTracker.Phase.READY && !stopping) {
                    "Guest command execution requires a ready guest."
                }
                check(commandCapture == null) { "Another guest command is still running." }
                check(consoleInput != null) { "Guest serial console is not connected." }
                commandCapture = capture
            }
            notifyCommandStateChanged()
            Thread({
                val result = try {
                    if (streamOutput) beginCommandProgressLog(resultLogName)
                    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                    if (transport.uploadPath != null) {
                        capture.beginUpload()
                        transport.uploadRequests.forEachIndexed { index, request ->
                            sendGuestCommandInput(capture, request)
                            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                            check(remainingMs > 0) {
                                "Guest command transfer timed out before chunk $index was acknowledged."
                            }
                            capture.awaitUploadAck(
                                index,
                                minOf(UPLOAD_ACK_TIMEOUT_MS, remainingMs)
                            )
                        }
                        val verifyRequest = checkNotNull(transport.verifyRequest)
                        sendGuestCommandInput(capture, verifyRequest)
                        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                        check(remainingMs > 0) {
                            "Guest command transfer timed out during checksum verification."
                        }
                        capture.awaitUploadAck(
                            transport.uploadRequests.size,
                            minOf(UPLOAD_ACK_TIMEOUT_MS, remainingMs)
                        )
                        capture.finishUpload()
                    }
                    sendGuestCommandInput(capture, transport.executeRequest)
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    val response = capture.await(remainingMs.coerceAtLeast(1))
                        ?: error("Guest command timed out after ${timeoutMs / 1000} seconds.")
                    if (recordResult) {
                        if (streamOutput) {
                            appendCommandProgress(
                                resultLogName,
                                "Installer exit status: ${response.exitCode}\n"
                            )
                        } else {
                            recordCommandResult(response, resultLogName)
                        }
                    }
                    Result.success(response)
                } catch (failure: Exception) {
                    capture.abort(failure.message ?: "Guest command failed.")
                    if (streamOutput) {
                        appendCommandProgress(
                            resultLogName,
                            "Installer operation failed: " +
                                "${failure.message ?: failure.javaClass.simpleName}\n"
                        )
                    }
                    sendConsoleInput("\u0003")
                    transport.uploadPath?.let { path ->
                        if (!stopping) {
                            try {
                                Thread.sleep(100)
                                sendConsoleInput(
                                    "rm -f '$path' '/tmp/o-$token' '/tmp/e-$token'\n"
                                )
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                        }
                    }
                    if (stopVmOnFailure && !stopping) stopVm()
                    Result.failure(failure)
                } finally {
                    synchronized(lock) {
                        if (commandCapture === capture) commandCapture = null
                    }
                    notifyCommandStateChanged()
                }
                onComplete(result)
            }, "nomad-guest-command").start()
        } catch (failure: Exception) {
            synchronized(lock) {
                if (commandCapture === capture) commandCapture = null
            }
            notifyCommandStateChanged()
            onComplete(Result.failure(failure))
        }
    }

    private fun sendGuestCommandInput(capture: GuestCommandCapture, request: String) {
        synchronized(lock) {
            check(!capture.isComplete() && !stopping) {
                "Guest command was cancelled before the request could be sent."
            }
            val output = checkNotNull(consoleInput) { "Guest serial console is not connected." }
            output.write(request.toByteArray(StandardCharsets.UTF_8))
            output.flush()
        }
    }

    fun installPersistentAlpine(
        files: VmProvisioner.RuntimeFiles,
        onProgress: (String) -> Unit = {},
        onComplete: (Result<VmProvisioner.RuntimeFiles>) -> Unit
    ) {
        if (files.rootUuid != null) {
            onComplete(Result.failure(IllegalStateException("Persistent Alpine is already installed.")))
            return
        }
        preparePersistentAlpine(files, onProgress) { result ->
            result.fold(
                onSuccess = { onComplete(Result.success(it)) },
                onFailure = { onComplete(Result.failure(it)) }
            )
        }
    }

    private fun preparePersistentAlpine(
        files: VmProvisioner.RuntimeFiles,
        onProgress: (String) -> Unit,
        onComplete: (Result<VmProvisioner.RuntimeFiles>) -> Unit
    ) {
        executeGuestCommand(
            AlpineInstallCommands.mountInstalledBoot,
            timeoutMs = INSTALL_EXPORT_TIMEOUT_MS,
            maxOutputBytes = INSTALL_OUTPUT_LIMIT,
            recordResult = false
        ) { detectionResult ->
            val detection = detectionResult.getOrElse {
                val failure = installTransportFailure(
                    "existing installation discovery",
                    AlpineInstallCommands.mountInstalledBoot,
                    it
                )
                appendCommandProgress("guest-install.log", "$failure\n")
                onComplete(Result.failure(IllegalStateException(failure, it)))
                return@executeGuestCommand
            }
            if (detection.exitCode != 0) {
                logInstallStage("existing installation discovery", AlpineInstallCommands.mountInstalledBoot, detection)
                onComplete(
                    Result.failure(
                        IllegalStateException(
                            installStageFailure(
                                "existing installation discovery",
                                AlpineInstallCommands.mountInstalledBoot,
                                detection
                            )
                        )
                    )
                )
                return@executeGuestCommand
            }
            logInstallStage("existing installation discovery", AlpineInstallCommands.mountInstalledBoot, detection)
            if (detection.stdout.lineSequence().any { it == "INSTALLATION_FOUND=1" }) {
                onProgress("Existing Alpine installation found; recovering boot files read-only.\n")
                appendCommandProgress(
                    "guest-install.log",
                    "Recovery verification: installed Alpine root was identified using read-only ext4 mounts.\n"
                )
                exportInstalledAlpine(files, detection.stdout, onComplete)
                return@executeGuestCommand
            }
            onProgress("No existing Alpine installation detected on the blank guest disk.\n")
            appendCommandProgress(
                "guest-install.log",
                "Existing installation discovery: no partitions found; explicit installation may proceed.\n"
            )
            executeGuestCommand(
                AlpineInstallCommands.installSystem,
                timeoutMs = INSTALL_TIMEOUT_MS,
                maxOutputBytes = INSTALL_OUTPUT_LIMIT,
                resultLogName = "guest-install.log",
                streamOutput = true,
                stopVmOnFailure = true,
                onProgress = onProgress
            ) { installResult ->
                val install = installResult.getOrElse {
                    val failure = installTransportFailure(
                        "Alpine sys installation",
                        AlpineInstallCommands.installSystem,
                        it
                    )
                    appendCommandProgress("guest-install.log", "$failure\n")
                    onComplete(Result.failure(IllegalStateException(failure, it)))
                    return@executeGuestCommand
                }
                appendCommandProgress(
                    "guest-install.log",
                    "Stage: Alpine sys installation\nCommand:\n${AlpineInstallCommands.installSystem}\n" +
                        "Exit status: ${install.exitCode}\nstdout:\n${install.stdout}\nstderr:\n${install.stderr}\n"
                )
                if (install.exitCode != 0) {
                    onComplete(
                        Result.failure(
                            IllegalStateException(
                                installStageFailure(
                                    "Alpine sys installation",
                                    AlpineInstallCommands.installSystem,
                                    install
                                )
                            )
                        )
                    )
                    return@executeGuestCommand
                }
                executeGuestCommand(
                    AlpineInstallCommands.mountInstalledBoot,
                    timeoutMs = INSTALL_EXPORT_TIMEOUT_MS,
                    maxOutputBytes = INSTALL_OUTPUT_LIMIT,
                    recordResult = false
                ) { prepareResult ->
                    val prepared = prepareResult.getOrElse {
                        val failure = installTransportFailure(
                            "post-install filesystem verification",
                            AlpineInstallCommands.mountInstalledBoot,
                            it
                        )
                        appendCommandProgress("guest-install.log", "$failure\n")
                        onComplete(Result.failure(IllegalStateException(failure, it)))
                        return@executeGuestCommand
                    }
                    if (prepared.exitCode != 0 ||
                        prepared.stdout.lineSequence().none { it == "INSTALLATION_FOUND=1" }
                    ) {
                        logInstallStage(
                            "post-install filesystem verification",
                            AlpineInstallCommands.mountInstalledBoot,
                            prepared
                        )
                        onComplete(
                            Result.failure(
                                IllegalStateException(
                                    installStageFailure(
                                        "post-install filesystem verification",
                                        AlpineInstallCommands.mountInstalledBoot,
                                        prepared
                                    )
                                )
                            )
                        )
                    } else {
                        logInstallStage(
                            "post-install filesystem verification",
                            AlpineInstallCommands.mountInstalledBoot,
                            prepared
                        )
                        exportInstalledAlpine(files, prepared.stdout, onComplete)
                    }
                }
            }
        }
    }

    private fun exportInstalledAlpine(
        files: VmProvisioner.RuntimeFiles,
        report: String,
        onComplete: (Result<VmProvisioner.RuntimeFiles>) -> Unit
    ) {
        val values = Regex("(?m)^([A-Z0-9_]+)=(.*)$").findAll(report)
            .associate { it.groupValues[1] to it.groupValues[2] }
        val rootUuid = values["ROOT_UUID"]
        val bootUuid = values["BOOT_UUID"]
        val kernelBytes = values["KERNEL_BYTES"]?.toIntOrNull()
        val kernelSha256 = values["KERNEL_SHA256"]
        val initramfsBytes = values["INITRAMFS_BYTES"]?.toIntOrNull()
        val initramfsSha256 = values["INITRAMFS_SHA256"]
        if (rootUuid == null || bootUuid.isNullOrBlank() ||
            kernelBytes == null || kernelBytes !in 1..INSTALL_KERNEL_FILE_LIMIT ||
            initramfsBytes == null || initramfsBytes !in 1..INSTALL_INITRAMFS_FILE_LIMIT ||
            kernelSha256 == null || !kernelSha256.matches(Regex("[a-fA-F0-9]{64}")) ||
            initramfsSha256 == null || !initramfsSha256.matches(Regex("[a-fA-F0-9]{64}"))
        ) {
            appendCommandProgress(
                "guest-install.log",
                "Stage: boot configuration validation\nCommand: parse read-only installation report\n" +
                    "Exit status: unavailable\nOutput:\n$report\n"
            )
            onComplete(Result.failure(IllegalStateException(
                "Boot configuration validation failed: installed root/boot UUID, asset sizes or " +
                    "checksums were missing or invalid. Command: parse read-only installation report. " +
                    "Output: ${report.take(MAX_COMMAND_ERROR_CHARS)}; exit status: unavailable."
            )))
            return
        }
        exportInstalledBootFile(
            "vmlinuz-virt",
            INSTALL_KERNEL_FILE_LIMIT,
            kernelBytes,
            kernelSha256
        ) { kernelResult ->
            val kernel = kernelResult.getOrElse {
                onComplete(Result.failure(it))
                return@exportInstalledBootFile
            }
            exportInstalledBootFile(
                "initramfs-virt",
                INSTALL_INITRAMFS_FILE_LIMIT,
                initramfsBytes,
                initramfsSha256
            ) { initramfsResult ->
                val initramfs = initramfsResult.getOrElse {
                    onComplete(Result.failure(it))
                    return@exportInstalledBootFile
                }
                try {
                    val installed = storeInstalledBootFiles(
                        checkNotNull(files.disk.parentFile),
                        rootUuid,
                        kernel,
                        initramfs,
                        bootUuid
                    )
                    appendCommandProgress(
                        "guest-install.log",
                        "Stage: persistent boot configuration commit\nCommand: atomically persist " +
                            "verified kernel/initramfs and root UUID $rootUuid\nExit status: 0\n" +
                            "Kernel and initramfs sizes and SHA-256 values verified before metadata commit.\n"
                    )
                    onComplete(
                        Result.success(
                            files.copy(
                                kernel = installed.kernel,
                                initramfs = installed.initramfs,
                                rootUuid = installed.rootUuid
                            )
                        )
                    )
                } catch (failure: Exception) {
                    val detail =
                        "Stage 'persistent boot configuration commit' failed. Command: atomically " +
                            "write verified boot assets and installed-boot.properties. Exit status: unavailable. " +
                            "Output: ${failure.message ?: failure.javaClass.simpleName}"
                    appendCommandProgress("guest-install.log", "$detail\n")
                    onComplete(Result.failure(IllegalStateException(detail, failure)))
                }
            }
        }
    }

    private fun exportInstalledBootFile(
        filename: String,
        maxBytes: Int,
        expectedBytes: Int,
        expectedSha256: String,
        onComplete: (Result<ByteArray>) -> Unit
    ) {
        executeGuestCommand(
            "cat /mnt/nomad/boot/$filename",
            timeoutMs = INSTALL_EXPORT_TIMEOUT_MS,
            maxOutputBytes = maxBytes,
            recordResult = false
        ) { result ->
            val response = result.getOrElse {
                val failure = installTransportFailure(
                    "export installed $filename",
                    "cat /mnt/nomad/boot/$filename",
                    it
                )
                appendCommandProgress("guest-install.log", "$failure\n")
                onComplete(Result.failure(IllegalStateException(failure, it)))
                return@executeGuestCommand
            }
            if (response.exitCode != 0 ||
                !verifyExportedBootAsset(response.stdoutBytes, expectedBytes, expectedSha256)
            ) {
                appendCommandProgress(
                    "guest-install.log",
                    "Stage: export installed $filename\nCommand: cat /mnt/nomad/boot/$filename\n" +
                        "Exit status: ${response.exitCode}\nExpected bytes: $expectedBytes\n" +
                        "Expected SHA-256: $expectedSha256\nReceived bytes: ${response.stdoutBytes.size}\n" +
                        "Received SHA-256: ${bootAssetSha256(response.stdoutBytes)}\n" +
                        "stderr:\n${response.stderr}\n"
                )
                onComplete(
                    Result.failure(
                        IllegalStateException(
                            "Boot asset export failed for $filename. Command: cat /mnt/nomad/boot/$filename; " +
                                "exit status ${response.exitCode}; expected $expectedBytes bytes " +
                                "with SHA-256 $expectedSha256, received ${response.stdoutBytes.size} bytes " +
                                "with SHA-256 ${bootAssetSha256(response.stdoutBytes)}."
                        )
                    )
                )
                return@executeGuestCommand
            }
            appendCommandProgress(
                "guest-install.log",
                "Stage: export installed $filename\nCommand: cat /mnt/nomad/boot/$filename\n" +
                    "Exit status: ${response.exitCode}\nVerified ${response.stdoutBytes.size} bytes; " +
                    "SHA-256 $expectedSha256.\n"
            )
            onComplete(Result.success(response.stdoutBytes))
        }
    }

    private fun logInstallStage(stage: String, command: String, result: GuestCommandResult) {
        appendCommandProgress(
            "guest-install.log",
            "Stage: $stage\nCommand:\n$command\nExit status: ${result.exitCode}\n" +
                "stdout:\n${result.stdout}\nstderr:\n${result.stderr}\n"
        )
    }

    private fun installStageFailure(
        stage: String,
        command: String,
        result: GuestCommandResult
    ): String =
        "Stage '$stage' failed. Command:\n$command\nExit status: ${result.exitCode}\n" +
            "Output:\n${result.stderr.ifBlank { result.stdout }.take(MAX_COMMAND_ERROR_CHARS)}"

    private fun installTransportFailure(stage: String, command: String, failure: Throwable): String =
        "Stage '$stage' failed before a command result was received. Command:\n$command\n" +
            "Exit status: unavailable\nOutput: ${failure.message ?: failure.javaClass.simpleName}"

    fun isVmActive(): Boolean = synchronized(lock) { starting || process != null }
    fun isConsoleAvailable(): Boolean = synchronized(lock) { consoleInput != null && !stopping }
    fun isGuestCommandActive(): Boolean = synchronized(lock) { commandCapture != null }
    fun isGuestReady(): Boolean =
        synchronized(lock) { bootTracker?.isGuestHealthy() == true && !stopping }

    fun cancelActiveGuestCommand(reason: String): Boolean {
        synchronized(lock) {
            val capture = commandCapture ?: return false
            if (!capture.abort(reason)) return false
            sendConsoleInput("\u0003")
            return true
        }
    }

    private fun notifyCommandStateChanged() {
        mainHandler.post { listeners.forEach { it.onVmCommandStateChanged() } }
    }

    fun sendConsoleInput(text: String) {
        synchronized(lock) {
            val output = consoleInput ?: return
            try {
                output.write(text.toByteArray(StandardCharsets.UTF_8))
                output.flush()
            } catch (failure: Exception) {
                updateState("Console input failed: ${failure.message ?: failure.javaClass.simpleName}")
            }
        }
    }

    fun stopVm() {
        val active = synchronized(lock) {
            bootTracker?.stop()
            commandCapture?.abort("Guest command cancelled because the VM is stopping.")
            if (process == null) {
                if (starting) {
                    stopping = true
                    updateState("VM startup cancellation requested.")
                }
                null
            } else {
                stopping = true
                process
            }
        } ?: return
        diagnostic("Host shutdown requested; pending guest commands cancelled and QMP powerdown sent.")
        updateState("Requesting guest shutdown…")
        sendQmp("""{"execute":"system_powerdown"}""")
        Thread({
            try {
                if (!active.waitFor(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
                    updateState("Guest did not stop after power-button request; stopping QEMU.")
                    active.destroy()
                    if (!active.waitFor(PROCESS_STOP_SECONDS, TimeUnit.SECONDS)) {
                        active.destroyForcibly()
                        active.waitFor(PROCESS_STOP_SECONDS, TimeUnit.SECONDS)
                    }
                }
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                active.destroyForcibly()
            }
        }, "nomad-vm-shutdown").start()
    }

    private fun runVm(emulator: File, files: VmProvisioner.RuntimeFiles) {
        val socketFile = File(cacheDir, "qmp-${AndroidProcess.myPid()}.sock")
        var finalState: String? = null
        var diskLock: GuestDiskLock? = null
        socketFile.delete()
        qmpPath = socketFile
        val command = listOf(
            emulator.absolutePath,
            "-machine", "virt,gic-version=3,its=off,virtualization=off",
            "-cpu", "cortex-a53",
            "-accel", "henge",
            "-smp", "1",
            "-m", "1024",
            "-kernel", files.kernel.absolutePath,
            "-initrd", files.initramfs.absolutePath,
            "-append",
            alpineKernelArguments(files.rootUuid),
            "-drive", "if=none,id=guestdisk,file=${files.disk.absolutePath},format=raw",
            "-device", "virtio-blk-device,drive=guestdisk",
            "-netdev", GuestNetworkConfiguration.STANDARD_NETDEV_ARGUMENT,
            "-device", "virtio-net-device,netdev=net0",
            "-display", "none",
            "-serial", "stdio",
            "-monitor", "none",
            "-qmp", "unix:${socketFile.absolutePath},server=on,wait=off",
            "-no-reboot"
        )
        try {
            val bootMode = when {
                files.rootUuid != null -> "persistent installed Alpine"
                files.bootRecoveryReason != null -> "temporary netboot recovery"
                else -> "temporary netboot"
            }
            val bootReason = files.bootRecoveryReason
                ?: if (files.rootUuid != null) {
                    "Verified installed boot metadata, kernel and initramfs."
                } else {
                    "No validated installed-root boot configuration is available."
                }
            check(logDirectory.isDirectory || logDirectory.mkdirs()) {
                "Unable to create VM log directory."
            }
            serialLog().writeText("")
            emulatorLog().writeText("")
            File(logDirectory, "vm-diagnostics.log").writeText(
                "${BuildIdentification.summary()}\n" +
                    "Boot mode: $bootMode\nBoot selection reasoning: $bootReason\n" +
                    "Persistent boot configuration: root_uuid=${files.rootUuid ?: "<none>"}; " +
                    "kernel=${files.kernel.absolutePath}; initramfs=${files.initramfs.absolutePath}; " +
                    "disk=${files.disk.absolutePath}\n" +
                    "QEMU launch arguments:\n" +
                    command.mapIndexed { index, argument -> "  [$index] $argument" }
                        .joinToString("\n") + "\n"
            )
            File(logDirectory, "build-info.txt").writeText(BuildIdentification.summary() + "\n")
            diagnostic("QEMU launch selected boot mode '$bootMode': $bootReason")
            diagnostic("Readiness transition none -> ${bootTracker?.phase} at ${java.time.Instant.now()}.")
            val version = readEmulatorVersion(emulator)
            if (stopping) {
                finalState = "VM startup cancelled before QEMU launch."
                return
            }
            updateState(
                "$version; Henge acceleration required; ARM64 Alpine guest, " +
                    "1 vCPU, 1024 MiB RAM; raw disk=${files.disk.absolutePath}"
            )
            val builder = ProcessBuilder(command)
            builder.environment()["LD_LIBRARY_PATH"] = applicationInfo.nativeLibraryDir
            builder.environment()["QEMU_AUDIO_DRV"] = "aaudio"
            val network = try {
                GuestNetworkConfiguration.fromAndroidDns(guestDnsServer())
            } catch (failure: Exception) {
                Log.w(TAG, "Unable to read Android DNS servers; using QEMU's default.", failure)
                GuestNetworkConfiguration.fromAndroidDns(null)
            }
            slirpUpstreamDns = network.upstreamDns ?: "QEMU/libslirp default"
            if (network.upstreamDns == null) {
                builder.environment().remove("SLIRP_DNS_SERVER")
            } else {
                builder.environment()["SLIRP_DNS_SERVER"] = network.upstreamDns
            }
            diagnostic(
                "QEMU launch environment: LD_LIBRARY_PATH=${applicationInfo.nativeLibraryDir}; " +
                    "QEMU_AUDIO_DRV=aaudio; SLIRP_DNS_SERVER=${network.upstreamDns ?: "<default>"}."
            )
            diskLock = GuestDiskLock.acquire(files.disk)
            val child = synchronized(lock) {
                if (stopping) {
                    null
                } else {
                    builder.start().also {
                        process = it
                        consoleInput = it.outputStream
                    }
                }
            }
            if (child == null) {
                finalState = "VM startup cancelled before QEMU launch."
                return
            }
            updateState("Emulator started; waiting for guest kernel output.")
            val serialThread = Thread({ pumpOutput(child) }, "nomad-vm-console")
            val errorThread = Thread({ pumpErrors(child) }, "nomad-vm-diagnostics")
            serialThread.start()
            errorThread.start()
            val tracker = bootTracker
            Thread({
                Thread.sleep(BOOT_TIMEOUT_MS)
                synchronized(lock) {
                    if (process === child && !stopping && tracker === bootTracker &&
                        tracker?.phase != VmBootTracker.Phase.READY &&
                        tracker?.phase != VmBootTracker.Phase.FAILED &&
                        tracker?.phase != VmBootTracker.Phase.UNHEALTHY &&
                        tracker?.phase != VmBootTracker.Phase.RECOVERY
                    ) {
                        updateState(
                            "Guest boot timed out at ${tracker?.phase}; QEMU is still running. " +
                                "Export VM logs for details."
                        )
                        diagnostic("Boot deadline expired at phase=${tracker?.phase}; QEMU remains active.")
                    }
                }
            }, "nomad-vm-boot-timeout").apply { isDaemon = true }.start()
            qmpConnected = connectQmp(child, socketFile)
            val exitCode = child.waitFor()
            serialThread.join()
            errorThread.join()
            val guestReady = bootTracker?.phase == VmBootTracker.Phase.READY
            diagnostic(
                "QEMU process exited with status $exitCode; guestReady=$guestReady; " +
                    "hostShutdownRequested=$stopping. A later start creates a fresh tracker and transport."
            )
            bootTracker?.stopped()
            finalState = when {
                stopping -> "VM stopped (QEMU exit $exitCode)."
                exitCode == 0 && guestReady ->
                    "Guest reboot/shutdown exited QEMU cleanly; readiness state was cleared. " +
                        "Start the VM for a fresh QEMU and guest boot."
                exitCode == 0 ->
                    "QEMU exited cleanly before guest readiness; readiness state was cleared. " +
                        "Start the VM for a fresh QEMU and guest boot."
                !guestReady ->
                    "Guest boot failed: QEMU exited before the shell was ready (exit $exitCode)."
                else -> "VM exited without a host shutdown request (QEMU exit $exitCode)."
            }
        } catch (failure: Exception) {
            Log.e(TAG, "Unable to run QEMU-Henge VM", failure)
            finalState = "VM failed: ${failure.message ?: failure.javaClass.simpleName}"
        } finally {
            val runningProcess = synchronized(lock) {
                process?.takeIf { it.isAlive }?.also { it.destroyForcibly() }
            }
            if (runningProcess != null) {
                try {
                    if (!runningProcess.waitFor(PROCESS_STOP_SECONDS, TimeUnit.SECONDS)) {
                        Log.e(TAG, "QEMU did not exit after forced termination.")
                    }
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                    Log.e(TAG, "Interrupted while waiting for QEMU to exit.", failure)
                }
            }
            synchronized(lock) {
                process = null
                starting = false
                consoleInput = null
                commandCapture?.abort("Guest VM stopped while a command was running.")
                commandCapture = null
                try {
                    qmpSocket?.close()
                } catch (failure: Exception) {
                    Log.e(TAG, "Unable to close QMP socket", failure)
                }
                qmpSocket = null
                qmpConnected = false
            }
            try {
                diskLock?.close()
            } catch (failure: Exception) {
                Log.e(TAG, "Unable to release guest disk lock", failure)
            }
            socketFile.delete()
            qmpPath = null
            finalState?.let(::updateState)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun pumpOutput(child: Process) {
        try {
            openLog(serialLog()).use { log ->
              InputStreamReader(child.inputStream, StandardCharsets.UTF_8).use { reader ->
                val buffer = CharArray(2048)
                val serialTextFilter = SerialTextFilter()
                var logWritable = log != null
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    val text = String(buffer, 0, count)
                    val capture = synchronized(lock) { commandCapture }
                    if (logWritable) {
                        try {
                            log?.write(text.toByteArray(StandardCharsets.UTF_8))
                        } catch (failure: Exception) {
                            logWritable = false
                            noteLogFailure("Guest serial log is incomplete", failure)
                        }
                    }
                    val displayText = serialTextFilter.accept(text)
                    if (capture == null) queueConsoleOutput(displayText)
                    else capture.accept(text)
                    synchronized(lock) {
                        val tracker = bootTracker ?: return
                        val previousPhase = tracker.phase
                        val probeWasPending = tracker.isAwaitingProbe()
                        val attempt = tracker.probeAttempts()
                        val observation = tracker.accept(displayText)
                        if (displayText.isNotEmpty() && probeWasPending) {
                            diagnostic(
                                "Readiness probe serial output [attempt $attempt]: " +
                                    displayText.take(MAX_READINESS_LOG_CHARS)
                            )
                        }
                        if (observation.phase != null && observation.phase != previousPhase) {
                            diagnostic(
                                "Readiness transition ${previousPhase} -> ${observation.phase} " +
                                    "at ${System.currentTimeMillis()}."
                            )
                        }
                        when (observation.phase) {
                            VmBootTracker.Phase.KERNEL -> updateState("Guest kernel booting.")
                            VmBootTracker.Phase.USERSPACE -> updateState(
                                "Guest userspace starting; if prompted, sign in on the serial console."
                            )
                            VmBootTracker.Phase.SHELL -> updateState("Guest shell starting; checking interaction.")
                            VmBootTracker.Phase.READY -> updateState(
                                "Guest ready: ${if (tracker.hasPersistentRoot) "persistent ext4 root" else if (tracker.recoveryBoot) "temporary recovery netboot" else "temporary netboot"}; " +
                                    "Alpine PID 1, root userspace and required utilities verified."
                            )
                            VmBootTracker.Phase.UNHEALTHY -> updateState(
                                "Guest health checks failed after 3 attempts; " +
                                    "persistent boot will not fall back to netboot. See console for details."
                            )
                            VmBootTracker.Phase.RECOVERY -> updateState(
                                "Guest is in Alpine recovery/emergency shell; " +
                                    "installation is disabled. Export VM logs."
                            )
                            VmBootTracker.Phase.FAILED -> updateState("Guest boot failed: kernel panic. Export VM logs.")
                            else -> Unit
                        }
                        if (observation.sendProbe && !stopping) {
                            sendReadinessProbe(tracker, tracker.probeCommand)
                        }
                    }
                }
            }
            }
        } catch (failure: Exception) {
            noteLogFailure("Guest serial log is incomplete", failure)
            if (!stopping) updateState("Guest console disconnected: ${failure.message}")
        }
    }

    private fun sendReadinessProbe(tracker: VmBootTracker, command: String) {
        val attempt = tracker.probeAttempts()
        val sent = synchronized(lock) {
            if (stopping || tracker !== bootTracker) {
                false
            } else {
                try {
                    val output = consoleInput
                        ?: error("Guest serial console is not connected.")
                    output.write(command.toByteArray(StandardCharsets.UTF_8))
                    output.flush()
                    true
                } catch (failure: Exception) {
                    diagnostic(
                        "Readiness probe dispatch failed: attempt=$attempt; " +
                            "${failure.message ?: failure.javaClass.simpleName}"
                    )
                    false
                }
            }
        }
        if (!sent) {
            diagnostic("Readiness probe dispatch failed: attempt=$attempt; serial transport unavailable.")
            updateState("Readiness probe $attempt/$MAX_READINESS_PROBES could not reach the guest serial console.")
        } else {
            diagnostic(
                "Readiness probe dispatched: attempt=$attempt; bytes=${command.toByteArray().size}; " +
                    "timeout=${READINESS_PROBE_TIMEOUT_MS}ms."
            )
            updateState("Guest shell detected; health validation probe $attempt/$MAX_READINESS_PROBES running.")
        }
        Thread({
            try {
                Thread.sleep(READINESS_PROBE_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@Thread
            }
            synchronized(lock) {
                if (stopping || process == null || tracker !== bootTracker ||
                    tracker.probeAttempts() != attempt || !tracker.isAwaitingProbe()
                ) return@synchronized
                diagnostic("Readiness probe timed out: attempt=$attempt.")
                val observation = tracker.readinessProbeTimedOut()
                if (observation.phase == VmBootTracker.Phase.UNHEALTHY) {
                    diagnostic("Readiness retries exhausted after $attempt attempts.")
                    updateState("Guest health checks did not complete after $attempt attempts.")
                } else if (observation.sendProbe) {
                    diagnostic("Readiness probe retry scheduled: attempt=${tracker.probeAttempts()}.")
                    sendReadinessProbe(tracker, tracker.probeCommand)
                }
            }
        }, "nomad-readiness-timeout-$attempt").apply { isDaemon = true }.start()
    }

    private fun diagnostic(message: String) {
        val line = "${java.time.Instant.now()} $message\n"
        synchronized(diagnosticsLock) {
            try {
                check(logDirectory.isDirectory || logDirectory.mkdirs()) {
                    "Unable to create VM log directory."
                }
                FileOutputStream(File(logDirectory, "vm-diagnostics.log"), true).use {
                    it.write(line.toByteArray(StandardCharsets.UTF_8))
                }
            } catch (failure: Exception) {
                noteLogFailure("Unable to record VM diagnostics", failure)
            }
        }
    }

    private fun pumpErrors(child: Process) {
        try {
            child.errorStream.use { input ->
                openLog(emulatorLog()).use { output ->
                    val buffer = ByteArray(8192)
                    var writable = output != null
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (writable) {
                            try {
                                output?.write(buffer, 0, count)
                            } catch (failure: Exception) {
                                writable = false
                                noteLogFailure("Emulator log is incomplete", failure)
                            }
                        }

                    }
                }
            }
        } catch (failure: Exception) {
            noteLogFailure("Emulator log is incomplete", failure)
        }
    }

    private fun openLog(file: File): FileOutputStream? = try {
        FileOutputStream(file, true)
    } catch (failure: Exception) {
        noteLogFailure("Unable to open ${file.name}; log is incomplete", failure)
        null
    }

    private fun noteLogFailure(message: String, failure: Exception) {
        logWarning = "$message: ${failure.message ?: failure.javaClass.simpleName}"
        Log.e(TAG, message, failure)
    }

    private fun recordCommandResult(result: GuestCommandResult, fileName: String) {
        try {
            check(logDirectory.isDirectory || logDirectory.mkdirs()) {
                "Unable to create VM log directory."
            }
            File(logDirectory, fileName).writeText(
                "Exit status: ${result.exitCode}\n" +
                    "stdout:\n${result.stdout}\n" +
                    "stderr:\n${result.stderr}\n"
            )
        } catch (failure: Exception) {
            noteLogFailure("Unable to record guest command result", failure)
        }
    }

    private fun beginCommandProgressLog(fileName: String) {
        try {
            check(logDirectory.isDirectory || logDirectory.mkdirs()) {
                "Unable to create VM log directory."
            }
            File(logDirectory, fileName).writeText("Installer stdout/stderr:\n")
        } catch (failure: Exception) {
            noteLogFailure("Unable to initialize guest install log", failure)
        }
    }

    private fun appendCommandProgress(fileName: String, text: String) {
        try {
            check(logDirectory.isDirectory || logDirectory.mkdirs()) {
                "Unable to create VM log directory."
            }
            FileOutputStream(File(logDirectory, fileName), true).use {
                it.write(text.toByteArray(StandardCharsets.UTF_8))
            }
        } catch (failure: Exception) {
            noteLogFailure("Unable to append guest install log", failure)
        }
    }

    private fun queueConsoleOutput(text: String) {
        synchronized(consoleLock) {
            pendingConsole.append(text)
            if (pendingConsole.length > MAX_PENDING_CONSOLE) {
                pendingConsole.delete(0, pendingConsole.length - MAX_PENDING_CONSOLE)
            }
            if (consoleUpdateScheduled) return
            consoleUpdateScheduled = true
        }
        mainHandler.postDelayed({
            val output = synchronized(consoleLock) {
                val value = pendingConsole.toString()
                pendingConsole.setLength(0)
                consoleUpdateScheduled = false
                value
            }
            listeners.forEach { it.onVmOutput(output) }
        }, CONSOLE_UPDATE_INTERVAL_MS)
    }

    private fun readEmulatorVersion(emulator: File): String {
        val versionProcess = ProcessBuilder(emulator.absolutePath, "--version")
            .redirectErrorStream(true)
            .start()
        if (!versionProcess.waitFor(VERSION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            versionProcess.destroyForcibly()
            versionProcess.waitFor(PROCESS_STOP_SECONDS, TimeUnit.SECONDS)
            error("QEMU-Henge version check timed out.")
        }
        val output = versionProcess.inputStream.use { it.readUpTo(MAX_VERSION_OUTPUT_BYTES) }
            .toString(StandardCharsets.UTF_8)
            .trim()
        check(versionProcess.exitValue() == 0 && output.isNotEmpty()) {
            "Packaged QEMU-Henge version check failed: ${output.take(MAX_ERROR_CHARACTERS)}"
        }
        return output.lineSequence().first()
    }

    private fun guestDnsServer(): String? {
        val connectivity = connectivityManager
        val network = connectivity.activeNetwork ?: return null
        return connectivity.getLinkProperties(network)
            ?.dnsServers
            ?.firstOrNull { it is Inet4Address }
            ?.hostAddress
    }

    private fun refreshNetworkDescription(
        network: Network?,
        capabilities: NetworkCapabilities? = network?.let(connectivityManager::getNetworkCapabilities)
    ) {
        if (network == null) {
            androidNetworkDescription = "Android default network unavailable."
            Log.w(TAG, androidNetworkDescription)
            return
        }
        val transports = buildList {
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("Wi-Fi")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("mobile")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("Ethernet")
            if (isEmpty() && capabilities != null) add("other")
        }
        val dns = connectivityManager.getLinkProperties(network)?.dnsServers
            ?.filterIsInstance<Inet4Address>()
            ?.joinToString(",") { it.hostAddress ?: "" }
            .orEmpty()
        androidNetworkDescription = "Android default network=${transports.joinToString("+").ifEmpty { "available" }}; " +
            "DNS=${dns.ifEmpty { "unavailable" }}"
        Log.i(TAG, androidNetworkDescription)
        if (process?.isAlive == true && dns.isNotEmpty() &&
            !dns.split(',').contains(slirpUpstreamDns)
        ) {
            Log.w(TAG, "Android network DNS changed; restart the guest and rerun connectivity diagnostics.")
        }
    }

    private fun java.io.InputStream.readUpTo(limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        while (output.size() < limit) {
            val count = read(buffer, 0, minOf(buffer.size, limit - output.size()))
            if (count < 0) break
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun connectQmp(child: Process, socketFile: File): Boolean {
        repeat(QMP_CONNECT_ATTEMPTS) {
            if (!child.isAlive) return false
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                val reader = BufferedReader(
                    InputStreamReader(socket.inputStream, StandardCharsets.UTF_8)
                )
                val greeting = reader.readLine().orEmpty()
                check(greeting.contains("\"QMP\"")) { "QEMU returned an invalid QMP greeting." }
                socket.outputStream.write("""{"execute":"qmp_capabilities"}""" .toByteArray())
                socket.outputStream.write('\n'.code)
                socket.outputStream.flush()
                reader.readLine()
                val shutdownRequested = synchronized(lock) {
                    qmpSocket = socket
                    stopping
                }
                if (shutdownRequested) sendQmp("""{"execute":"system_powerdown"}""")
                return true
            } catch (_: Exception) {
                try {
                    socket.close()
                } catch (_: Exception) {}
                Thread.sleep(QMP_RETRY_MS)
            }
        }
        if (child.isAlive) Log.w(TAG, "QMP shutdown channel did not connect.")
        return false
    }

    private fun sendQmp(command: String) {
        try {
            synchronized(lock) {
                qmpSocket?.outputStream?.apply {
                    write(command.toByteArray(StandardCharsets.UTF_8))
                    write('\n'.code)
                    flush()
                }
            }
        } catch (failure: Exception) {
            updateState("QMP shutdown request failed: ${failure.message}")
        }
    }

    private fun updateState(value: String) {
        state = value
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification(value))
        }
        mainHandler.post { listeners.forEach { it.onVmState(value) } }
    }

    private fun notification(text: String): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = launchIntent?.let {
            PendingIntent.getActivity(
                this,
                0,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text.take(120))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(process?.isAlive == true)
            .setContentIntent(pendingIntent)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        try {
            connectivityManager.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
            refreshNetworkDescription(connectivityManager.activeNetwork)
        } catch (failure: Exception) {
            androidNetworkDescription =
                "Unable to monitor Android connectivity: ${failure.message ?: failure.javaClass.simpleName}"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Local virtual machine",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        stopping = true
        if (networkCallbackRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback)
            } catch (failure: Exception) {
                Log.w(TAG, "Unable to unregister Android network callback", failure)
            }
            networkCallbackRegistered = false
        }
        synchronized(lock) {
            qmpSocket?.close()
            process?.destroy()
            if (process?.isAlive == true) process?.destroyForcibly()
        }
        qmpPath?.delete()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LocalVmService"
        private const val QEMU_LIBRARY = "libqemu-system-aarch64.so"
        private const val CHANNEL_ID = "nomad-local-vm"
        private const val NOTIFICATION_ID = 8201
        private const val QMP_CONNECT_ATTEMPTS = 100
        private const val QMP_RETRY_MS = 100L
        private const val SHUTDOWN_GRACE_SECONDS = 15L
        private const val PROCESS_STOP_SECONDS = 5L
        private const val VERSION_TIMEOUT_SECONDS = 5L
        private const val MAX_VERSION_OUTPUT_BYTES = 8192
        private const val MAX_ERROR_CHARACTERS = 512
        private const val BOOT_TIMEOUT_MS = 180_000L
        private const val READINESS_PROBE_TIMEOUT_MS = 20_000L
        private const val MAX_READINESS_PROBES = 3
        private const val COMMAND_TIMEOUT_MS = 300_000L
        private const val INSTALL_TIMEOUT_MS = 900_000L
        private const val INSTALL_EXPORT_TIMEOUT_MS = 180_000L
        private const val UPLOAD_ACK_TIMEOUT_MS = 10_000L
        private const val INSTALL_OUTPUT_LIMIT = 4 * 1024 * 1024
        private const val INSTALL_KERNEL_FILE_LIMIT = 16 * 1024 * 1024
        private const val INSTALL_INITRAMFS_FILE_LIMIT = 32 * 1024 * 1024
        private const val MAX_COMMAND_ERROR_CHARS = 2048
        private const val MAX_PENDING_CONSOLE = 64 * 1024
        private const val CONSOLE_UPDATE_INTERVAL_MS = 100L
        private const val MAX_READINESS_LOG_CHARS = 2048

        internal fun alpineKernelArguments(rootUuid: String?): String {
            val base = "console=ttyAMA0,115200 ip=dhcp"
            if (rootUuid == null) {
                return "$base modules=virtio_blk,virtio_net,virtio_mmio " +
                    "modloop=${VmProvisioner.MODLOOP_URL} " +
                    "alpine_repo=${VmProvisioner.ALPINE_REPOSITORY_URL}"
            }
            require(rootUuid.matches(
                Regex("[A-Fa-f0-9]{8}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}-[A-Fa-f0-9]{12}")
            )) { "Installed Alpine root UUID is invalid." }
            return "$base root=UUID=$rootUuid rootfstype=ext4 rootflags=rw rootwait " +
                "modules=virtio_blk,virtio_net,virtio_mmio,ext4"
        }
    }
}
