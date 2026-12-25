package org.nomad.vapp

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var runner: ProbeRunner
    private lateinit var executor: ExecutorService
    private lateinit var runAllButton: Button
    private lateinit var statusView: TextView
    private lateinit var probeList: LinearLayout
    private val results = linkedMapOf<String, ProbeResult>()
    private val rowViews = mutableMapOf<String, Pair<Button, TextView>>()
    private var running = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        runner = ProbeRunner(applicationContext)
        executor = Executors.newSingleThreadExecutor()
        runAllButton = findViewById(R.id.run_all)
        statusView = findViewById(R.id.run_status)
        probeList = findViewById(R.id.probe_list)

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
        updateRows()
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
                val result = runner.run(spec) { progress ->
                    runOnUiThread { statusView.text = "${spec.title}: $progress" }
                }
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
        appendLine("Nomad vApp native Linux feasibility diagnostics")
        appendLine("App version=${packageManager.getPackageInfo(packageName, 0).versionName}")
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
        super.onDestroy()
    }
}
