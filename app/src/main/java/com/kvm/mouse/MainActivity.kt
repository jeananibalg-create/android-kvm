package com.kvm.mouse

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private val shizukuReqCode = 1001
    private lateinit var txtStatus: TextView

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == shizukuReqCode) {
            updateShizukuStatus(grantResult == PackageManager.PERMISSION_GRANTED)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        txtStatus = findViewById(R.id.txtStatus)
        val btnShizuku = findViewById<Button>(R.id.btnShizuku)
        val rbMaster = findViewById<RadioButton>(R.id.rbMaster)
        val spEdge = findViewById<Spinner>(R.id.spEdge)
        val etTargetIp = findViewById<EditText>(R.id.etTargetIp)
        val btnToggle = findViewById<Button>(R.id.btnToggleService)

        val edges = arrayOf("DIREITA", "ESQUERDA", "EM CIMA", "EMBAIXO")
        spEdge.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, edges)

        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        checkShizuku()

        btnShizuku.setOnClickListener {
            try {
                if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    Shizuku.requestPermission(shizukuReqCode)
                } else {
                    updateShizukuStatus(true)
                }
            } catch (e: Exception) {
                txtStatus.text = "Status: Shizuku não está em execução"
            }
        }

        btnToggle.setOnClickListener {
            if (!KvmState.isRunning) {
                KvmState.isMaster = rbMaster.isChecked
                KvmState.activeEdge = spEdge.selectedItem.toString()
                KvmState.targetIp = etTargetIp.text.toString().trim()
                val intent = Intent(this, KvmService::class.java)
                startForegroundService(intent)
                btnToggle.text = "Parar KVM Service"
                txtStatus.text = "Status: Rodando v5.16 (${if (KvmState.isMaster) "Mestre" else "Escravo"})"
            } else {
                stopService(Intent(this, KvmService::class.java))
                btnToggle.text = "Iniciar KVM Service"
                txtStatus.text = "Status: Parado"
            }
        }
    }

    private fun checkShizuku() {
        try {
            updateShizukuStatus(Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED)
        } catch (e: Exception) {
            txtStatus.text = "Status: Aguardando serviço Shizuku..."
        }
    }

    private fun updateShizukuStatus(granted: Boolean) {
        txtStatus.text = if (granted) "Status: Shizuku autorizado" else "Status: Shizuku não autorizado"
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        super.onDestroy()
    }
}
