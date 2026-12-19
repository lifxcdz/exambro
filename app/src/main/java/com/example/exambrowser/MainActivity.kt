package com.example.exambrowser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * Alur: Login (atau scan QR) -> konfirmasi data + cek perangkat + token -> mode ujian.
 * Mode ujian: halaman soal dari server (atau link eksternal) di WebView terkunci, kamera proctoring,
 * heartbeat, dan alarm nyaring + laporan ke dashboard untuk setiap pelanggaran.
 */
class MainActivity : Activity() {

    private companion object {
        const val LOGIN = 0
        const val READY = 1
        const val EXAM = 2
        const val REQ_PERM = 100
        const val GRACE_MS = 10000L
    }

    private val prefs by lazy { getSharedPreferences("exam", Context.MODE_PRIVATE) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var camera: CameraPreview
    private lateinit var alarm: Alarm
    private var screen = LOGIN

    // profil peserta
    private var pid = ""
    private var pname = ""
    private var pschool = ""
    private var proom = ""

    // layar READY
    private var checkBox: LinearLayout? = null
    private var summaryLabel: TextView? = null
    private var startBtn: View? = null
    private var permBtn: View? = null
    private var tokenInput: EditText? = null
    private var setupCamView: TextureView? = null
    private var cameraOn = false
    private var pingMs = -1L

    // layar EXAM
    private var webView: WebView? = null
    private var allowedHosts: List<String> = emptyList()
    private var proctorHash = ""
    private var photoIntervalSec = 60
    private var lastPhotoAt = 0L
    private var violations = 0
    private var violationLabel: TextView? = null
    private var indicatorLabel: TextView? = null
    private var overlayInfo: TextView? = null
    private var lockOverlay: View? = null
    private var examCamView: TextureView? = null
    private var examFacing = CameraCharacteristics.LENS_FACING_FRONT
    private var examDone = false
    private var graceUntil = 0L
    private var lastViolationAt = 0L
    private var netLost = false
    private var netOverlay: View? = null
    private var lastLatency = 0L
    private val pendingEvents = mutableListOf<JSONObject>()

    private var tick = 0
    private val ticker = object : Runnable {
        override fun run() {
            tick++
            when (screen) {
                READY -> pingServer()
                EXAM -> {
                    if (!deviceOnline()) setNetLost(true)
                    else if (netLost && tick % 3 != 0) sendHeartbeat() // cek cepat apakah server sudah terjangkau
                    if (tick % 3 == 0) sendHeartbeat()
                    maybeSendPhoto()
                }
            }
            mainHandler.postDelayed(this, 5000)
        }
    }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Blokir screenshot dan rekam layar, sembunyikan dari recent apps
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Ui.PRIMARY

        camera = CameraPreview(this) { ok -> onCameraState(ok) }
        alarm = Alarm(this)
        root = FrameLayout(this)
        setContentView(root)
        showLogin(null)
        mainHandler.postDelayed(ticker, 5000)
    }

    override fun onResume() {
        super.onResume()
        when (screen) {
            EXAM -> {
                hideSystemUi()
                examCamView?.let { startExamCamera(it) }
            }
            READY -> {
                startSetupCamera()
                pingServer()
                refreshChecklist()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        camera.stop()
        cameraOn = false
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(ticker)
        camera.stop()
        alarm.stop()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- login

    private fun showLogin(message: String?) {
        screen = LOGIN
        teardown()
        root.removeAllViews()
        root.setBackgroundColor(Ui.BG)

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.addView(header("Exam Browser", "Masuk untuk mengikuti ujian"))

        val card = Ui.card(this)
        val server = Ui.field(this, "http://192.168.1.5:3000", uri = true)
        server.setText(prefs.getString("server", ""))
        val id = Ui.field(this, "ID peserta")
        id.setText(prefs.getString("pid", ""))
        val pass = Ui.field(this, "Kata sandi", password = true)
        val status = Ui.label(this, message.orEmpty(), 14f, Ui.RED)

        addV(card, Ui.label(this, "Alamat server", 13f, Ui.MUTED))
        addV(card, server, 4)
        val scan = Ui.button(this, "Scan QR dari pengawas", Ui.TEAL, outlined = true)
        addV(card, scan, 8)
        addV(card, Ui.label(this, "ID peserta", 13f, Ui.MUTED), 16)
        addV(card, id, 4)
        addV(card, Ui.label(this, "Kata sandi", 13f, Ui.MUTED), 12)
        addV(card, pass, 4)
        addV(card, status, 12)
        val btn = Ui.button(this, "Masuk")
        addV(card, btn, 8)

        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.setMargins(dp(16), -dp(32), dp(16), dp(24))
        col.addView(card, lp)
        root.addView(ScrollView(this).also { it.addView(col) }, ViewGroup.LayoutParams(-1, -1))

        scan.setOnClickListener {
            scanQr { raw ->
                if (handleQr(raw)) {
                    server.setText(prefs.getString("server", ""))
                    toast("Alamat server terisi dari QR")
                } else {
                    toast("QR tidak dikenali")
                }
            }
        }

        btn.setOnClickListener {
            val base = Api.normalize(server.text.toString())
            val idText = id.text.toString().trim()
            val passText = pass.text.toString()
            if (base.isEmpty() || idText.isEmpty() || passText.isEmpty()) {
                status.setTextColor(Ui.RED)
                status.text = "Alamat server, ID, dan kata sandi wajib diisi"
                return@setOnClickListener
            }
            Api.baseUrl = base
            Api.sessionToken = ""
            btn.isEnabled = false
            status.setTextColor(Ui.MUTED)
            status.text = "Menghubungi server..."
            val body = JSONObject().put("id", idText).put("password", passText)
            Api.postJson("/api/login", body) { r ->
                btn.isEnabled = true
                val j = r.json
                if (r.ok && j != null) {
                    Api.sessionToken = j.optString("sessionToken")
                    val p = j.optJSONObject("profile")
                    pid = p?.optString("id") ?: idText
                    pname = p?.optString("name").orEmpty()
                    pschool = p?.optString("school").orEmpty()
                    proom = p?.optString("room").orEmpty()
                    prefs.edit().putString("server", base).putString("pid", idText).apply()
                    showReady()
                } else {
                    status.setTextColor(Ui.RED)
                    status.text = r.message()
                }
            }
        }
    }

    // ---------------------------------------------------------------- QR

    private fun scanQr(onResult: (String) -> Unit) {
        try {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
            GmsBarcodeScanning.getClient(this, options).startScan()
                .addOnSuccessListener { barcode -> onResult(barcode.rawValue.orEmpty()) }
                .addOnFailureListener { toast("Pemindaian dibatalkan atau scanner QR tidak tersedia. Isi manual.") }
        } catch (e: Exception) {
            toast("Scanner QR tidak tersedia di HP ini. Isi manual.")
        }
    }

    /** Format QR: exambro://join?server=http%3A%2F%2F192.168.1.5%3A3000&token=ABC123 (atau cukup alamat http). */
    private fun handleQr(raw: String): Boolean {
        val u = try {
            Uri.parse(raw.trim())
        } catch (e: Exception) {
            return false
        }
        val scheme = u.scheme?.lowercase()
        if (scheme == "exambro" && u.host == "join") {
            val s = u.getQueryParameter("server")
            val t = u.getQueryParameter("token")
            if (s.isNullOrBlank()) return false
            val ed = prefs.edit().putString("server", Api.normalize(s))
            if (!t.isNullOrBlank()) ed.putString("qrToken", t)
            ed.apply()
            return true
        }
        if ((scheme == "http" || scheme == "https") && !u.authority.isNullOrBlank()) {
            prefs.edit().putString("server", scheme + "://" + u.authority).apply()
            return true
        }
        return false
    }

    // ---------------------------------------------- konfirmasi + cek perangkat

    private fun showReady() {
        screen = READY
        teardown()
        root.removeAllViews()
        root.setBackgroundColor(Ui.BG)
        cameraOn = false
        pingMs = -1L

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.addView(header("Halo, $pname", "ID $pid · $pschool · $proom"))

        // kartu kamera
        val camCard = Ui.card(this)
        addV(camCard, Ui.label(this, "Pratinjau kamera depan", 16f, Ui.INK, true))
        val tv = TextureView(this)
        setupCamView = tv
        val camRow = FrameLayout(this)
        camRow.addView(tv, FrameLayout.LayoutParams(dp(120), dp(160)))
        addV(camCard, camRow, 10)
        addV(camCard, Ui.label(this, "Wajahmu harus terlihat jelas selama ujian.", 13f, Ui.MUTED), 8)
        val camLp = LinearLayout.LayoutParams(-1, -2)
        camLp.setMargins(dp(16), -dp(32), dp(16), 0)
        col.addView(camCard, camLp)

        // kartu syarat
        val checkCard = Ui.card(this)
        addV(checkCard, Ui.label(this, "Kesiapan perangkat", 16f, Ui.INK, true))
        val summary = Ui.label(this, "", 13f, Ui.PRIMARY, true)
        summaryLabel = summary
        addV(checkCard, summary, 2)
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        checkBox = box
        addV(checkCard, box, 8)
        val perm = Ui.button(this, "Beri izin kamera dan mikrofon", Ui.AMBER)
        permBtn = perm
        addV(checkCard, perm, 10)
        val again = Ui.button(this, "Periksa ulang", Ui.PRIMARY, outlined = true)
        addV(checkCard, again, 8)
        col.addView(checkCard, cardLp(12))

        // kartu token
        val tokenCard = Ui.card(this)
        addV(tokenCard, Ui.label(this, "Token ujian", 16f, Ui.INK, true))
        val token = Ui.field(this, "Masukkan token dari pengawas")
        token.setText(prefs.getString("qrToken", ""))
        tokenInput = token
        addV(tokenCard, token, 8)
        val scanToken = Ui.button(this, "Scan QR token", Ui.TEAL, outlined = true)
        addV(tokenCard, scanToken, 8)
        val start = Ui.button(this, "Mulai Ujian", Ui.GREEN)
        start.isEnabled = false
        startBtn = start
        addV(tokenCard, start, 12)
        val out = Ui.button(this, "Keluar akun", Ui.RED, outlined = true)
        addV(tokenCard, out, 8)
        col.addView(tokenCard, cardLp(12, 24))

        root.addView(ScrollView(this).also { it.addView(col) }, ViewGroup.LayoutParams(-1, -1))

        perm.setOnClickListener {
            requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), REQ_PERM)
        }
        again.setOnClickListener {
            startSetupCamera()
            pingServer()
            refreshChecklist()
        }
        token.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {
                refreshChecklist()
            }

            override fun afterTextChanged(s: Editable?) {}
        })
        scanToken.setOnClickListener {
            scanQr { raw ->
                if (handleQr(raw)) {
                    token.setText(prefs.getString("qrToken", ""))
                    toast("Token terisi dari QR")
                } else {
                    toast("QR tidak dikenali")
                }
            }
        }
        start.setOnClickListener { onStartClicked() }
        out.setOnClickListener { logoutToLogin("logout", null) }

        startSetupCamera()
        pingServer()
        refreshChecklist()
    }

    private fun refreshChecklist() {
        val box = checkBox ?: return
        val cam = hasPerm(Manifest.permission.CAMERA)
        val mic = hasPerm(Manifest.permission.RECORD_AUDIO)
        val vol = volumePct()
        val dm = resources.displayMetrics
        val minPx = minOf(dm.widthPixels, dm.heightPixels)

        val items = listOf(
            "Izin kamera diberikan" to cam,
            "Izin mikrofon diberikan" to mic,
            "Kamera depan tersedia" to CameraPreview.hasCamera(this, CameraCharacteristics.LENS_FACING_FRONT),
            "Kamera menyala (pratinjau tampil)" to (cam && cameraOn),
            "Volume speaker cukup, sekarang $vol% (min 30%)" to (vol >= 30),
            (if (pingMs >= 0) "Terhubung ke server ($pingMs ms)" else "Terhubung ke server") to (pingMs >= 0),
            "Android ${Build.VERSION.RELEASE} didukung" to (Build.VERSION.SDK_INT >= 24),
            "Resolusi layar ${dm.widthPixels}x${dm.heightPixels}" to (minPx >= 480),
            "Perangkat tidak terindikasi root" to !looksRooted(),
            "Baterai minimal 20% atau sedang diisi (${batteryPct()}%)" to batteryOk(),
            "Tidak dalam mode split screen" to !isInMultiWindowMode,
            "Token ujian sudah diisi" to !tokenInput?.text.isNullOrBlank()
        )

        box.removeAllViews()
        items.forEach { (label, ok) -> box.addView(checkRow(label, ok)) }
        val okCount = items.count { it.second }
        summaryLabel?.text = "$okCount dari ${items.size} syarat terpenuhi"
        summaryLabel?.setTextColor(if (okCount == items.size) Ui.GREEN else Ui.PRIMARY)
        val allOk = okCount == items.size
        startBtn?.isEnabled = allOk
        startBtn?.alpha = if (allOk) 1f else 0.45f
        permBtn?.visibility = if (cam && mic) View.GONE else View.VISIBLE
    }

    private fun checkRow(label: String, ok: Boolean): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(5), 0, dp(5))
        val badge = TextView(this)
        badge.text = if (ok) "✓" else "✕"
        badge.setTextColor(Color.WHITE)
        badge.textSize = 12f
        badge.gravity = Gravity.CENTER
        badge.background = Ui.circle(if (ok) Ui.GREEN else Ui.RED)
        row.addView(badge, LinearLayout.LayoutParams(dp(22), dp(22)))
        val t = Ui.label(this, label, 14f, if (ok) Ui.INK else Ui.RED)
        val lp = LinearLayout.LayoutParams(-2, -2)
        lp.leftMargin = dp(10)
        row.addView(t, lp)
        return row
    }

    private fun startSetupCamera() {
        val tv = setupCamView ?: return
        if (!hasPerm(Manifest.permission.CAMERA)) {
            cameraOn = false
            return
        }
        camera.start(tv, CameraCharacteristics.LENS_FACING_FRONT)
    }

    private fun pingServer() {
        Api.get("/api/ping") { r ->
            pingMs = if (r.ok) r.ms else -1L
            if (screen == READY) refreshChecklist()
        }
    }

    private fun onStartClicked() {
        val tok = tokenInput?.text?.toString()?.trim().orEmpty()
        startBtn?.isEnabled = false
        Api.postJson("/api/start", JSONObject().put("examToken", tok)) { r ->
            val j = r.json
            if (r.ok && j != null) {
                val arr = j.optJSONArray("allowedDomains")
                val hosts = mutableListOf<String>()
                if (arr != null) for (i in 0 until arr.length()) hosts.add(arr.optString(i).lowercase())
                startExam(
                    j.optString("examUrl"),
                    j.optString("proctorHash"),
                    hosts,
                    j.optInt("photoIntervalSec", 60),
                    j.optBoolean("builtin", false)
                )
            } else if (r.code == 401) {
                logoutToLogin("expired", "Sesi tidak valid atau direset pengawas. Silakan login ulang.")
            } else {
                toast(r.message())
                refreshChecklist()
            }
        }
    }

    private fun onCameraState(ok: Boolean) {
        if (screen == EXAM) {
            if (!ok) onViolation("Kamera mati atau terputus")
        } else if (screen == READY) {
            cameraOn = ok
            refreshChecklist()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM && screen == READY) {
            startSetupCamera()
            refreshChecklist()
        }
    }

    // ---------------------------------------------------------------- ujian

    @SuppressLint("SetJavaScriptEnabled")
    private fun startExam(url: String, hash: String, extraHosts: List<String>, photoSec: Int, builtin: Boolean) {
        val examUrl = if (builtin) Api.baseUrl + "/exam?t=" + Uri.encode(Api.sessionToken) else url
        val mainHost = Uri.parse(if (builtin) Api.baseUrl else url).host?.lowercase().orEmpty()
        if (mainHost.isEmpty() || hash.isEmpty()) {
            toast("Konfigurasi ujian dari server belum lengkap")
            refreshChecklist()
            return
        }
        screen = EXAM
        teardown()
        camera.stop()
        proctorHash = hash
        photoIntervalSec = photoSec
        allowedHosts = if (builtin) listOf(mainHost) else listOf(mainHost) + extraHosts
        violations = 0
        examDone = false
        netLost = false
        lastLatency = 0L
        lastViolationAt = 0L
        lastPhotoAt = System.currentTimeMillis()
        graceUntil = System.currentTimeMillis() + GRACE_MS // dialog screen pinning tidak dihitung
        examFacing = CameraCharacteristics.LENS_FACING_FRONT
        root.removeAllViews()
        root.setBackgroundColor(Color.WHITE)

        val examBox = LinearLayout(this)
        examBox.orientation = LinearLayout.VERTICAL

        // bar atas: kamera, indikator, tombol
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.background = Ui.gradient(Ui.DARK, Ui.PRIMARY)
        bar.setPadding(dp(10), dp(10), dp(10), dp(10))

        val tv = TextureView(this)
        examCamView = tv
        bar.addView(tv, LinearLayout.LayoutParams(dp(54), dp(72)))

        val info = LinearLayout(this)
        info.orientation = LinearLayout.VERTICAL
        info.setPadding(dp(10), 0, dp(6), 0)
        val ind = Ui.label(this, "", 12f, Color.WHITE)
        indicatorLabel = ind
        val viol = Ui.label(this, "Pelanggaran: 0", 13f, Color.parseColor("#FDE68A"), true)
        violationLabel = viol
        info.addView(ind)
        info.addView(viol)
        bar.addView(info, LinearLayout.LayoutParams(0, -2, 1f))

        val btns = LinearLayout(this)
        btns.orientation = LinearLayout.VERTICAL
        val swap = Ui.smallButton(this, "Ganti kamera", Ui.TEAL)
        val exit = Ui.smallButton(this, "Keluar", Ui.RED)
        btns.addView(swap, LinearLayout.LayoutParams(-2, -2))
        val exitLp = LinearLayout.LayoutParams(-1, -2)
        exitLp.topMargin = dp(6)
        btns.addView(exit, exitLp)
        bar.addView(btns, LinearLayout.LayoutParams(-2, -2))
        examBox.addView(bar, LinearLayout.LayoutParams(-1, -2))

        swap.setOnClickListener { toggleExamCamera() }
        exit.setOnClickListener {
            if (examDone) logoutToLogin("finished", "Ujian selesai. Terima kasih!")
            else onViolation("Menekan tombol Keluar")
        }

        val wv = WebView(this)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.setSupportMultipleWindows(false)
        wv.settings.allowFileAccess = false
        wv.settings.allowContentAccess = false
        wv.settings.cacheMode = WebSettings.LOAD_DEFAULT
        wv.isLongClickable = false
        wv.setOnLongClickListener { true } // matikan copy/paste via long press
        wv.isHapticFeedbackEnabled = false
        if (builtin) wv.addJavascriptInterface(Bridge(), "ExamApp")
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host?.lowercase() ?: return true
                val ok = allowedHosts.any { host == it || host.endsWith(".$it") }
                if (!ok) {
                    toast("Halaman ini diblokir saat ujian")
                    sendEvent("blocked_url", host)
                }
                return !ok
            }
        }
        webView = wv
        examBox.addView(wv, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(examBox, FrameLayout.LayoutParams(-1, -1))

        updateIndicators()
        hideSystemUi()
        try {
            startLockTask() // screen pinning; kiosk penuh butuh device owner
        } catch (_: Exception) {
        }
        sendEvent("exam_started_app", "Android ${Build.VERSION.RELEASE}, ${Build.MODEL}")
        // jeda singkat supaya kamera dari layar sebelumnya benar-benar tertutup
        tv.postDelayed({ if (screen == EXAM) startExamCamera(tv) }, 500)
        wv.loadUrl(examUrl)
    }

    /** Jembatan JavaScript, hanya dipasang untuk halaman ujian bawaan dari server sendiri. */
    private inner class Bridge {
        @JavascriptInterface
        fun finished() {
            runOnUiThread {
                examDone = true
                alarm.stop()
                removeOverlay()
            }
        }

        @JavascriptInterface
        fun close() {
            runOnUiThread {
                if (screen == EXAM) logoutToLogin("finished", "Ujian selesai. Terima kasih!")
            }
        }
    }

    private fun startExamCamera(tv: TextureView) {
        if (!hasPerm(Manifest.permission.CAMERA)) {
            onViolation("Izin kamera dicabut")
            return
        }
        camera.start(tv, examFacing)
    }

    private fun toggleExamCamera() {
        val next = if (examFacing == CameraCharacteristics.LENS_FACING_FRONT)
            CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
        if (!CameraPreview.hasCamera(this, next)) {
            toast("Kamera tidak tersedia")
            return
        }
        examFacing = next
        examCamView?.let { startExamCamera(it) }
    }

    /** Keluar dari sesi: matikan alarm, lepas pinning, beri tahu server, kembali ke login. */
    private fun logoutToLogin(reason: String, message: String?) {
        camera.stop()
        alarm.stop()
        if (screen == EXAM) {
            try {
                stopLockTask()
            } catch (_: Exception) {
            }
        }
        if (reason != "expired" && Api.sessionToken.isNotEmpty()) {
            Api.postJson("/api/logout", JSONObject().put("reason", reason)) { }
        }
        Api.sessionToken = ""
        pendingEvents.clear()
        showLogin(message)
    }

    // ----------------------------------------------- server: heartbeat & foto

    private fun netLabel(): String = when {
        netLost -> "Terputus"
        lastLatency > 800 -> "Lemah"
        else -> "Stabil"
    }

    /** Perangkat punya jaringan (Wi-Fi/data) yang aktif. */
    private fun deviceOnline(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } catch (e: Exception) {
            true
        }
    }

    /** Ujian wajib online: kalau jaringan putus, layar ujian ditutup sampai tersambung lagi. */
    private fun setNetLost(lost: Boolean) {
        if (screen != EXAM) return
        if (lost) {
            if (!netLost) {
                netLost = true
                pendingEvents.add(eventJson("network_lost", "jaringan terputus"))
                updateIndicators()
            }
            if (netOverlay == null && !examDone) showNetOverlay()
        } else {
            if (netLost) {
                netLost = false
                sendEvent("network_restored", "")
                flushPending()
                updateIndicators()
            }
            removeNetOverlay()
        }
    }

    private fun showNetOverlay() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.gravity = Gravity.CENTER
        box.background = Ui.gradient(Color.parseColor("#1E3A8A"), Ui.PRIMARY)
        box.setPadding(dp(28), dp(28), dp(28), dp(28))
        box.isClickable = true
        addV(box, centered(Ui.label(this, "📡", 64f, Color.WHITE)))
        addV(box, centered(Ui.label(this, "JARINGAN TERPUTUS", 22f, Color.WHITE, true)), 4)
        addV(box, centered(Ui.label(this, "Ujian ini wajib online. Nyalakan Wi-Fi atau data seluler dan pastikan terhubung ke server. Layar ujian terbuka otomatis setelah tersambung. Waktu ujian tetap berjalan.", 15f, Color.parseColor("#DBEAFE"))), 10)
        val retry = Ui.button(this, "Coba sambungkan lagi", Ui.GREEN)
        addV(box, retry, 20)
        retry.setOnClickListener { sendHeartbeat() }
        val v = ScrollView(this)
        v.isFillViewport = true
        v.addView(box, ViewGroup.LayoutParams(-1, -2))
        netOverlay = v
        root.addView(v, FrameLayout.LayoutParams(-1, -1))
        lockOverlay?.bringToFront()
    }

    private fun removeNetOverlay() {
        netOverlay?.let { root.removeView(it) }
        netOverlay = null
    }

    private fun updateIndicators() {
        indicatorLabel?.text = "Baterai ${batteryPct()}%\nJaringan: ${netLabel()}"
    }

    private fun sendHeartbeat() {
        val body = JSONObject()
            .put("battery", batteryPct())
            .put("network", netLabel())
            .put("latency", lastLatency)
            .put("camera", camera.isOpen)
        Api.postJson("/api/heartbeat", body) { r ->
            if (screen != EXAM) return@postJson
            when {
                r.code == 401 -> logoutToLogin("expired", "Sesi direset oleh pengawas. Silakan login ulang.")
                r.ok -> {
                    lastLatency = r.ms
                    setNetLost(false)
                    flushPending()
                }
                else -> setNetLost(true)
            }
            updateIndicators()
        }
    }

    private fun maybeSendPhoto() {
        if (photoIntervalSec <= 0 || examDone) return
        val now = System.currentTimeMillis()
        if (now - lastPhotoAt < photoIntervalSec * 1000L) return
        val tv = examCamView ?: return
        if (!camera.isOpen || !tv.isAvailable) return
        lastPhotoAt = now
        val full = tv.bitmap ?: return
        val w = 320
        val h = maxOf(1, full.height * w / maxOf(1, full.width))
        val small = Bitmap.createScaledBitmap(full, w, h, true)
        full.recycle()
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 60, out)
        small.recycle()
        Api.postBytes("/api/photo", out.toByteArray(), "image/jpeg") { }
    }

    private fun eventJson(type: String, detail: String) =
        JSONObject().put("type", type).put("detail", detail).put("at", System.currentTimeMillis())

    private fun sendEvent(type: String, detail: String) {
        val body = eventJson(type, detail)
        Api.postJson("/api/event", body) { r ->
            if (r.code == -1) pendingEvents.add(body)
        }
    }

    private fun flushPending() {
        if (pendingEvents.isEmpty()) return
        val copy = pendingEvents.toList()
        pendingEvents.clear()
        copy.forEach { body ->
            Api.postJson("/api/event", body) { r ->
                if (r.code == -1) pendingEvents.add(body)
            }
        }
    }

    // ------------------------------------------------- pelanggaran + alarm

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (screen != EXAM) return
        if (hasFocus) {
            hideSystemUi()
        } else if (System.currentTimeMillis() > graceUntil) {
            onViolation("Keluar dari layar ujian")
        }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean) {
        super.onMultiWindowModeChanged(isInMultiWindowMode)
        if (screen == EXAM && isInMultiWindowMode) onViolation("Terdeteksi mode split screen")
    }

    @Deprecated("Tombol kembali dicatat sebagai pelanggaran saat ujian")
    override fun onBackPressed() {
        if (screen == EXAM) {
            if (!examDone) onViolation("Menekan tombol Kembali")
        } else {
            super.onBackPressed()
        }
    }

    private fun removeOverlay() {
        lockOverlay?.let { root.removeView(it) }
        lockOverlay = null
        overlayInfo = null
    }

    private fun onViolation(reason: String) {
        if (examDone || screen != EXAM) return
        val now = System.currentTimeMillis()
        if (now - lastViolationAt > 1500L) {
            lastViolationAt = now
            violations++
            violationLabel?.text = "Pelanggaran: $violations"
            sendEvent("violation", reason)
        }
        alarm.start()
        val text = "$reason\nPelanggaran ke-$violations"
        if (lockOverlay != null) {
            overlayInfo?.text = text
            return
        }

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.gravity = Gravity.CENTER
        box.background = Ui.gradient(Color.parseColor("#7F1D1D"), Ui.RED)
        box.setPadding(dp(28), dp(28), dp(28), dp(28))
        box.isClickable = true

        addV(box, centered(Ui.label(this, "⚠", 64f, Color.WHITE)))
        addV(box, centered(Ui.label(this, "PELANGGARAN TERDETEKSI", 22f, Color.WHITE, true)), 4)
        val info = centered(Ui.label(this, text, 16f, Color.parseColor("#FEE2E2")))
        overlayInfo = info
        addV(box, info, 10)
        addV(box, centered(Ui.label(this, "Alarm berbunyi sampai pengawas memasukkan kata sandi.", 13f, Color.parseColor("#FDE68A"))), 10)

        val input = Ui.field(this, "Kata sandi pengawas", password = true)
        addV(box, input, 20)
        val resume = Ui.button(this, "Lanjutkan Ujian", Ui.GREEN)
        addV(box, resume, 12)
        val leave = Ui.button(this, "Keluar dari Ujian", Color.WHITE, outlined = true)
        addV(box, leave, 8)

        resume.setOnClickListener {
            if (sha256(input.text.toString()) == proctorHash) {
                alarm.stop()
                removeOverlay()
                sendEvent("resume", "dilanjutkan pengawas")
                examCamView?.let { startExamCamera(it) }
            } else {
                toast("Kata sandi salah")
            }
        }
        leave.setOnClickListener {
            if (sha256(input.text.toString()) == proctorHash) {
                logoutToLogin("exit", "Ujian ditutup oleh pengawas")
            } else {
                toast("Kata sandi salah")
            }
        }

        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.addView(box, ViewGroup.LayoutParams(-1, -2))
        lockOverlay = scroll
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))
    }

    // -------------------------------------------------------------- utilitas

    private fun teardown() {
        webView?.destroy()
        webView = null
        lockOverlay = null
        netOverlay = null
        overlayInfo = null
        examCamView = null
        violationLabel = null
        indicatorLabel = null
        setupCamView = null
        checkBox = null
        summaryLabel = null
        startBtn = null
        permBtn = null
        tokenInput = null
    }

    private fun header(title: String, sub: String): LinearLayout {
        val h = LinearLayout(this)
        h.orientation = LinearLayout.VERTICAL
        h.background = Ui.headerBg(this)
        h.setPadding(dp(24), dp(56), dp(24), dp(56))
        addV(h, Ui.label(this, title, 28f, Color.WHITE, true))
        addV(h, Ui.label(this, sub, 15f, Color.parseColor("#E0E7FF")), 4)
        return h
    }

    private fun centered(t: TextView): TextView {
        t.gravity = Gravity.CENTER
        return t
    }

    private fun addV(parent: LinearLayout, v: View, topDp: Int = 0) {
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.topMargin = dp(topDp)
        parent.addView(v, lp)
    }

    private fun cardLp(topDp: Int, bottomDp: Int = 0): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.setMargins(dp(16), dp(topDp), dp(16), dp(bottomDp))
        return lp
    }

    private fun hasPerm(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun volumePct(): Int {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (max > 0) am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max else 0
    }

    private fun batteryPct(): Int {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return 100
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (level >= 0 && scale > 0) level * 100 / scale else 100
    }

    private fun batteryOk(): Boolean {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return batteryPct() >= 20 || charging
    }

    /** Indikasi sederhana saja, mudah dikelabui. Bukan jaminan perangkat aman. */
    private fun looksRooted(): Boolean {
        val paths = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
            "/data/local/bin/su", "/data/local/xbin/su", "/system/app/Superuser.apk"
        )
        return paths.any { File(it).exists() } || (Build.TAGS?.contains("test-keys") == true)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun dp(v: Int) = Ui.dp(this, v)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
