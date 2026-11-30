package com.lowlatency.audiolink

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class MainActivity : Activity() {

    private lateinit var hostEdit: EditText
    private lateinit var qualitySpin: Spinner
    private lateinit var latencySpin: Spinner
    private lateinit var statusText: TextView
    private lateinit var connectBtn: Button
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }

    private val ticker = object : Runnable {
        override fun run() {
            statusText.text = StreamService.status
            connectBtn.text = if (StreamService.running) "Detener" else "Conectar"
            handler.postDelayed(this, 500)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        fun label(t: String) = TextView(this).apply {
            text = t
            textSize = 14f
            setPadding(0, dp(16), 0, dp(4))
        }

        root.addView(TextView(this).apply { text = "AudioLink"; textSize = 26f })

        root.addView(label("IP de la PC"))
        hostEdit = EditText(this).apply {
            hint = "ej: 192.168.1.50"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setText(prefs.getString("host", ""))
        }
        root.addView(hostEdit)

        root.addView(Button(this).apply {
            text = "Buscar PC automáticamente"
            setOnClickListener { discover() }
        })

        root.addView(label("Calidad de audio"))
        qualitySpin = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, Presets.qualityNames
            )
            setSelection(prefs.getInt("q", 4))
        }
        root.addView(qualitySpin)

        root.addView(label("Latencia / estabilidad"))
        latencySpin = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, Presets.latencyNames
            )
            setSelection(prefs.getInt("l", 1))
        }
        root.addView(latencySpin)

        connectBtn = Button(this).apply {
            text = "Conectar"
            setOnClickListener { toggle() }
        }
        root.addView(connectBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(24) })

        statusText = TextView(this).apply { textSize = 15f; setPadding(0, dp(16), 0, 0) }
        root.addView(statusText)

        setContentView(ScrollView(this).apply { addView(root) })

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun toggle() {
        if (StreamService.running) {
            startService(Intent(this, StreamService::class.java).setAction(StreamService.ACTION_STOP))
            return
        }
        val host = hostEdit.text.toString().trim()
        if (host.isEmpty()) {
            Toast.makeText(this, "Escribe la IP de la PC o usa Buscar", Toast.LENGTH_SHORT).show()
            return
        }
        val q = qualitySpin.selectedItemPosition
        val l = latencySpin.selectedItemPosition
        prefs.edit().putString("host", host).putInt("q", q).putInt("l", l).apply()

        val i = Intent(this, StreamService::class.java)
            .putExtra("host", host).putExtra("q", q).putExtra("l", l)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    private fun discover() {
        Toast.makeText(this, "Buscando PC...", Toast.LENGTH_SHORT).show()
        Thread {
            var found: String? = null
            try {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    s.soTimeout = 1500
                    val msg = "DISCOVER".toByteArray()
                    s.send(DatagramPacket(msg, msg.size, InetAddress.getByName("255.255.255.255"), PORT))
                    val buf = ByteArray(256)
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    found = p.address.hostAddress
                }
            } catch (_: Exception) {
            }
            runOnUiThread {
                if (found != null) {
                    hostEdit.setText(found)
                    Toast.makeText(this, "PC encontrada: $found", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "No se encontró. Escribe la IP a mano.", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }
}
