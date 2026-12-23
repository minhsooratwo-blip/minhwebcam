package com.sooracam.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.wifi.WifiManager
import android.os.Bundle
import android.util.Size
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.NetworkInterface
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var preview: PreviewView
    private lateinit var statusTv: TextView; private lateinit var statsTv: TextView; private lateinit var pairTv: TextView; private lateinit var warnTv: TextView; private lateinit var diagTv: TextView
    private lateinit var startBtn: Button
    private val analysisExec = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var useFront = false; private var hd1080 = false
    private var streaming = false
    private val engine by lazy { StreamEngine({ s -> runOnUiThread { statusTv.text = s; refreshPairing() } }, { st -> runOnUiThread { showStats(st) } }) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
    }

    private fun tv(size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply { textSize = size; setTextColor(color); if (bold) setTypeface(null, Typeface.BOLD); setPadding(0, 4, 0, 4) }
    private fun btn(t: String, f: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor("#2E2E3C")); setOnClickListener { f() } }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.parseColor("#121216")) }
        preview = PreviewView(this).apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.2f) }
        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 16, 24, 16); layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f) }
        val scroll = ScrollView(this).apply { addView(side); layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f) }
        statusTv = tv(15f, Color.parseColor("#7CE3A1"), true).apply { text = "Idle" }
        statsTv = tv(13f, Color.LTGRAY); warnTv = tv(13f, Color.parseColor("#FFB454")); pairTv = tv(14f); diagTv = tv(12f, Color.GRAY)
        startBtn = btn("Start streaming") { toggle() }
        val camRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        camRow.addView(btn("Flip camera") { useFront = !useFront; if (streaming) bindCamera() })
        camRow.addView(btn("720p/1080p") { hd1080 = !hd1080; Toast.makeText(this, if (hd1080) "1080p requested" else "720p requested", Toast.LENGTH_SHORT).show(); if (streaming) bindCamera() })
        val micRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        micRow.addView(btn("Mute mic") { engine.micMuted = !engine.micMuted; (micRow.getChildAt(0) as Button).text = if (engine.micMuted) "Unmute mic" else "Mute mic" })
        val vol = SeekBar(this).apply { max = 200; progress = 100; setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener { override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { engine.micGain = p / 100f }; override fun onStartTrackingTouch(s: SeekBar?) {}; override fun onStopTrackingTouch(s: SeekBar?) {} }) }
        listOf(tv(20f, Color.WHITE, true).apply { text = "SooraCam" }, statusTv, statsTv, warnTv, startBtn, camRow, micRow, tv(12f, Color.GRAY).apply { text = "Mic volume" }, vol,
            btn("New pairing token") { engine.regenerateToken(); refreshPairing() }, pairTv, btn("Run diagnostics") { runDiagnostics() }, diagTv).forEach { side.addView(it) }
        root.addView(preview); root.addView(scroll); setContentView(root)
        refreshPairing()
    }

    private fun toggle() {
        if (streaming) { engine.stop(); provider?.unbindAll(); streaming = false; startBtn.text = "Start streaming"; return }
        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (need.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) { ActivityCompat.requestPermissions(this, need, 1); return }
        streaming = true; startBtn.text = "Stop streaming"; engine.start(); bindCamera(); refreshPairing()
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) { super.onRequestPermissionsResult(c, p, r); if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) toggle() else Toast.makeText(this, "Camera and microphone permission are required", Toast.LENGTH_LONG).show() }

    private fun bindCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            val p = f.get(); provider = p; p.unbindAll()
            val size = if (hd1080) Size(1920, 1080) else Size(1280, 720)
            val rs = ResolutionSelector.Builder().setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build()
            val pv = Preview.Builder().setResolutionSelector(rs).build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val an = ImageAnalysis.Builder().setResolutionSelector(rs).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888).build()
            an.setAnalyzer(analysisExec) { engine.onCameraFrame(it) }
            val sel = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            try { p.bindToLifecycle(this, sel, pv, an) } catch (e: Exception) { statusTv.text = "Camera error: ${e.message}" }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun localIps(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { ni -> ni.inetAddresses.toList().filter { !it.isLoopbackAddress && it.address.size == 4 }.map { "${it.hostAddress} (${ni.name})" } }
    } catch (e: Exception) { emptyList() }

    private fun refreshPairing() {
        val left = ((engine.tokenExpiry - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
        pairTv.text = "Pairing\nIP: ${localIps().joinToString(", ").ifEmpty { "no network" }}\nPort: ${engine.port}\nToken: ${if (streaming) engine.token else "(start streaming)"}\nExpires in: ${if (streaming) "${left / 60}m ${left % 60}s" else "-"}"
    }

    private fun showStats(s: LiveStats) {
        statsTv.text = "${s.w}x${s.h}  ${s.fps} fps  ${s.kbps} kbps  latency ${s.latencyMs} ms  JPEG q${s.quality}"
        warnTv.text = s.warning; refreshPairing()
    }

    private fun runDiagnostics() {
        val ips = localIps()
        val cgnat = ips.any { it.startsWith("100.6") || it.startsWith("100.7") || it.startsWith("100.8") || it.startsWith("100.9") || it.startsWith("100.1") }   // 100.64.0.0/10 hint
        val priv = ips.any { it.startsWith("192.168.") || it.startsWith("10.") || it.startsWith("172.") }
        diagTv.text = buildString {
            append("Addresses: ${ips.joinToString()}\n")
            append(if (ips.isEmpty()) "No network: connect to Wi-Fi.\n" else if (priv) "Private LAN address: Windows on the same Wi-Fi can connect directly.\n" else "Non-private address: may be directly reachable or mobile data.\n")
            if (cgnat) append("Carrier-grade NAT likely (100.64.x.x): the internet cannot reach this phone directly. Use the same Wi-Fi or a VPN you control.\n")
            append("Across different networks you must forward TCP ${engine.port} on the phone's router to this phone; this is not possible behind CGNAT or mobile data.\n")
            append("Camera: ${if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) "granted" else "missing"}; Mic: ${if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) "granted" else "missing"}")
        }
    }
}
