package com.horizonlock.cam

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.horizonlock.cam.camera.CameraController
import com.horizonlock.cam.databinding.ActivityMainBinding
import com.horizonlock.cam.gl.HorizonGlRenderer
import com.horizonlock.cam.sensor.HorizonSensor
import com.horizonlock.cam.update.AppUpdater
import com.horizonlock.cam.video.VideoRecorder
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var horizonSensor: HorizonSensor
    private lateinit var cameraController: CameraController
    private lateinit var videoRecorder: VideoRecorder

    private var glRenderer: HorizonGlRenderer? = null
    private var cameraTexture: SurfaceTexture? = null

    private lateinit var prefs: SharedPreferences
    private val uiHandler = Handler(Looper.getMainLooper())
    private var recording = false
    private var recordStartMs = 0L
    private var modeState = 0 // 0 = LOCK 360, 1 = LEVEL 45, 2 = OFF
    private var ultraWide = false
    private var useFront = false
    private var manualRotationDeg = 0
    private var updateBusy = false
    private var pendingInstallFile: File? = null
    private var lastVideoUri: Uri? = null

    private val hudRunnable = object : Runnable {
        override fun run() {
            updateHud()
            uiHandler.postDelayed(this, 33L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasAllPermissions()) {
            setupPipeline()
        } else {
            Toast.makeText(this, "Izin kamera dan mikrofon diperlukan", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setupEdgeToEdge()

        val sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        horizonSensor = HorizonSensor(sensorManager)
        cameraController = CameraController(this, this)
        videoRecorder = VideoRecorder(this)
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        loadSettings()

        setupUiControls()

        if (hasAllPermissions()) {
            setupPipeline()
        } else {
            permissionLauncher.launch(requiredPermissions().toTypedArray())
        }
    }

    private fun setupEdgeToEdge() {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.setPadding(dp(16), bars.top + dp(10), dp(16), 0)
            binding.bottomBar.setPadding(dp(20), dp(6), dp(20), bars.bottom + dp(16))
            binding.panelCalib.setPadding(dp(20), dp(18), dp(20), bars.bottom + dp(20))
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    override fun onResume() {
        super.onResume()
        val waitingInstall = pendingInstallFile
        if (waitingInstall != null && canInstallPackages()) {
            pendingInstallFile = null
            installApk(waitingInstall)
        }
        if (::horizonSensor.isInitialized) {
            horizonSensor.start()
            uiHandler.post(hudRunnable)
        }
    }

    override fun onPause() {
        if (recording) stopRecording()
        saveSettings()
        uiHandler.removeCallbacks(hudRunnable)
        if (::horizonSensor.isInitialized) horizonSensor.stop()
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(hudRunnable)
        if (::videoRecorder.isInitialized) videoRecorder.stop()
        if (::cameraController.isInitialized) cameraController.unbind()
        glRenderer?.release()
        glRenderer = null
        super.onDestroy()
    }

    private fun requiredPermissions(): List<String> {
        val list = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list
    }

    private fun hasAllPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    // ---------------------------------------------------------------- pipeline

    private fun setupPipeline() {
        if (glRenderer != null) return
        horizonSensor.start()

        binding.surfacePreview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                glRenderer?.setPreviewSurface(holder.surface, holder.surfaceFrame.width(), holder.surfaceFrame.height())
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                glRenderer?.setPreviewSurface(holder.surface, width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                glRenderer?.setPreviewSurface(null, 0, 0)
            }
        })

        val renderer = HorizonGlRenderer(
            horizonSensor = horizonSensor,
            onError = { msg ->
                Toast.makeText(this, "Gagal memulai grafis: $msg", Toast.LENGTH_LONG).show()
            },
            onCameraSurfaceReady = { st ->
                cameraTexture = st
                bindCamera()
            }
        )
        glRenderer = renderer
        renderer.manualRotationDeg = manualRotationDeg
        applyModeState(renderer)
        val holder = binding.surfacePreview.holder
        if (holder.surface.isValid && binding.surfacePreview.width > 0) {
            renderer.setPreviewSurface(holder.surface, binding.surfacePreview.width, binding.surfacePreview.height)
        }
    }

    private fun bindCamera() {
        val st = cameraTexture ?: return
        horizonSensor.setFrontCamera(useFront)
        cameraController.bind(
            st,
            ultraWide,
            useFront,
            onResolution = { w, h ->
                glRenderer?.cameraAspect = minOf(w, h).toFloat() / maxOf(w, h).toFloat()
            }
        ) { ok ->
            if (!ok) {
                Toast.makeText(this, "Gagal membuka kamera", Toast.LENGTH_LONG).show()
            }
            if (!cameraController.hasUltrawide) ultraWide = false
            updateZoomUi()
            binding.btnSwitch.contentDescription =
                if (useFront) "Ganti ke kamera belakang" else "Ganti ke kamera depan"
        }
    }

    // ---------------------------------------------------------------- UI

    private fun setupUiControls() {
        binding.btnRot.text = "$manualRotationDeg°"
        binding.btnSwitch.contentDescription =
            if (useFront) "Ganti ke kamera belakang" else "Ganti ke kamera depan"
        updateZoomUi()
        applyModeState(glRenderer)

        binding.btnMode.setOnClickListener { cycleMode() }
        binding.btnModeSheet.setOnClickListener { cycleMode() }

        binding.btnZoomUltra.setOnClickListener {
            if (recording || useFront || !cameraController.hasUltrawide) return@setOnClickListener
            if (!ultraWide) {
                ultraWide = true
                updateZoomUi()
                bindCamera()
            }
        }

        binding.btnZoomMain.setOnClickListener {
            if (recording) return@setOnClickListener
            if (ultraWide) {
                ultraWide = false
                updateZoomUi()
                bindCamera()
            }
        }

        binding.btnRecord.setOnClickListener {
            if (recording) stopRecording() else startRecording()
        }

        binding.btnGallery.setOnClickListener { openLastVideo() }

        binding.btnUpdate.setOnClickListener {
            closeSettings()
            checkForUpdate()
        }

        binding.btnCalib.setOnClickListener { openSettings() }
        binding.btnCloseSettings.setOnClickListener { closeSettings() }
        binding.settingsScrim.setOnClickListener { closeSettings() }

        binding.btnZero.setOnClickListener {
            horizonSensor.calibrateZero()
            Toast.makeText(this, "Horizon dinolkan", Toast.LENGTH_SHORT).show()
        }

        binding.btnSwitch.setOnClickListener {
            if (recording) return@setOnClickListener
            useFront = !useFront
            horizonSensor.setFrontCamera(useFront)
            bindCamera()
        }

        binding.btnRot.setOnClickListener {
            if (recording) return@setOnClickListener
            manualRotationDeg = (manualRotationDeg + 90) % 360
            glRenderer?.manualRotationDeg = manualRotationDeg
            binding.btnRot.text = "$manualRotationDeg°"
        }

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    cameraController.zoomBy(detector.scaleFactor)
                    return true
                }
            }
        )
        val tapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    val view = binding.surfacePreview
                    cameraController.focusAt(e.x, e.y, view.width, view.height)
                    return true
                }
            }
        )
        binding.surfacePreview.setOnTouchListener { view, event ->
            scaleDetector.onTouchEvent(event)
            tapDetector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
            true
        }

        val latencyMs = (horizonSensor.latencyOffsetNs / 1_000_000L).toInt().coerceIn(0, 80)
        binding.seekLatency.max = 80
        binding.seekLatency.progress = latencyMs
        binding.seekLatency.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                horizonSensor.latencyOffsetNs = progress * 1_000_000L
                binding.tvLatencyLabel.text = "Latency Offset: $progress ms"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.tvLatencyLabel.text = "Latency Offset: $latencyMs ms"

        val initialResp = (horizonSensor.alpha * 100f).roundToInt().coerceIn(5, 100)
        binding.seekResp.max = 95
        binding.seekResp.progress = initialResp - 5
        binding.seekResp.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val responsiveness = progress + 5 // 5% .. 100%
                horizonSensor.alpha = responsiveness / 100f
                binding.tvRespLabel.text = "Responsiveness: $responsiveness%"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.tvRespLabel.text = "Responsiveness: $initialResp%"
    }

    private fun applyModeState(renderer: HorizonGlRenderer?) {
        horizonSensor.full360Lock = modeState == 0
        renderer?.lockEnabled = modeState != 2
        binding.btnMode.text = when (modeState) {
            0 -> "360° LOCK"
            1 -> "±45° LEVEL"
            else -> "LOCK OFF"
        }
        binding.btnModeSheet.text = when (modeState) {
            0 -> "360°"
            1 -> "±45°"
            else -> "OFF"
        }
    }

    private fun cycleMode() {
        modeState = (modeState + 1) % 3
        applyModeState(glRenderer)
    }

    private fun openSettings() {
        binding.settingsScrim.visibility = View.VISIBLE
        binding.panelCalib.visibility = View.VISIBLE
    }

    private fun closeSettings() {
        binding.settingsScrim.visibility = View.GONE
        binding.panelCalib.visibility = View.GONE
    }

    private fun updateZoomUi() {
        val showZoom = !useFront && cameraController.hasUltrawide
        binding.zoomBar.visibility = if (showZoom) View.VISIBLE else View.GONE
        styleZoomChip(binding.btnZoomUltra, showZoom && ultraWide)
        styleZoomChip(binding.btnZoomMain, !ultraWide)
    }

    private fun styleZoomChip(view: TextView, selected: Boolean) {
        view.setBackgroundResource(
            if (selected) R.drawable.bg_zoom_chip_selected else R.drawable.bg_zoom_chip_unselected
        )
        view.setTextColor(if (selected) Color.BLACK else Color.WHITE)
    }

    private fun openLastVideo() {
        if (recording) return
        try {
            val candidates = mutableListOf<Uri>()
            lastVideoUri?.let { candidates.add(it) }
            findLatestVideo()?.let { candidates.add(it) }
            val target = candidates.firstOrNull { uriExists(it) }
            if (target == null) {
                Toast.makeText(this, "Belum ada video", Toast.LENGTH_SHORT).show()
                return
            }
            lastVideoUri = target
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(target, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (t: Throwable) {
            Toast.makeText(this, "Gagal membuka video: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun uriExists(uri: Uri): Boolean = runCatching {
        contentResolver.query(uri, arrayOf(MediaStore.Video.Media._ID), null, null, null)
            ?.use { it.moveToFirst() } == true
    }.getOrDefault(false)

    private fun findLatestVideo(): Uri? {
        val isQ = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val collection = if (isQ) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val filters = if (isQ) {
            listOf(
                MediaStore.Video.Media.RELATIVE_PATH to "Movies/HorizonLockCam%",
                MediaStore.Video.Media.DISPLAY_NAME to "HLC_%"
            )
        } else {
            listOf(MediaStore.Video.Media.DATA to "%/Movies/HorizonLockCam/%")
        }
        for ((column, pattern) in filters) {
            var uri: Uri? = null
            runCatching {
                contentResolver.query(
                    collection,
                    arrayOf(MediaStore.Video.Media._ID),
                    "$column LIKE ?",
                    arrayOf(pattern),
                    "${MediaStore.Video.Media.DATE_ADDED} DESC"
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        uri = ContentUris.withAppendedId(collection, cursor.getLong(0))
                    }
                }
            }
            if (uri != null) return uri
        }
        return null
    }

    private fun loadSettings() {
        useFront = prefs.getBoolean(KEY_USE_FRONT, false)
        ultraWide = prefs.getBoolean(KEY_ULTRA_WIDE, false)
        val rotation = prefs.getInt(KEY_ROTATION, 0)
        manualRotationDeg = ((((rotation % 360) + 360) % 360) / 90) * 90
        modeState = prefs.getInt(KEY_MODE, 0).coerceIn(0, 2)
        horizonSensor.alpha = prefs.getInt(KEY_RESP, 25).coerceIn(5, 100) / 100f
        horizonSensor.latencyOffsetNs = prefs.getInt(KEY_LATENCY, 35).coerceIn(0, 80) * 1_000_000L
        horizonSensor.setZeroOffsetRad(prefs.getFloat(KEY_ZERO, 0f))
        cameraController.setZoom(prefs.getFloat(KEY_ZOOM, 1f).coerceAtLeast(1f))
        lastVideoUri = prefs.getString(KEY_LAST_URI, null)?.let { runCatching { Uri.parse(it) }.getOrNull() }
    }

    private fun saveSettings() {
        if (!::prefs.isInitialized || !::horizonSensor.isInitialized || !::cameraController.isInitialized) return
        prefs.edit()
            .putBoolean(KEY_USE_FRONT, useFront)
            .putBoolean(KEY_ULTRA_WIDE, ultraWide)
            .putFloat(KEY_ZOOM, cameraController.currentZoom())
            .putInt(KEY_ROTATION, manualRotationDeg)
            .putInt(KEY_MODE, modeState)
            .putFloat(KEY_ZERO, horizonSensor.getZeroOffsetRad())
            .putInt(KEY_LATENCY, (horizonSensor.latencyOffsetNs / 1_000_000L).toInt())
            .putInt(KEY_RESP, Math.round(horizonSensor.alpha * 100f).coerceIn(5, 100))
            .putString(KEY_LAST_URI, lastVideoUri?.toString())
            .apply()
    }

    private fun updateHud() {
        if (!::horizonSensor.isInitialized) return
        val roll = horizonSensor.latestRollDeg
        val modeLabel = when (modeState) {
            0 -> "LOCK 360°"
            1 -> "LEVEL ±45°"
            else -> "OFF"
        }
        binding.tvHud.text = String.format(Locale.US, "ROLL %+.1f°  ·  %s", roll, modeLabel)
        if (recording) {
            val elapsed = SystemClock.elapsedRealtime() - recordStartMs
            val min = (elapsed / 60000).toInt()
            val sec = ((elapsed / 1000) % 60).toInt()
            binding.tvTimer.text = String.format(Locale.US, "● %02d:%02d", min, sec)
        }
    }

    // ---------------------------------------------------------------- update

    private fun checkForUpdate() {
        if (updateBusy) return
        updateBusy = true
        binding.btnUpdate.isEnabled = false
        binding.btnUpdate.text = "CEK..."
        val currentVersion = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
        }.getOrDefault("1.0")
        AppUpdater.checkAndDownload(
            context = this,
            currentVersion = currentVersion,
            onProgress = { label ->
                binding.btnUpdate.text = label
            },
            onNoUpdate = { message ->
                finishUpdateCheck()
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            },
            onReady = { file ->
                finishUpdateCheck()
                pendingInstallFile = file
                if (!canInstallPackages()) {
                    Toast.makeText(
                        this,
                        "Izinkan pemasangan aplikasi dari HorizonLock Cam, lalu kembali ke aplikasi",
                        Toast.LENGTH_LONG
                    ).show()
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")
                        )
                    )
                } else {
                    pendingInstallFile = null
                    installApk(file)
                }
            },
            onError = { message ->
                finishUpdateCheck()
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        )
    }

    private fun finishUpdateCheck() {
        updateBusy = false
        binding.btnUpdate.isEnabled = true
        binding.btnUpdate.text = "UPDATE"
    }

    private fun canInstallPackages(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()
    }

    private fun installApk(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (t: Throwable) {
            Toast.makeText(this, "Gagal membuka pemasang: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------- recording

    private fun startRecording() {
        val renderer = glRenderer ?: return
        if (recording) return
        try {
            val landscape = manualRotationDeg == 90 || manualRotationDeg == 270
            val outWidth = if (landscape) REC_HEIGHT else REC_WIDTH
            val outHeight = if (landscape) REC_WIDTH else REC_HEIGHT
            val surface = videoRecorder.prepare(outWidth, outHeight)
            videoRecorder.start()
            renderer.setRecordingSurface(surface, outWidth, outHeight)
            recording = true
            recordStartMs = SystemClock.elapsedRealtime()
            binding.recordInner.setBackgroundResource(R.drawable.bg_record_inner_recording)
            binding.btnRecord.contentDescription = "Berhenti merekam"
            binding.tvTimer.visibility = View.VISIBLE
            binding.tvTimer.text = "● 00:00"
            binding.zoomBar.alpha = 0.4f
            binding.btnSwitch.isEnabled = false
            binding.btnSwitch.alpha = 0.4f
        } catch (t: Throwable) {
            recording = false
            glRenderer?.setRecordingSurface(null, 0, 0)
            runCatching { videoRecorder.abort() }
            Toast.makeText(this, "Gagal mulai merekam: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopRecording() {
        if (!recording) return
        recording = false
        glRenderer?.setRecordingSurface(null, 0, 0)
        val result = videoRecorder.stop()
        binding.recordInner.setBackgroundResource(R.drawable.bg_record_inner_idle)
        binding.btnRecord.contentDescription = "Mulai merekam"
        binding.tvTimer.visibility = View.GONE
        binding.zoomBar.alpha = 1f
        updateZoomUi()
        binding.btnSwitch.isEnabled = true
        binding.btnSwitch.alpha = 1f
        val message = when (result) {
            is VideoRecorder.StopResult.Saved -> {
                result.uri?.let { lastVideoUri = it }
                "Video tersimpan: ${result.location}"
            }
            is VideoRecorder.StopResult.Failed -> "Gagal menyimpan video: ${result.reason}"
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val REC_WIDTH = 1080
        private const val REC_HEIGHT = 1920
        private const val PREFS_NAME = "horizon_settings"
        private const val KEY_USE_FRONT = "use_front"
        private const val KEY_ULTRA_WIDE = "ultra_wide"
        private const val KEY_ZOOM = "zoom"
        private const val KEY_ROTATION = "rotation_deg"
        private const val KEY_MODE = "mode_state"
        private const val KEY_ZERO = "zero_offset_rad"
        private const val KEY_LATENCY = "latency_ms"
        private const val KEY_RESP = "responsiveness"
        private const val KEY_LAST_URI = "last_video_uri"
    }
}
