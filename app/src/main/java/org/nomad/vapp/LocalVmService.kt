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
    private val pendingConsole = StringBuilder()
    private var consoleUpdateScheduled = false
    private var process: java.lang.Process? = null
    private var consoleInput: OutputStream? = null
    private var qmpSocket: LocalSocket? = null
    private var qmpPath: File? = null
    @Volatile private var qmpConnected = false
    private var starting = false
    @Volatile private var stopping = false
    @Volatile private var state = "Stopped"
    @Volatile private var logWarning: String? = null
    @Volatile private var bootTracker: VmBootTracker? = null
    private val logDirectory get() = File(filesDir, "vm/logs")

    fun serialLog(): File = File(logDirectory, "guest-serial.log")
    fun emulatorLog(): File = File(logDirectory, "emulator.log")
    fun logStatus(): String = logWarning ?: "VM log capture active or complete."
    fun qmpStatus(): String = if (qmpConnected) "connected" else "not connected"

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
            bootTracker = VmBootTracker(UUID.randomUUID().toString().replace("-", ""))
            updateState("Starting QEMU-Henge Linux VM…")
            try {
                Thread({ runVm(emulator, files) }, "nomad-qemu-vm").start()
            } catch (failure: Exception) {
                starting = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                throw failure
            }
        }
    }

    fun isVmActive(): Boolean = synchronized(lock) { starting || process != null }
    fun isConsoleAvailable(): Boolean = synchronized(lock) { consoleInput != null && !stopping }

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
            "$ALPINE_KERNEL_ARGUMENTS " +
                "alpine_repo=https://dl-cdn.alpinelinux.org/alpine/v3.22/main",
            "-drive", "if=none,id=guestdisk,file=${files.disk.absolutePath},format=raw",
            "-device", "virtio-blk-device,drive=guestdisk",
            "-drive",
            "if=none,id=modloop,file=${files.modloop.absolutePath},format=raw,readonly=on",
            "-device", "virtio-blk-device,drive=modloop",
            "-netdev", "user,id=net0",
            "-device", "virtio-net-device,netdev=net0",
            "-display", "none",
            "-serial", "stdio",
            "-monitor", "none",
            "-qmp", "unix:${socketFile.absolutePath},server=on,wait=off",
            "-no-reboot"
        )
        try {
            val version = readEmulatorVersion(emulator)
            if (stopping) {
                finalState = "VM startup cancelled before QEMU launch."
                return
            }
            updateState(
                "$version; Henge acceleration required; ARM64 Alpine guest, " +
                    "1 vCPU, 1024 MiB RAM; raw disk=${files.disk.absolutePath}"
            )
            check(logDirectory.isDirectory || logDirectory.mkdirs()) {
                "Unable to create VM log directory."
            }
            serialLog().writeText("")
            emulatorLog().writeText("")
            val builder = ProcessBuilder(command)
            builder.environment()["LD_LIBRARY_PATH"] = applicationInfo.nativeLibraryDir
            builder.environment()["QEMU_AUDIO_DRV"] = "aaudio"
            guestDnsServer()?.let { builder.environment()["SLIRP_DNS_SERVER"] = it }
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
                        tracker?.phase != VmBootTracker.Phase.FAILED
                    ) {
                        updateState(
                            "Guest boot timed out at ${tracker?.phase}; QEMU is still running. " +
                                "Export VM logs for details."
                        )
                    }
                }
            }, "nomad-vm-boot-timeout").apply { isDaemon = true }.start()
            qmpConnected = connectQmp(child, socketFile)
            val exitCode = child.waitFor()
            serialThread.join()
            errorThread.join()
            val guestReady = bootTracker?.phase == VmBootTracker.Phase.READY
            bootTracker?.stopped()
            finalState = if (stopping) "VM stopped (QEMU exit $exitCode)."
            else if (!guestReady) "Guest boot failed: QEMU exited before the shell was ready (exit $exitCode)."
            else "VM exited without a host shutdown request (QEMU exit $exitCode)."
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
                var logWritable = log != null
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    val text = String(buffer, 0, count)
                    if (logWritable) {
                        try {
                            log?.write(text.toByteArray(StandardCharsets.UTF_8))
                        } catch (failure: Exception) {
                            logWritable = false
                            noteLogFailure("Guest serial log is incomplete", failure)
                        }
                    }
                    queueConsoleOutput(text)
                    synchronized(lock) {
                        val tracker = bootTracker ?: return
                        val observation = tracker.accept(text)
                        when (observation.phase) {
                            VmBootTracker.Phase.KERNEL -> updateState("Guest kernel booting.")
                            VmBootTracker.Phase.USERSPACE -> updateState(
                                "Guest userspace starting; if prompted, sign in on the serial console."
                            )
                            VmBootTracker.Phase.SHELL -> updateState("Guest shell starting; checking interaction.")
                            VmBootTracker.Phase.READY -> updateState("Guest ready: serial shell handshake succeeded.")
                            VmBootTracker.Phase.FAILED -> updateState("Guest boot failed: kernel panic. Export VM logs.")
                            else -> Unit
                        }
                        if (observation.sendProbe && !stopping) sendConsoleInput(tracker.probeCommand)
                    }
                }
              }
            }
        } catch (failure: Exception) {
            noteLogFailure("Guest serial log is incomplete", failure)
            if (!stopping) updateState("Guest console disconnected: ${failure.message}")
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
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val network = connectivity.activeNetwork ?: return null
        return connectivity.getLinkProperties(network)
            ?.dnsServers
            ?.firstOrNull { it is Inet4Address }
            ?.hostAddress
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
        private const val MAX_PENDING_CONSOLE = 64 * 1024
        private const val CONSOLE_UPDATE_INTERVAL_MS = 100L
        internal const val ALPINE_KERNEL_ARGUMENTS =
            "console=ttyAMA0,115200 modules=virtio_blk,virtio_net,virtio_mmio " +
                "ip=dhcp modloop=/dev/vdb"
    }
}
