package com.example.exambrowser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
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
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * Alur: Login (server + ID + sandi) -> Konfirmasi data & cek perangkat & token ujian -> Mode ujian.
 * Mode ujian: WebView terkunci, kamera proctoring (foto berkala ke server), heartbeat, laporan pelanggaran.
 */
class MainActivity : Activity() {

    private companion object {
        const val LOGIN = 0
        const val READY = 1
        const val EXAM = 2
        const val REQ_PERM = 100
    }

    private val prefs by lazy { getSharedPreferences("exam", Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var camera: CameraPreview
    private var screen = LOGIN

    // profil peserta (dari server)
    private var pid = ""
    private var pname = ""
    private var pschool = ""
    private var proom = ""

    // layar READY
    private var checkBox: LinearLayout? = null
    private var startBtn: Button? = null
    private var permBtn: Button? = null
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
    private var focusLost = false
    private var dialogOpen = false
    private var lockOverlay: View? = null
    private var examCamView: TextureView? = null
    private var examFacing = CameraCharacteristics.LENS_FACING_FRONT
    private var netLost = false
    private var lastLatency = 0L
    private val pendingEvents = mutableListOf<JSONObject>()

    private var tick = 0
    private val ticker = object : Runnable {
        override fun run() {
            tick++
            when (screen) {
                READY -> pingServer()
                EXAM -> {
                    if (tick % 3 == 0) sendHeartbeat()
                    maybeSendPhoto()
                }
            }
            handler.postDelayed(this, 5000)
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

        camera = CameraPreview(this) { ok -> onCameraState(ok) }
        root = FrameLayout(this)
        setContentView(root)
        showLogin(null)
        handler.postDelayed(ticker, 5000)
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
        handler.removeCallbacks(ticker)
        camera.stop()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- login

    private fun showLogin(message: String?) {
        screen = LOGIN
        teardown()
        root.removeAllViews()

        val col = column()
        col.addView(heading("Login Peserta"))
        col.addView(TextView(this).apply {
            text = "Masuk dengan akun dari penyelenggara ujian."
            setPadding(0, dp(4), 0, dp(16))
        })

        val server = field("Alamat server (contoh http://192.168.1.10:3000)", uri = true)
        server.setText(prefs.getString("server", ""))
        val id = field("ID peserta")
        id.setText(prefs.getString("pid", ""))
        val pass = field("Kata sandi", password = true)
        col.addView(server)
        col.addView(id)
        col.addView(pass)

        val status = TextView(this).apply {
            setTextColor(Color.parseColor("#C62828"))
            setPadding(0, dp(8), 0, dp(8))
            text = message.orEmpty()
        }
        col.addView(status)

        val btn = Button(this)
        btn.text = "Masuk"
        btn.setOnClickListener {
            val base = Api.normalize(server.text.toString())
            val idText = id.text.toString().trim()
            val passText = pass.text.toString()
            if (base.isEmpty() || idText.isEmpty() || passText.isEmpty()) {
                status.text = "Alamat server, ID, dan kata sandi wajib diisi"
                return@setOnClickListener
            }
            Api.baseUrl = base
            Api.sessionToken = ""
            btn.isEnabled = false
            status.setTextColor(Color.DKGRAY)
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
                    status.setTextColor(Color.parseColor("#C62828"))
                    status.text = r.message()
                }
            }
        }
        col.addView(btn)
        root.addView(ScrollView(this).apply { addView(col) }, ViewGroup.LayoutParams(-1, -1))
    }

    // ---------------------------------------------- konfirmasi + cek perangkat

    private fun showReady() {
        screen = READY
        teardown()
        root.removeAllViews()
        cameraOn = false
        pingMs = -1L

        val col = column()
        col.addView(heading("Konfirmasi Data Peserta"))
        col.addView(TextView(this).apply {
            text = "Nama: $pname\nID: $pid\nInstansi: $pschool\nRuang: $proom"
            setTextColor(Color.BLACK)
            textSize = 16f
            setPadding(0, dp(8), 0, dp(12))
        })
        col.addView(TextView(this).apply { text = "Pratinjau kamera depan" })
        val tv = TextureView(this)
        setupCamView = tv
        col.addView(FrameLayout(this).apply { addView(tv, FrameLayout.LayoutParams(dp(120), dp(160))) })

        col.addView(TextView(this).apply {
            text = "Syarat yang harus dipenuhi"
            textSize = 18f
            setTextColor(Color.BLACK)
            setPadding(0, dp(16), 0, dp(6))
        })
        checkBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(checkBox)

        permBtn = Button(this).apply {
            text = "Beri Izin Kamera dan Mikrofon"
            setOnClickListener {
                requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), REQ_PERM)
            }
        }
        col.addView(permBtn)
        col.addView(Button(this).apply {
            text = "Periksa Ulang"
            setOnClickListener {
                startSetupCamera()
                pingServer()
                refreshChecklist()
            }
        })

        val token = field("Token ujian")
        token.onChange { refreshChecklist() }
        tokenInput = token
        col.addView(token)

        startBtn = Button(this).apply {
            text = "Mulai Ujian"
            isEnabled = false
            setOnClickListener { onStartClicked() }
        }
        col.addView(startBtn)
        col.addView(Button(this).apply {
            text = "Keluar Akun"
            setOnClickListener { logoutToLogin("logout", null) }
        })

        root.addView(ScrollView(this).apply { addView(col) }, ViewGroup.LayoutParams(-1, -1))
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
        items.forEach { (label, ok) ->
            box.addView(TextView(this).apply {
                text = (if (ok) "✔  " else "✖  ") + label
                setTextColor(if (ok) Color.parseColor("#2E7D32") else Color.parseColor("#C62828"))
                textSize = 15f
                setPadding(0, dp(3), 0, dp(3))
            })
        }
        startBtn?.isEnabled = items.all { it.second }
        permBtn?.visibility = if (cam && mic) View.GONE else View.VISIBLE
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
                    j.optInt("photoIntervalSec", 60)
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
    private fun startExam(url: String, hash: String, extraHosts: List<String>, photoSec: Int) {
        val mainHost = Uri.parse(url).host?.lowercase().orEmpty()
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
        allowedHosts = listOf(mainHost) + extraHosts
        violations = 0
        focusLost = false
        netLost = false
        lastLatency = 0L
        lastPhotoAt = System.currentTimeMillis()
        examFacing = CameraCharacteristics.LENS_FACING_FRONT
        root.removeAllViews()

        val wv = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.setSupportMultipleWindows(false)
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            isLongClickable = false
            setOnLongClickListener { true } // matikan copy/paste via long press
            isHapticFeedbackEnabled = false
            webViewClient = object : WebViewClient() {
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
        }
        webView = wv
        root.addView(wv, FrameLayout.LayoutParams(-1, -1))

        // tombol keluar (butuh kata sandi pengawas)
        root.addView(
            TextView(this).apply {
                text = "  Keluar  "
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#99000000"))
                setPadding(dp(8), dp(6), dp(8), dp(6))
                setOnClickListener { askPassword("Kata sandi pengawas untuk keluar") { exitExam() } }
            },
            FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(24) }
        )

        // panel kiri atas: kamera + ganti kamera + indikator
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#99000000"))
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val tv = TextureView(this)
        examCamView = tv
        panel.addView(tv, LinearLayout.LayoutParams(dp(84), dp(112)))
        panel.addView(TextView(this).apply {
            text = "Ganti kamera"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(2))
            setOnClickListener { toggleExamCamera() }
        })
        indicatorLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 10f
            gravity = Gravity.CENTER
        }
        panel.addView(indicatorLabel)
        violationLabel = TextView(this).apply {
            text = "Pelanggaran: 0"
            setTextColor(Color.WHITE)
            textSize = 10f
            gravity = Gravity.CENTER
        }
        panel.addView(violationLabel)
        root.addView(
            panel,
            FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                topMargin = dp(24)
                leftMargin = dp(4)
            }
        )
        updateIndicators()

        hideSystemUi()
        try {
            startLockTask() // screen pinning; kiosk penuh butuh device owner
        } catch (_: Exception) {
        }
        sendEvent("exam_started_app", "Android ${Build.VERSION.RELEASE}, ${Build.MODEL}")
        // jeda singkat supaya kamera dari layar sebelumnya benar-benar tertutup
        tv.postDelayed({ if (screen == EXAM) startExamCamera(tv) }, 500)
        wv.loadUrl(url)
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

    private fun exitExam() {
        logoutToLogin("exit", "Ujian ditutup")
    }

    /** Keluar dari sesi: lepas pinning, beri tahu server, kembali ke layar login. */
    private fun logoutToLogin(reason: String, message: String?) {
        camera.stop()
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
                    if (netLost) {
                        netLost = false
                        sendEvent("network_restored", "")
                    }
                    flushPending()
                }
                else -> {
                    if (!netLost) {
                        netLost = true
                        // dicatat lokal, dikirim begitu koneksi pulih
                        pendingEvents.add(eventJson("network_lost", ""))
                    }
                }
            }
            updateIndicators()
        }
    }

    private fun maybeSendPhoto() {
        if (photoIntervalSec <= 0) return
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

    // ------------------------------------------------- deteksi pelanggaran

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (screen != EXAM) return
        if (hasFocus) {
            hideSystemUi()
            if (focusLost && !dialogOpen) {
                focusLost = false
                onViolation("Terdeteksi keluar dari layar ujian")
            }
        } else if (!dialogOpen) {
            focusLost = true
        }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean) {
        super.onMultiWindowModeChanged(isInMultiWindowMode)
        if (screen == EXAM && isInMultiWindowMode) onViolation("Terdeteksi mode split screen")
    }

    private fun onViolation(reason: String) {
        violations++
        violationLabel?.text = "Pelanggaran: $violations"
        sendEvent("violation", reason)
        if (lockOverlay != null) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#F2000000"))
            setPadding(dp(32), dp(32), dp(32), dp(32))
            isClickable = true
        }
        box.addView(TextView(this).apply {
            text = "$reason\nPelanggaran ke-$violations\n\nSerahkan HP ke pengawas."
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
        })
        val input = EditText(this).apply {
            hint = "Kata sandi pengawas"
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(input)
        box.addView(Button(this).apply {
            text = "Lanjutkan Ujian"
            setOnClickListener {
                if (sha256(input.text.toString()) == proctorHash) {
                    root.removeView(box)
                    lockOverlay = null
                    sendEvent("resume", "dilanjutkan pengawas")
                    examCamView?.let { startExamCamera(it) }
                } else toast("Kata sandi salah")
            }
        })
        lockOverlay = box
        root.addView(box, FrameLayout.LayoutParams(-1, -1))
    }

    // -------------------------------------------------------------- utilitas

    private fun teardown() {
        webView?.destroy()
        webView = null
        lockOverlay = null
        examCamView = null
        violationLabel = null
        indicatorLabel = null
        setupCamView = null
        checkBox = null
        startBtn = null
        permBtn = null
        tokenInput = null
    }

    private fun askPassword(title: String, onOk: () -> Unit) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        dialogOpen = true
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                dialogOpen = false
                if (sha256(input.text.toString()) == proctorHash) onOk() else toast("Kata sandi salah")
            }
            .setNegativeButton("Batal") { _, _ -> dialogOpen = false }
            .setOnCancelListener { dialogOpen = false }
            .show()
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

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(48), dp(24), dp(24))
        setBackgroundColor(Color.WHITE)
    }

    private fun heading(t: String) = TextView(this).apply {
        text = t
        textSize = 24f
        setTextColor(Color.BLACK)
    }

    private fun field(hint: String, uri: Boolean = false, password: Boolean = false) = EditText(this).apply {
        this.hint = hint
        inputType = when {
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            uri -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            else -> InputType.TYPE_CLASS_TEXT
        }
        setSingleLine()
    }

    private fun EditText.onChange(block: () -> Unit) {
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                block()
            }

            override fun afterTextChanged(s: Editable?) {}
        })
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

    @Deprecated("Back dimatikan saat ujian")
    override fun onBackPressed() {
        if (screen != EXAM) super.onBackPressed()
        // saat ujian: abaikan tombol back
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
