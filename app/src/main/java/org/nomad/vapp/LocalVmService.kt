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
import java.nio.charset.StandardCharsets
import java.net.Inet4Address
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
    private var process: java.lang.Process? = null
    private var consoleInput: OutputStream? = null
    private var qmpSocket: LocalSocket? = null
    private var qmpPath: File? = null
    private var qmpConnected = false
    private var starting = false
    @Volatile private var stopping = false
    @Volatile private var state = "Stopped"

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
        socketFile.delete()
        qmpPath = socketFile
        val command = listOf(
            emulator.absolutePath,
            "-machine", "virt,gic-version=3,acpi=on",
            "-cpu", "cortex-a72",
            "-accel", "henge",
            "-smp", "2",
            "-m", "1024",
            "-kernel", files.kernel.absolutePath,
            "-initrd", files.initramfs.absolutePath,
            "-append",
            "console=ttyAMA0,115200 modules=virtio_blk,virtio_net,virtio_mmio ip=dhcp " +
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
                updateState("VM startup cancelled before QEMU launch.")
                return
            }
            updateState(
                "$version; Henge acceleration required; ARM64 Alpine guest, " +
                    "2 vCPUs, 1024 MiB RAM; raw disk=${files.disk.absolutePath}"
            )
            val builder = ProcessBuilder(command)
                .redirectErrorStream(true)
            builder.environment()["LD_LIBRARY_PATH"] = applicationInfo.nativeLibraryDir
            builder.environment()["QEMU_AUDIO_DRV"] = "aaudio"
            guestDnsServer()?.let { builder.environment()["SLIRP_DNS_SERVER"] = it }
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
                updateState("VM startup cancelled before QEMU launch.")
                return
            }
            updateState("QEMU-Henge child process started; waiting for guest console.")
            Thread({ pumpOutput(child) }, "nomad-vm-console").start()
            qmpConnected = connectQmp(child, socketFile)
            if (!stopping) {
                updateState(
                    "VM running; serial console connected; QMP " +
                        if (qmpConnected) "connected." else "unavailable."
                )
            }
            val exitCode = child.waitFor()
            updateState(
                if (stopping) "VM stopped (QEMU exit $exitCode)."
                else "VM exited unexpectedly (QEMU exit $exitCode)."
            )
        } catch (failure: Exception) {
            Log.e(TAG, "Unable to run QEMU-Henge VM", failure)
            updateState("VM failed: ${failure.message ?: failure.javaClass.simpleName}")
        } finally {
            synchronized(lock) {
                process?.takeIf { it.isAlive }?.destroyForcibly()
                process = null
                starting = false
                consoleInput = null
                qmpSocket?.close()
                qmpSocket = null
                qmpConnected = false
            }
            socketFile.delete()
            qmpPath = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun pumpOutput(child: Process) {
        try {
            InputStreamReader(child.inputStream, StandardCharsets.UTF_8).use { reader ->
                val buffer = CharArray(2048)
                val bootMarkers = StringBuilder()
                var lastBootStage = ""
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    val text = String(buffer, 0, count)
                    mainHandler.post { listeners.forEach { it.onVmOutput(text) } }
                    bootMarkers.append(text)
                    if (bootMarkers.length > BOOT_MARKER_BUFFER) {
                        bootMarkers.delete(0, bootMarkers.length - BOOT_MARKER_BUFFER)
                    }
                    val output = bootMarkers.toString()
                    val (stage, message) = when {
                        output.contains("Welcome to Alpine Linux") || output.contains("login:") ->
                            "alpine" to "VM running: Alpine Linux ARM64 userspace is starting."
                        output.contains("Run /init as init process") ->
                            "init" to "VM running: Linux kernel started ARM64 userspace."
                        output.contains("Linux version ") ->
                            "kernel" to "VM running: Linux kernel output received."
                        else -> "" to ""
                    }
                    if (stage.isNotEmpty() && stage != lastBootStage) {
                        lastBootStage = stage
                        updateState(message)
                    }
                }
            }
        } catch (failure: Exception) {
            if (!stopping) updateState("Guest console disconnected: ${failure.message}")
        }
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
                socket.connect(LocalSocketAddress(socketFile.absolutePath))
                val reader = BufferedReader(
                    InputStreamReader(socket.inputStream, StandardCharsets.UTF_8)
                )
                val greeting = reader.readLine().orEmpty()
                check(greeting.contains("\"QMP\"")) { "QEMU returned an invalid QMP greeting." }
                socket.outputStream.write("""{"execute":"qmp_capabilities"}""" .toByteArray())
                socket.outputStream.write('\n'.code)
                socket.outputStream.flush()
                reader.readLine()
                qmpSocket = socket
                return true
            } catch (_: Exception) {
                try {
                    socket.close()
                } catch (_: Exception) {}
                Thread.sleep(QMP_RETRY_MS)
            }
        }
        if (child.isAlive) updateState("Guest console is available; QMP shutdown channel did not connect.")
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
        private const val BOOT_MARKER_BUFFER = 4096
    }
}
