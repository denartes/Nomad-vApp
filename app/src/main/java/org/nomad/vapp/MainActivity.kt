package org.nomad.vapp

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val diagnostics = findViewById<TextView>(R.id.diagnostics)
        findViewById<Button>(R.id.diagnostics_toggle).setOnClickListener {
            val expanded = diagnostics.visibility == View.VISIBLE
            diagnostics.visibility = if (expanded) View.GONE else View.VISIBLE
            (it as Button).setText(
                if (expanded) R.string.show_diagnostics else R.string.hide_diagnostics
            )
        }
    }
}
