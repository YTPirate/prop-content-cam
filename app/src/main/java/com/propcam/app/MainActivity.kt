package com.propcam.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var previewSurface: SurfaceView
    private lateinit var txtModeBadge: TextView
    private lateinit var txtTimer: TextView
    private lateinit var txtClips: TextView
    private lateinit var txtStatus: TextView
    private lateinit var btnSwap: Button
    private lateinit var btn10m: Button
    private lateinit var btn15m: Button
    private lateinit var btn20m: Button
    private lateinit var btn720p: Button
    private lateinit var btn1080p: Button
    private lateinit var btnDim: Button
    private lateinit var btnRecord: Button
    private lateinit var dimOverlay: View

    private lateinit var renderer: GlPipRenderer
    private lateinit var cameraController: CameraController
    private lateinit var chunkRecorder: ChunkRecorder

    private val uiHandler = Handler(Looper.getMainLooper())

    private var chunkMinutes = 15
    private var videoW = 720
    private var videoH = 1280
    private var videoBitrate = 1_500_000 // ~180 MB per 15 min

    private var isRecording = false
    private var isDualActive = false
    private var singleCamFront = false
    private var chunkElapsedSec = 0
    private var savedClips = 0

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isRecording) return
            chunkElapsedSec++
            updateTimerText()
            if (chunkElapsedSec >= chunkMinutes * 60) {
                rolloverChunk()
            } else {
                uiHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.CAMERA] == true &&
            results[Manifest.permission.RECORD_AUDIO] == true
        ) {
            bootCameraPipeline()
        } else {
            txtStatus.text = "Camera + Mic permission required"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewSurface = findViewById(R.id.previewSurface)
        txtModeBadge = findViewById(R.id.txtModeBadge)
        txtTimer = findViewById(R.id.txtTimer)
        txtClips = findViewById(R.id.txtClips)
        txtStatus = findViewById(R.id.txtStatus)
        btnSwap = findViewById(R.id.btnSwap)
        btn10m = findViewById(R.id.btn10m)
        btn15m = findViewById(R.id.btn15m)
        btn20m = findViewById(R.id.btn20m)
        btn720p = findViewById(R.id.btn720p)
        btn1080p = findViewById(R.id.btn1080p)
        btnDim = findViewById(R.id.btnDim)
        btnRecord = findViewById(R.id.btnRecord)
        dimOverlay = findViewById(R.id.dimOverlay)

        renderer = GlPipRenderer()
        cameraController = CameraController(this)
        chunkRecorder = ChunkRecorder(this)

        previewSurface.holder.addCallback(this)

        btn10m.setOnClickListener { selectDuration(10) }
        btn15m.setOnClickListener { selectDuration(15) }
        btn20m.setOnClickListener { selectDuration(20) }

        btn720p.setOnClickListener { selectQuality(720, 1280, 1_500_000) }
        btn1080p.setOnClickListener { selectQuality(1080, 1920, 2_500_000) }

        btnSwap.setOnClickListener {
            if (isDualActive) {
                renderer.swapped = !renderer.swapped
            } else if (!isRecording) {
                singleCamFront = !singleCamFront
                renderer.swapped = singleCamFront
                val bt = renderer.backSurfaceTexture ?: return@setOnClickListener
                val ft = renderer.frontSurfaceTexture ?: return@setOnClickListener
                cameraController.start(bt, ft, singleCamFront) { dual, msg ->
                    runOnUiThread {
                        isDualActive = dual
                        renderer.dualEnabled = dual
                        txtModeBadge.text = msg
                    }
                }
            }
        }

        btnDim.setOnClickListener { setScreenDim(true) }
        dimOverlay.setOnClickListener { setScreenDim(false) }

        btnRecord.setOnClickListener {
            if (isRecording) stopRecording() else startRecording()
        }

        requestPermissionsAndStart()
    }

    private fun requestPermissionsAndStart() {
        val needed = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            bootCameraPipeline()
        } else {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    private fun bootCameraPipeline() {
        val backDeg = cameraController.sensorOrientation(cameraController.backId, 90)
        val frontDeg = cameraController.sensorOrientation(cameraController.frontId, 270)
        renderer.init(backDeg, frontDeg) { backTex, frontTex ->
            cameraController.start(backTex, frontTex, preferFrontOnly = false) { dual, msg ->
                runOnUiThread {
                    isDualActive = dual
                    renderer.dualEnabled = dual
                    txtModeBadge.text = msg
                }
            }
        }
    }

    private fun startRecording() {
        try {
            val svcIntent = Intent(this, RecordingService::class.java)
            ContextCompat.startForegroundService(this, svcIntent)

            val encSurface = chunkRecorder.startChunk(videoW, videoH, videoBitrate)
            renderer.setEncoderSurface(encSurface, videoW, videoH)

            isRecording = true
            chunkElapsedSec = 0
            setControlsEnabled(false)
            btnRecord.text = "STOP REC"
            btnRecord.setBackgroundColor(Color.parseColor("#B71C1C"))
            txtStatus.text = "Recording HEVC · Auto-save every ${chunkMinutes}m"
            updateTimerText()
            uiHandler.postDelayed(tickRunnable, 1000L)
        } catch (e: Exception) {
            txtStatus.text = "Rec error: ${e.message}"
        }
    }

    private fun rolloverChunk() {
        if (!isRecording) return
        renderer.setEncoderSurface(null, videoW, videoH)
        if (chunkRecorder.stopChunk()) {
            savedClips++
            txtClips.text = "Clips: $savedClips"
        }
        try {
            val nextSurface = chunkRecorder.startChunk(videoW, videoH, videoBitrate)
            renderer.setEncoderSurface(nextSurface, videoW, videoH)
            chunkElapsedSec = 0
            updateTimerText()
            txtStatus.text = "Saved clip #$savedClips · Recording next ${chunkMinutes}m..."
            uiHandler.postDelayed(tickRunnable, 1000L)
        } catch (e: Exception) {
            stopRecording()
            txtStatus.text = "Rollover failed: ${e.message}"
        }
    }

    private fun stopRecording() {
        isRecording = false
        uiHandler.removeCallbacks(tickRunnable)
        renderer.setEncoderSurface(null, videoW, videoH)
        if (chunkRecorder.stopChunk()) {
            savedClips++
            txtClips.text = "Clips: $savedClips"
        }
        startService(Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_STOP
        })
        setControlsEnabled(true)
        btnRecord.text = "START REC"
        btnRecord.setBackgroundColor(Color.parseColor("#D32F2F"))
        txtStatus.text = "Saved to DCIM/PropCam · Ready"
        chunkElapsedSec = 0
        updateTimerText()
    }

    private fun selectDuration(mins: Int) {
        if (isRecording) return
        chunkMinutes = mins
        btn10m.setBackgroundColor(if (mins == 10) Color.parseColor("#1E88E5") else Color.parseColor("#2A2A2A"))
        btn15m.setBackgroundColor(if (mins == 15) Color.parseColor("#1E88E5") else Color.parseColor("#2A2A2A"))
        btn20m.setBackgroundColor(if (mins == 20) Color.parseColor("#1E88E5") else Color.parseColor("#2A2A2A"))
        updateTimerText()
    }

    private fun selectQuality(w: Int, h: Int, bitrate: Int) {
        if (isRecording) return
        videoW = w
        videoH = h
        videoBitrate = bitrate
        btn720p.setBackgroundColor(if (w == 720) Color.parseColor("#1E88E5") else Color.parseColor("#2A2A2A"))
        btn1080p.setBackgroundColor(if (w == 1080) Color.parseColor("#1E88E5") else Color.parseColor("#2A2A2A"))
    }

    private fun setControlsEnabled(enabled: Boolean) {
        btn10m.isEnabled = enabled
        btn15m.isEnabled = enabled
        btn20m.isEnabled = enabled
        btn720p.isEnabled = enabled
        btn1080p.isEnabled = enabled
    }

    private fun setScreenDim(dim: Boolean) {
        dimOverlay.visibility = if (dim) View.VISIBLE else View.GONE
        val lp = window.attributes
        lp.screenBrightness = if (dim) 0.01f else -1f
        window.attributes = lp
    }

    private fun updateTimerText() {
        val m = chunkElapsedSec / 60
        val s = chunkElapsedSec % 60
        txtTimer.text = String.format("%02d:%02d / %02d:00", m, s, chunkMinutes)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        renderer.setPreviewSurface(holder.surface, previewSurface.width, previewSurface.height)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        renderer.setPreviewSurface(holder.surface, width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        renderer.setPreviewSurface(null, 0, 0)
    }

    override fun onDestroy() {
        if (isRecording) stopRecording()
        cameraController.release()
        renderer.release()
        super.onDestroy()
    }
}
