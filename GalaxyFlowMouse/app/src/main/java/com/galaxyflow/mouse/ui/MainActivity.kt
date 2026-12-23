package com.galaxyflow.mouse.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.galaxyflow.mouse.R
import com.galaxyflow.mouse.core.TopologyRouter
import com.galaxyflow.mouse.power.ScreenPowerGuard

class MainActivity : AppCompatActivity() {
    private val router = TopologyRouter()
    private val powerGuard = ScreenPowerGuard()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }

        val title = TextView(this).apply {
            text = "GalaxyFlow Mouse"
            textSize = 24f
            setTextColor(getColor(R.color.gf_text))
        }

        val status = TextView(this).apply {
            text = "Tela ativa: ${router.current().label}\nOne UI 120 Hz · UDP 28B · DeX Ready"
            textSize = 14f
            setPadding(0, 16, 0, 32)
            setTextColor(getColor(R.color.gf_muted))
        }

        val btnNext = Button(this).apply {
            text = "Avançar borda (Próxima tela)"
            setOnClickListener {
                val p = router.moveRight()
                if (p.id != "s25") powerGuard.onEnterSecondary()
                status.text = "Tela ativa: ${p.label}\nPrincipal em espera: ${powerGuard.isPrimarySleeping}"
            }
        }

        val btnPrev = Button(this).apply {
            text = "Voltar borda (Tela anterior)"
            setOnClickListener {
                val p = router.moveLeft()
                if (p.id == "s25") powerGuard.onEdgeReturnToPrimary()
                status.text = "Tela ativa: ${p.label}\nAcordares principal: ${powerGuard.wakeCount}"
            }
        }

        val btnEditor = Button(this).apply {
            text = "Editor de Topologia"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, TopologyEditorActivity::class.java))
            }
        }

        root.addView(title)
        root.addView(status)
        root.addView(btnNext)
        root.addView(btnPrev)
        root.addView(btnEditor)
        setContentView(root)
    }
}
