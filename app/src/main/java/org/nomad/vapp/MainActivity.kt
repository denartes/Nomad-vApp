// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.text.method.ScrollingMovementMethod
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : Activity(), LocalVmListener {
    private lateinit var runner: ProbeRunner
    private lateinit var executor: ExecutorService
    private lateinit var runAllButton: Button
    private lateinit var statusView: TextView
    private lateinit var probeList: LinearLayout
    private lateinit var vmExecutor: ExecutorService
    private lateinit var vmStatusView: TextView
    private lateinit var vmTerminalView: TextView
    private lateinit var vmInputView: EditText
    private lateinit var vmCommandView: EditText
    private lateinit var vmCommandResultView: TextView
    private lateinit var vmProgressView: ProgressBar
    private lateinit var vmStartButton: Button
    private lateinit var vmStopButton: Button
    private lateinit var vmProvisionButton: Button
    private lateinit var vmPersistentInstallButton: Button
    private lateinit var vmSendButton: Button
    private lateinit var vmExecuteCommandButton: Button
    private lateinit var vmGuestDiagnosticsButton: Button
    private var vmService: LocalVmService? = null
    private var vmBound = false
    private var vmFiles: VmProvisioner.RuntimeFiles? = null
    private var pendingVmStart: VmProvisioner.RuntimeFiles? = null
    private var restartAfterPersistentInstall = false
    private var installingPersistentSystem = false
    private val results = linkedMapOf<String, ProbeResult>()
    private val rowViews = mutableMapOf<String, Pair<Button, TextView>>()
    private var running = false
    private val vmServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            vmService = (binder as LocalVmService.LocalVmBinder).service()
            vmService?.subscribe(this@MainActivity)
            vmBound = true
            updateVmControls()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            vmService?.unsubscribe(this@MainActivity)
            vmService = null
            vmBound = false
            onVmState("VM service disconnected.")
            updateVmControls()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        runner = ProbeRunner(applicationContext)
        executor = Executors.newSingleThreadExecutor()
        vmExecutor = Executors.newSingleThreadExecutor()
        runAllButton = findViewById(R.id.run_all)
        statusView = findViewById(R.id.run_status)
        probeList = findViewById(R.id.probe_list)
        vmStatusView = findViewById(R.id.vm_status)
        findViewById<TextView>(R.id.build_info).text = BuildIdentification.summary()
        vmTerminalView = findViewById(R.id.vm_terminal)
        vmTerminalView.movementMethod = ScrollingMovementMethod()
        vmInputView = findViewById(R.id.vm_input)
        vmCommandView = findViewById(R.id.vm_command)
        vmCommandResultView = findViewById(R.id.vm_command_result)
        vmProgressView = findViewById(R.id.vm_progress)
        vmStartButton = findViewById(R.id.vm_start)
        vmStopButton = findViewById(R.id.vm_stop)
        vmProvisionButton = findViewById(R.id.vm_provision)
        vmPersistentInstallButton = findViewById(R.id.vm_install_persistent)
        vmSendButton = findViewById(R.id.vm_send)
        vmExecuteCommandButton = findViewById(R.id.vm_execute_command)
        vmGuestDiagnosticsButton = findViewById(R.id.vm_guest_diagnostics)

        ProbeCatalog.all.forEach(::addProbeRow)
        runAllButton.setOnClickListener {
            executeProbes(ProbeCatalog.all)
        }
        findViewById<Button>(R.id.copy_diagnostics).setOnClickListener {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Nomad vApp diagnostics", allDiagnostics()))
            Toast.makeText(this, "Diagnostics copied", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.share_diagnostics).setOnClickListener {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Nomad vApp feasibility diagnostics")
                putExtra(Intent.EXTRA_TEXT, allDiagnostics())
            }
            startActivity(Intent.createChooser(intent, "Share diagnostics"))
        }
        findViewById<Button>(R.id.clear_diagnostics).setOnClickListener {
            results.clear()
            updateRows()
            statusView.setText(R.string.probe_disclaimer)
        }
        vmProvisionButton.setOnClickListener { provisionGuest() }
        vmStartButton.setOnClickListener { provisionAndStartGuest() }
        vmStopButton.setOnClickListener {
            if (installingPersistentSystem) confirmCancelPersistentInstall()
            else vmService?.stopVm()
        }
        vmSendButton.setOnClickListener {
            val input = vmInputView.text?.toString().orEmpty()
            vmService?.sendConsoleInput("$input\n")
            vmInputView.text?.clear()
        }
        vmExecuteCommandButton.setOnClickListener {
            val command = vmCommandView.text?.toString().orEmpty()
            executeGuestCommand(command)
        }
        vmGuestDiagnosticsButton.setOnClickListener {
            executeGuestCommand(AlpineInstallCommands.networkDiagnostics)
        }
        vmPersistentInstallButton.setOnClickListener { confirmPersistentInstall() }
        findViewById<Button>(R.id.vm_export_logs).setOnClickListener {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/zip"
                putExtra(Intent.EXTRA_TITLE, "nomad-vm-logs.zip")
            }
            startActivityForResult(intent, REQUEST_VM_LOGS)
        }
        bindService(
            Intent(this, LocalVmService::class.java),
            vmServiceConnection,
            Context.BIND_AUTO_CREATE
        )
        updateRows()
        updateVmControls()
    }

    private fun provisionGuest(startAfter: Boolean = false) {
        if (vmProgressView.visibility == android.view.View.VISIBLE) return
        vmProgressView.visibility = android.view.View.VISIBLE
        vmProgressView.isIndeterminate = true
        vmProvisionButton.isEnabled = false
        vmStartButton.isEnabled = false
        vmExecutor.execute {
            try {
                val files = VmProvisioner(applicationContext).provision { progress ->
                    runOnUiThread {
                        vmStatusView.text = "Provisioning ${progress.component}: " +
                            "${progress.downloaded / MEBIBYTE} / ${progress.total / MEBIBYTE} MiB"
                    }
                }
                vmFiles = files
                runOnUiThread {
                    vmProgressView.visibility = android.view.View.GONE
                    vmStatusView.text = (if (files.rootUuid == null && files.bootRecoveryReason != null) {
                        "Temporary Alpine netboot recovery runtime verified. Guest disk: "
                    } else if (files.rootUuid == null) {
                        "Temporary Alpine netboot runtime verified. Guest disk: "
                    } else {
                        "Persistent Alpine root verified. Guest disk: "
                    }) +
                        "${files.disk.length() / MEBIBYTE} MiB; " +
                        "${files.disk.parentFile?.usableSpace?.div(MEBIBYTE) ?: "unknown"} " +
                        "MiB available on device." +
                        (files.bootRecoveryReason?.let { "\n$it" } ?: "")
                    vmProvisionButton.isEnabled = true
                    updateVmControls()
                    if (startAfter) startGuest(files)
                }
            } catch (failure: Exception) {
                runOnUiThread {
                    vmProgressView.visibility = android.view.View.GONE
                    vmStatusView.text = "Provisioning failed: " +
                        "${failure.message ?: failure.javaClass.simpleName}. Retry to resume."
                    vmProvisionButton.isEnabled = true
                    updateVmControls()
                }
            }
        }
    }

    private fun provisionAndStartGuest() {
        val files = vmFiles
        if (files == null) {
            provisionGuest(startAfter = true)
        } else {
            startGuest(files)
        }
    }

    private fun startGuest(files: VmProvisioner.RuntimeFiles) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingVmStart = files
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_POST_NOTIFICATIONS
            )
            return
        }
        launchGuest(files)
    }

    private fun launchGuest(files: VmProvisioner.RuntimeFiles) {
        val service = vmService
        if (!vmBound || service == null) {
            vmStatusView.text = "VM service is not connected yet."
            return
        }
        try {
            startForegroundService(Intent(this, LocalVmService::class.java))
            service.startVm(files)
            vmTerminalView.text = "Starting local ARM64 Linux VM with QEMU-Henge…\n"
            vmInputView.isEnabled = true
            updateVmControls()
        } catch (failure: Exception) {
            vmStatusView.text = "VM start failed: ${failure.message ?: failure.javaClass.simpleName}"
        }
    }

    private fun executeGuestCommand(command: String) {
        val service = vmService
        if (service == null) {
            vmCommandResultView.text = "Guest command failed: VM service is unavailable."
            return
        }
        vmCommandResultView.text = "Running guest command…"
        service.executeGuestCommand(command) { result ->
            runOnUiThread {
                vmCommandResultView.text = result.fold(
                    onSuccess = {
                        "Android network: ${vmService?.networkStatus() ?: "unknown"}\n" +
                            "Exit status: ${it.exitCode}\n" +
                            "stdout:\n${it.stdout.ifEmpty { "<empty>" }}\n" +
                            "stderr:\n${it.stderr.ifEmpty { "<empty>" }}"
                    },
                    onFailure = {
                        "Guest command failed: ${it.message ?: it.javaClass.simpleName}"
                    }
                )
                updateVmControls()
            }
        }
        updateVmControls()
    }

    private fun confirmPersistentInstall() {
        val files = vmFiles
        val service = vmService
        if (files == null || service == null || !service.isGuestReady() ||
            files.rootUuid != null || installingPersistentSystem
        ) {
            vmStatusView.text = "Start the netboot guest and wait for readiness before installation."
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Recover or install Alpine?")
            .setMessage(
                "Nomad first checks the existing disk for an installed Alpine system and recovers " +
                    "its boot files without changing guest data. Only if no installed Alpine root " +
                    "is found will it run Alpine's sys installer, which erases /dev/vda. Packages, " +
                    "configuration and user files then live on the persistent root filesystem."
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Recover / install") { _, _ ->
                installingPersistentSystem = true
                updateVmControls()
                vmStatusView.text = "Installing Alpine system; this can take several minutes…"
                vmCommandResultView.text = ""
                service.installPersistentAlpine(
                    files,
                    onProgress = { line ->
                        runOnUiThread { appendInstallProgress(line) }
                    }
                ) { result ->
                    runOnUiThread {
                        installingPersistentSystem = false
                        result.fold(
                            onSuccess = {
                                restartAfterPersistentInstall = true
                                vmStatusView.text =
                                    "Persistent Alpine boot assets verified. Restarting into the persistent root…"
                                appendInstallText("Verified persistent boot assets; restarting guest.\n")
                                vmService?.stopVm()
                            },
                            onFailure = {
                                vmStatusView.text =
                                    "Persistent installation failed; the guest disk may be " +
                                        "incomplete and was not replaced. " +
                                        "${it.message ?: it.javaClass.simpleName}"
                                appendInstallText(
                                    "\nInstallation failed: ${it.message ?: it.javaClass.simpleName}\n"
                                )
                            }
                        )
                        updateVmControls()
                    }
                }
            }
            .show()
    }

    @Deprecated("Uses the platform permission callback for Android 13 notification access.")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_POST_NOTIFICATIONS) return
        val files = pendingVmStart ?: return
        pendingVmStart = null
        if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            vmStatusView.text =
                "Notifications denied; the VM will run without notification updates."
        }
        launchGuest(files)
    }

    private fun updateVmControls() {
        val runningVm = vmService?.isVmActive() == true
        val controlsEnabled = !installingPersistentSystem && vmService?.isGuestCommandActive() != true
        vmProvisionButton.isEnabled = controlsEnabled && vmBound &&
            vmProgressView.visibility != android.view.View.VISIBLE
        vmStartButton.isEnabled = controlsEnabled && vmBound && !runningVm &&
            vmProgressView.visibility != android.view.View.VISIBLE
        vmStopButton.isEnabled = vmBound && runningVm
        vmPersistentInstallButton.isEnabled = vmService?.isGuestReady() == true &&
            vmFiles?.rootUuid == null && controlsEnabled
        vmInputView.isEnabled = controlsEnabled && vmService?.isConsoleAvailable() == true
        vmSendButton.isEnabled = controlsEnabled && vmService?.isConsoleAvailable() == true
        vmCommandView.isEnabled = controlsEnabled && vmService?.isGuestReady() == true
        vmExecuteCommandButton.isEnabled = controlsEnabled && vmService?.isGuestReady() == true
        vmGuestDiagnosticsButton.isEnabled = controlsEnabled && vmService?.isGuestReady() == true
    }

    private fun appendInstallProgress(line: String) {
        appendInstallText(line)
        vmStatusView.text = "Installing persistent Alpine: ${line.trim().takeLast(160)}"
    }

    private fun appendInstallText(text: String) {
        val previous = vmCommandResultView.text.toString()
        val combined = previous + text
        vmCommandResultView.text = if (combined.length > MAX_INSTALL_OUTPUT_CHARS) {
            combined.takeLast(MAX_INSTALL_OUTPUT_CHARS)
        } else {
            combined
        }
    }

    private fun confirmCancelPersistentInstall() {
        AlertDialog.Builder(this)
            .setTitle("Cancel Alpine installation?")
            .setMessage(
                "Stopping QEMU may leave the explicitly selected guest disk partially installed. " +
                    "Nomad will not replace or reformat it automatically. You can boot the netboot " +
                    "environment again to inspect or deliberately reinstall."
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Stop VM") { _, _ ->
                vmService?.cancelActiveGuestCommand("Persistent installation cancelled by user.")
                vmService?.stopVm()
            }
            .show()
    }

    override fun onVmState(state: String) {
        vmStatusView.text = state
        vmInputView.isEnabled = vmService?.isConsoleAvailable() == true
        updateVmControls()
        if (restartAfterPersistentInstall && state.startsWith("VM stopped")) {
            restartAfterPersistentInstall = false
            provisionGuest(startAfter = true)
        }
    }

    override fun onVmCommandStateChanged() {
        updateVmControls()
    }

    @Deprecated("Uses the platform document picker callback.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_VM_LOGS || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val status = "${BuildIdentification.summary()}\n\n" +
            "${vmStatusView.text}\n" +
            "Android network: ${vmService?.networkStatus() ?: "unknown"}\n" +
            "QMP: ${vmService?.qmpStatus() ?: "unknown"}\n" +
            "${vmService?.logStatus() ?: "Log capture status unavailable."}\n"
        val directory = File(filesDir, "vm/logs")
        vmExecutor.execute {
            try {
                val destination = checkNotNull(contentResolver.openOutputStream(uri, "wt")) {
                    "Unable to open selected document."
                }
                ZipOutputStream(destination).use { zip ->
                    zip.putNextEntry(ZipEntry("status.txt"))
                    zip.write(status.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    for (name in listOf(
                        "build-info.txt",
                        "vm-diagnostics.log",
                        "guest-serial.log",
                        "emulator.log",
                        "guest-command.log",
                        "guest-install.log"
                    )) {
                        val file = File(directory, name)
                        if (!file.isFile) continue
                        zip.putNextEntry(ZipEntry(name))
                        file.inputStream().use { input ->
                            var remaining = file.length()
                            val buffer = ByteArray(16 * 1024)
                            while (remaining > 0) {
                                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (count < 0) break
                                zip.write(buffer, 0, count)
                                remaining -= count
                            }
                        }
                        zip.closeEntry()
                    }
                }
                runOnUiThread { Toast.makeText(this, "VM logs exported", Toast.LENGTH_SHORT).show() }
            } catch (failure: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "VM log export failed: ${failure.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onVmOutput(text: String) {
        val current = vmTerminalView.text.toString()
        val combined = current + text
        vmTerminalView.text = if (combined.length > MAX_TERMINAL_CHARACTERS) {
            combined.takeLast(MAX_TERMINAL_CHARACTERS)
        } else {
            combined
        }
        val scroll = findViewById<ScrollView>(R.id.vm_terminal_scroll)
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun addProbeRow(spec: ProbeSpec) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(8))
        }
        val title = TextView(this).apply {
            text = "${spec.title} — ${spec.mechanism}"
            textSize = 16f
        }
        val button = Button(this).apply {
            text = "Run test"
            setOnClickListener { executeProbes(listOf(spec)) }
        }
        val details = TextView(this).apply {
            setTextIsSelectable(true)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        row.addView(title)
        row.addView(button)
        row.addView(details)
        probeList.addView(row)
        rowViews[spec.id] = button to details
    }

    private fun executeProbes(specs: List<ProbeSpec>) {
        if (running) return
        running = true
        setControlsEnabled(false)
        statusView.text = "Running ${specs.size} test(s)…"
        executor.execute {
            for (spec in specs) {
                runOnUiThread {
                    results[spec.id] = ProbeResult(spec, ProbeState.RUNNING, "Probe in progress…\n", 0)
                    updateRows()
                    statusView.text = "Running: ${spec.title}"
                }
                val result = runner.run(spec)
                runOnUiThread {
                    results[spec.id] = result
                    updateRows()
                    statusView.text = "${spec.title}: ${result.state.label} (${result.durationMs}ms)"
                }
            }
            runOnUiThread {
                running = false
                setControlsEnabled(true)
                statusView.text = "Finished ${specs.size} test(s). Device results are evidence, not assumptions."
            }
        }
    }

    private fun updateRows() {
        ProbeCatalog.all.forEach { spec ->
            val (button, details) = rowViews[spec.id] ?: return@forEach
            val result = results[spec.id]
            button.text = if (result == null) "Run test" else "Run again — ${result.state.label}"
            details.text = result?.diagnostics() ?: buildString {
                appendLine("Test identifier: ${spec.id}")
                appendLine("Execution mechanism: ${spec.mechanism}")
                appendLine("State: ${ProbeState.NOT_TESTED.label}")
                appendLine("Execution duration: not run")
            }
        }
    }

    private fun setControlsEnabled(enabled: Boolean) {
        runAllButton.isEnabled = enabled
        rowViews.values.forEach { (button, _) -> button.isEnabled = enabled }
        findViewById<Button>(R.id.copy_diagnostics).isEnabled = enabled
        findViewById<Button>(R.id.share_diagnostics).isEnabled = enabled
        findViewById<Button>(R.id.clear_diagnostics).isEnabled = enabled
    }

    private fun allDiagnostics(): String = buildString {
        appendLine("Nomad vApp diagnostics")
        appendLine(BuildIdentification.summary())
        appendLine("App version=${packageManager.getPackageInfo(packageName, 0).versionName}")
        appendLine()
        appendLine("VM execution status: ${vmStatusView.text}")
        appendLine("Android network: ${vmService?.networkStatus() ?: "unknown"}")
        appendLine(
            "VM configuration: QEMU-Henge system emulation; Henge acceleration required; " +
                "ARM64 Alpine guest; 1 vCPU; 1024 MiB RAM; serial console"
        )
        val disk = vmFiles?.disk
        appendLine(
            "Provisioned guest disk: ${disk?.absolutePath ?: "<not provisioned>"}; " +
                "capacity=${disk?.length()?.div(MEBIBYTE) ?: "unknown"} MiB; " +
                "available=${disk?.parentFile?.usableSpace?.div(MEBIBYTE) ?: "unknown"} MiB"
        )
        appendLine("Persistent root UUID: ${vmFiles?.rootUuid ?: "<not installed>"}")
        appendLine("VM execution log:")
        appendLine(vmTerminalView.text)
        appendLine("Guest command result:")
        appendLine(vmCommandResultView.text)
        ProbeCatalog.all.forEach { spec ->
            val result = results[spec.id]
            appendLine()
            appendLine(
                result?.diagnostics() ?: buildString {
                    appendLine("Test identifier: ${spec.id}")
                    appendLine("Execution mechanism: ${spec.mechanism}")
                    appendLine("State: ${ProbeState.NOT_TESTED.label}")
                    appendLine("Execution duration: not run")
                }
            )
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        executor.shutdownNow()
        vmExecutor.shutdownNow()
        if (vmBound) {
            vmService?.unsubscribe(this)
            unbindService(vmServiceConnection)
            vmBound = false
        }
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_POST_NOTIFICATIONS = 8202
        private const val REQUEST_VM_LOGS = 8203
        private const val MEBIBYTE = 1024L * 1024
        private const val MAX_TERMINAL_CHARACTERS = 64 * 1024
        private const val MAX_INSTALL_OUTPUT_CHARS = 16 * 1024
    }
}
