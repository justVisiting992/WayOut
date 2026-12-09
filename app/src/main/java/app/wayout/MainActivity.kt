package app.wayout

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import app.wayout.engine.Engine
import app.wayout.engine.LivingLog

/**
 * The spike screen: header, the big on/off key, a status line, and the log
 * export. The full one-screen design from the plan lands at its milestone;
 * this screen exists to prove the chain on the device.
 */
class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var detailView: TextView
    private lateinit var logView: TextView
    private lateinit var powerButton: Button
    private val handler = Handler(Looper.getMainLooper())
    private val logLines = ArrayDeque<String>()

    private val logListener: (String) -> Unit = { line ->
        handler.post {
            logLines.addLast(line)
            while (logLines.size > 60) logLines.removeFirst()
            logView.text = logLines.joinToString("\n")
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 700)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LivingLog.init(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }
        root.addView(TextView(this).apply {
            text = "WayOut"
            textSize = 28f
            gravity = Gravity.CENTER
        })
        powerButton = Button(this).apply {
            text = "Connect"
            textSize = 22f
            setOnClickListener { toggle() }
        }
        root.addView(powerButton)
        statusView = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 0)
        }
        root.addView(statusView)
        detailView = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
        }
        root.addView(detailView)
        val share = Button(this).apply {
            text = "Share log"
            setOnClickListener { shareLog() }
        }
        root.addView(share)
        logView = TextView(this).apply { textSize = 10f }
        val scroll = ScrollView(this).apply { addView(logView) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        refresh()
    }

    override fun onStart() {
        super.onStart()
        LivingLog.addListener(logListener)
        handler.post(ticker)
    }

    override fun onStop() {
        LivingLog.removeListener(logListener)
        handler.removeCallbacks(ticker)
        super.onStop()
    }

    private fun refresh() {
        val connected = Engine.phase == Engine.Phase.CONNECTED
        powerButton.text = if (connected || Engine.phase != Engine.Phase.OFF && Engine.phase != Engine.Phase.FAILED) "Disconnect" else "Connect"
        statusView.text = Engine.statusLine
        detailView.text = if (Engine.exitIp.isNotEmpty()) {
            "${Engine.exitCountry}  ${Engine.exitIp}  ${Engine.pingMs} ms\n${Engine.activeName}"
        } else {
            Engine.activeName
        }
    }

    private fun toggle() {
        val active = Engine.phase != Engine.Phase.OFF && Engine.phase != Engine.Phase.FAILED
        if (active) {
            startService(Intent(this, WayOutVpnService::class.java).setAction(WayOutVpnService.ACTION_STOP))
            return
        }
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            startActivityForResult(prepare, 1)
        } else {
            startEngine()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) startEngine()
    }

    private fun startEngine() {
        val intent = Intent(this, WayOutVpnService::class.java).setAction(WayOutVpnService.ACTION_START)
        startForegroundService(intent)
    }

    private fun shareLog() {
        val file = LivingLog.exportFile(this)
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share log"))
    }
}
