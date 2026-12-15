package com.horizonlock.cam

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.horizonlock.cam.camera.CameraController
import com.horizonlock.cam.databinding.ActivityMainBinding
import com.horizonlock.cam.gl.HorizonGlRenderer
import com.horizonlock.cam.sensor.HorizonSensor
import com.horizonlock.cam.video.VideoRecorder
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var horizonSensor: HorizonSensor
    private lateinit var cameraController: CameraController
    private lateinit var videoRecorder: VideoRecorder

    private var glRenderer: HorizonGlRenderer? = null
    private var cameraTexture: SurfaceTexture? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private var recording = false
    private var recordStartMs = 0L
    private var modeState = 0 // 0 = LOCK 360, 1 = LEVEL 45, 2 = OFF
    private var ultraWide = false
    private var useFront = false
    private var manualRotationDeg = 0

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

        val sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        horizonSensor = HorizonSensor(sensorManager)
        cameraController = CameraController(this, this)
        videoRecorder = VideoRecorder(this)

        setupUiControls()

        if (hasAllPermissions()) {
            setupPipeline()
        } else {
            permissionLauncher.launch(requiredPermissions().toTypedArray())
        }
    }

    override fun onResume() {
        super.onResume()
        if (::horizonSensor.isInitialized) {
            horizonSensor.start()
            uiHandler.post(hudRunnable)
        }
    }

    override fun onPause() {
        if (recording) stopRecording()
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
            binding.btnLens.isEnabled = !useFront && cameraController.hasUltrawide && !recording
            binding.btnLens.text = when {
                useFront -> "-"
                ultraWide -> "0.6x"
                else -> "1.0x"
            }
            binding.btnSwitch.text = if (useFront) "BELAKANG" else "DEPAN"
        }
    }

    // ---------------------------------------------------------------- UI

    private fun setupUiControls() {
        binding.btnMode.setOnClickListener {
            val renderer = glRenderer ?: return@setOnClickListener
            modeState = (modeState + 1) % 3
            when (modeState) {
                0 -> {
                    renderer.lockEnabled = true
                    horizonSensor.full360Lock = true
                    binding.btnMode.text = "LOCK: 360°"
                }
                1 -> {
                    renderer.lockEnabled = true
                    horizonSensor.full360Lock = false
                    binding.btnMode.text = "LEVEL: ±45°"
                }
                else -> {
                    renderer.lockEnabled = false
                    binding.btnMode.text = "LOCK: OFF"
                }
            }
        }

        binding.btnLens.setOnClickListener {
            if (recording) return@setOnClickListener
            if (!cameraController.hasUltrawide) {
                Toast.makeText(this, "Lensa ultrawide tidak terdeteksi di HP ini", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ultraWide = !ultraWide
            binding.btnLens.text = if (ultraWide) "0.6x" else "1.0x"
            bindCamera()
        }

        binding.btnRecord.setOnClickListener {
            if (recording) stopRecording() else startRecording()
        }

        binding.btnCalib.setOnClickListener {
            binding.panelCalib.visibility =
                if (binding.panelCalib.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        binding.btnZero.setOnClickListener {
            horizonSensor.calibrateZero()
            Toast.makeText(this, "Horizon dinolkan", Toast.LENGTH_SHORT).show()
        }

        binding.btnSwitch.setOnClickListener {
            if (recording) return@setOnClickListener
            useFront = !useFront
            binding.btnSwitch.text = if (useFront) "BELAKANG" else "DEPAN"
            horizonSensor.setFrontCamera(useFront)
            bindCamera()
        }

        binding.btnRot.setOnClickListener {
            if (recording) return@setOnClickListener
            manualRotationDeg = (manualRotationDeg + 90) % 360
            glRenderer?.manualRotationDeg = manualRotationDeg
            binding.btnRot.text = "OUT $manualRotationDeg°"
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

        binding.seekLatency.max = 80
        binding.seekLatency.progress = 35
        binding.seekLatency.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                horizonSensor.latencyOffsetNs = progress * 1_000_000L
                binding.tvLatencyLabel.text = "Latency Offset: $progress ms"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.tvLatencyLabel.text = "Latency Offset: 35 ms"

        binding.seekResp.max = 95
        binding.seekResp.progress = 20
        binding.seekResp.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val responsiveness = progress + 5 // 5% .. 100%
                horizonSensor.alpha = responsiveness / 100f
                binding.tvRespLabel.text = "Responsiveness: $responsiveness%"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.tvRespLabel.text = "Responsiveness: 25%"
    }

    private fun updateHud() {
        if (!::horizonSensor.isInitialized) return
        val roll = horizonSensor.latestRollDeg
        val modeLabel = when (modeState) {
            0 -> "LOCK 360°"
            1 -> "LEVEL ±45°"
            else -> "OFF"
        }
        binding.tvHud.text = String.format(Locale.US, "ROLL %+6.1f°  |  %s", roll, modeLabel)
        if (recording) {
            val elapsed = SystemClock.elapsedRealtime() - recordStartMs
            val min = (elapsed / 60000).toInt()
            val sec = ((elapsed / 1000) % 60).toInt()
            binding.tvTimer.text = String.format(Locale.US, "REC %02d:%02d", min, sec)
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
            renderer.setRecordingSurface(surface, outWidth, outHeight)
            videoRecorder.start()
            recording = true
            recordStartMs = SystemClock.elapsedRealtime()
            binding.btnRecord.text = "STOP"
            binding.btnRecord.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#212121"))
            binding.tvTimer.visibility = View.VISIBLE
            binding.tvTimer.text = "REC 00:00"
            binding.btnLens.isEnabled = false
            binding.btnSwitch.isEnabled = false
            binding.btnRot.isEnabled = false
        } catch (t: Throwable) {
            recording = false
            glRenderer?.setRecordingSurface(null, 0, 0)
            runCatching { videoRecorder.stop() }
            Toast.makeText(this, "Gagal mulai merekam: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopRecording() {
        if (!recording) return
        recording = false
        glRenderer?.setRecordingSurface(null, 0, 0)
        val saved = videoRecorder.stop()
        binding.btnRecord.text = "REC"
        binding.btnRecord.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#D32F2F"))
        binding.tvTimer.visibility = View.GONE
        binding.btnLens.isEnabled = !useFront && cameraController.hasUltrawide
        binding.btnSwitch.isEnabled = true
        binding.btnRot.isEnabled = true
        val message = if (saved != null) "Video tersimpan: $saved" else "Rekaman terlalu singkat"
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val REC_WIDTH = 1080
        private const val REC_HEIGHT = 1920
    }
}
