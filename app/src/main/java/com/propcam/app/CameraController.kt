package com.propcam.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface

/**
 * Opens Front + Back cameras simultaneously if supported by CameraManager.concurrentCameraIds;
 * otherwise falls back cleanly to Single Camera mode.
 */
class CameraController(context: Context) {

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val camThread = HandlerThread("PropCamCamera").apply { start() }
    private val camHandler = Handler(camThread.looper)

    private var backDevice: CameraDevice? = null
    private var frontDevice: CameraDevice? = null
    private var backSession: CameraCaptureSession? = null
    private var frontSession: CameraCaptureSession? = null

    var backId: String? = null
        private set
    var frontId: String? = null
        private set
    var supportsConcurrent = false
        private set

    init {
        discoverCameras()
    }

    private fun discoverCameras() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            for (combo in manager.concurrentCameraIds) {
                var b: String? = null
                var f: String? = null
                for (id in combo) {
                    val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                    if (facing == CameraCharacteristics.LENS_FACING_BACK && b == null) b = id
                    if (facing == CameraCharacteristics.LENS_FACING_FRONT && f == null) f = id
                }
                if (b != null && f != null) {
                    backId = b
                    frontId = f
                    supportsConcurrent = true
                    return
                }
            }
        }
        // Fallback: pick default back & front individually
        for (id in manager.cameraIdList) {
            val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK && backId == null) backId = id
            if (facing == CameraCharacteristics.LENS_FACING_FRONT && frontId == null) frontId = id
        }
    }

    fun sensorOrientation(cameraId: String?, fallback: Int): Int {
        if (cameraId == null) return fallback
        return manager.getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: fallback
    }

    @SuppressLint("MissingPermission")
    fun start(
        backTex: SurfaceTexture,
        frontTex: SurfaceTexture,
        preferFrontOnly: Boolean,
        onStatus: (dualActive: Boolean, message: String) -> Unit
    ) {
        close()
        if (supportsConcurrent && backId != null && frontId != null) {
            openSingle(backId!!, Surface(backTex), isBack = true) { backOk ->
                if (!backOk) {
                    onStatus(false, "Back camera open failed")
                    return@openSingle
                }
                openSingle(frontId!!, Surface(frontTex), isBack = false) { frontOk ->
                    if (frontOk) {
                        onStatus(true, "DUAL CAM")
                    } else {
                        onStatus(false, "SINGLE CAM (HAL blocked 2nd)")
                    }
                }
            }
        } else {
            val targetId = if (preferFrontOnly && frontId != null) frontId else backId
            val targetTex = if (preferFrontOnly && frontId != null) frontTex else backTex
            if (targetId != null) {
                openSingle(targetId, Surface(targetTex), isBack = !preferFrontOnly) { ok ->
                    val label = if (ok) "SINGLE CAM (No OEM Dual API)" else "Camera error"
                    onStatus(false, label)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openSingle(id: String, surface: Surface, isBack: Boolean, onDone: (Boolean) -> Unit) {
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (isBack) backDevice = camera else frontDevice = camera
                    startRepeating(camera, surface, isBack, onDone)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    onDone(false)
                }
            }, camHandler)
        } catch (_: Exception) {
            onDone(false)
        }
    }

    private fun startRepeating(camera: CameraDevice, surface: Surface, isBack: Boolean, onDone: (Boolean) -> Unit) {
        try {
            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(surface)),
                { r -> camHandler.post(r) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (isBack) backSession = session else frontSession = session
                        runCatching { session.setRepeatingRequest(req.build(), null, camHandler) }
                        onDone(true)
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onDone(false)
                    }
                }
            )
            camera.createCaptureSession(cfg)
        } catch (_: Exception) {
            onDone(false)
        }
    }

    fun close() {
        runCatching { backSession?.close() }
        runCatching { frontSession?.close() }
        runCatching { backDevice?.close() }
        runCatching { frontDevice?.close() }
        backSession = null
        frontSession = null
        backDevice = null
        frontDevice = null
    }

    fun release() {
        close()
        camThread.quitSafely()
    }
}
