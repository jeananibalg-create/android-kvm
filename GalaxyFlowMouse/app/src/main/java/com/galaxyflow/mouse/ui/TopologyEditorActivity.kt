package com.galaxyflow.mouse.ui

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.galaxyflow.mouse.core.TopologyRouter

class TopologyEditorActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val router = TopologyRouter()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }
        val title = TextView(this).apply {
            text = "Ordem de Telas (S25+ → S23 Ultra → Z Fold 4 → DeX)"
            textSize = 18f
        }
        layout.addView(title)
        router.screens().forEach { profile ->
            layout.addView(TextView(this).apply {
                text = "• ${profile.label} — ${profile.widthPx}×${profile.heightPx} @ ${profile.refreshHz} Hz"
                setPadding(0, 16, 0, 8)
            })
        }
        setContentView(layout)
    }
}
