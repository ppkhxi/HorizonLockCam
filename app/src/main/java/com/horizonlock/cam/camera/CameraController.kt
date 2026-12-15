package com.horizonlock.cam.camera

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Size
import android.view.Display
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.DisplayOrientedMeteringPointFactory
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.TimeUnit
import kotlin.math.atan2

/**
 * CameraX + Camera2Interop: turns off built-in EIS/OIS so it does not fight the
 * gyro rotation, feeds a SurfaceTexture owned by the GL renderer, can switch
 * between the main wide lens (1.0x), the ultrawide lens (0.6x) and the front
 * camera, and handles pinch zoom and tap-to-focus.
 */
class CameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner
) {
    private var cameraProvider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var camera: Camera? = null
    private var widestCameraId: String? = null
    private var zoomRatio = 1f
    private var pendingZoom = 1f

    var hasUltrawide: Boolean = false
        private set

    @SuppressLint("UnsafeOptInUsageError")
    fun bind(
        surfaceTexture: SurfaceTexture,
        useUltrawide: Boolean,
        useFront: Boolean = false,
        onResolution: (Int, Int) -> Unit = { _, _ -> },
        onDone: (Boolean) -> Unit
    ) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                discoverBackCameras(provider)
                bindInternal(provider, surfaceTexture, useUltrawide, useFront, onResolution)
                onDone(true)
            } catch (t: Throwable) {
                onDone(false)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun bindInternal(
        provider: ProcessCameraProvider,
        surfaceTexture: SurfaceTexture,
        useUltrawide: Boolean,
        useFront: Boolean,
        onResolution: (Int, Int) -> Unit
    ) {
        provider.unbindAll()
        zoomRatio = pendingZoom.coerceAtLeast(1f)

        var selector: CameraSelector = if (useFront) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }
        val wideId = widestCameraId
        if (!useFront && useUltrawide && hasUltrawide && wideId != null) {
            val ultraSelector = CameraSelector.Builder()
                .addCameraFilter { infos ->
                    infos.filter { info ->
                        runCatching { Camera2CameraInfo.from(info).cameraId == wideId }.getOrDefault(false)
                    }
                }
                .build()
            val matched = runCatching { ultraSelector.filter(provider.availableCameraInfos) }.getOrNull()
            if (!matched.isNullOrEmpty()) selector = ultraSelector
        }

        val builder = Preview.Builder().setResolutionSelector(
            ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1080, 1920),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    )
                )
                .build()
        )
        Camera2Interop.Extender(builder)
            .setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
            .setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )

        val newPreview = builder.build()
        val mainExecutor = ContextCompat.getMainExecutor(context)
        newPreview.setSurfaceProvider(mainExecutor) { request ->
            val res = request.resolution
            onResolution(res.width, res.height)
            surfaceTexture.setDefaultBufferSize(res.width, res.height)
            val surface = Surface(surfaceTexture)
            request.provideSurface(surface, mainExecutor) { _ ->
                surface.release()
            }
        }

        camera = provider.bindToLifecycle(lifecycleOwner, selector, newPreview)
        preview = newPreview
        applyZoom(camera)
    }

    /** Digital zoom through CameraX. [scaleFactor] > 1 zooms in, < 1 zooms out. */
    fun zoomBy(scaleFactor: Float) {
        val cam = camera ?: return
        val maxRatio = cam.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f
        zoomRatio = (zoomRatio * scaleFactor).coerceIn(1f, maxRatio.coerceAtLeast(1f))
        pendingZoom = zoomRatio
        cam.cameraControl.setZoomRatio(zoomRatio)
    }

    fun currentZoom(): Float = zoomRatio

    /** Restore a saved zoom ratio. It is applied now, or when the camera is next bound. */
    fun setZoom(ratio: Float) {
        pendingZoom = ratio.coerceAtLeast(1f)
        val cam = camera ?: return
        zoomRatio = pendingZoom
        applyZoom(cam)
    }

    private fun applyZoom(cam: Camera?) {
        val target = cam ?: return
        val state = target.cameraInfo.zoomState.value
        zoomRatio = if (state != null) {
            pendingZoom.coerceIn(1f, state.maxZoomRatio.coerceAtLeast(1f))
        } else {
            pendingZoom.coerceAtLeast(1f)
        }
        runCatching { target.cameraControl.setZoomRatio(zoomRatio) }
    }

    /** Tap-to-focus at view coordinates (pixels inside the preview view). */
    fun focusAt(x: Float, y: Float, viewWidth: Int, viewHeight: Int) {
        val cam = camera ?: return
        if (viewWidth <= 0 || viewHeight <= 0) return
        val display = currentDisplay() ?: return
        val factory = DisplayOrientedMeteringPointFactory(
            display,
            cam.cameraInfo,
            viewWidth.toFloat(),
            viewHeight.toFloat()
        )
        val point = factory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        runCatching { cam.cameraControl.startFocusAndMetering(action) }
    }

    private fun currentDisplay(): Display? {
        val activity = context as? Activity ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay
        }
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun discoverBackCameras(provider: ProcessCameraProvider) {
        val mainInfo = runCatching {
            CameraSelector.DEFAULT_BACK_CAMERA.filter(provider.availableCameraInfos).firstOrNull()
        }.getOrNull()
        val mainId = mainInfo?.let {
            runCatching { Camera2CameraInfo.from(it).cameraId }.getOrNull()
        }

        var widestId: String? = null
        var widestFov = 0f
        var mainFov = 0f

        for (info in provider.availableCameraInfos) {
            val c2 = runCatching { Camera2CameraInfo.from(info) }.getOrNull() ?: continue
            val facing = c2.getCameraCharacteristic(CameraCharacteristics.LENS_FACING) ?: continue
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            val focals = c2.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
            ) ?: continue
            val focal = focals.minOrNull() ?: continue
            val sensorSize = runCatching {
                c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            }.getOrNull() ?: continue
            if (sensorSize.width <= 0f || sensorSize.height <= 0f || focal <= 0f) continue

            // Horizontal field of view (radians).
            val fov = 2f * atan2(sensorSize.width / 2f, focal)
            val camId = runCatching { c2.cameraId }.getOrNull() ?: continue

            if (camId == mainId) mainFov = fov
            if (fov > widestFov) {
                widestFov = fov
                widestId = camId
            }
        }

        if (mainFov <= 0f) mainFov = widestFov
        val minimumExtraFov = mainFov * 1.15f
        hasUltrawide = widestId != null && widestId != mainId && widestFov >= minimumExtraFov
        widestCameraId = if (hasUltrawide) widestId else null
    }

    fun unbind() {
        cameraProvider?.unbindAll()
        preview = null
        camera = null
    }
}
