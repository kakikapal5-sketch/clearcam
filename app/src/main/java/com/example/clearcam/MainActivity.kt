package com.example.clearcam

import android.Manifest
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.CamcorderProfile
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {

    private lateinit var textureView: TextureView
    private lateinit var recordButton: Button

    @Volatile private var cameraDevice: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var pipeline: GlPipeline? = null
    private var recorder: MediaRecorder? = null
    private var recording = false
    private var outputFile: File? = null

    @Volatile private var active = false
    @Volatile private var opening = false
    private var askedPermission = false

    private var cameraId = ""
    private var sensorOrientation = 90
    private var frameW = 1280
    private var frameH = 720
    private var videoBitRate = 10_000_000
    private var videoFps = 30

    private lateinit var bgThread: HandlerThread
    private lateinit var bgHandler: Handler
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bgThread = HandlerThread("camera").also { it.start() }
        bgHandler = Handler(bgThread.looper)

        textureView = TextureView(this)
        recordButton = Button(this).apply {
            text = "REC"
            setOnClickListener { toggleRecording() }
        }
        val root = FrameLayout(this)
        root.addView(textureView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(
            recordButton,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = 96 }
        )
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        active = true
        if (!hasPermissions()) {
            if (!askedPermission) {
                askedPermission = true
                requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
            }
            return
        }
        startWhenReady()
    }

    override fun onPause() {
        active = false
        if (recording) stopRecording()
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        pipeline?.release()
        pipeline = null
        super.onPause()
    }

    override fun onDestroy() {
        bgThread.quitSafely()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        askedPermission = false
        if (!hasPermissions()) { toast("Izin kamera dan mikrofon diperlukan"); finish() }
    }

    private fun hasPermissions() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startWhenReady() {
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { openCamera() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                pipeline?.setPreviewSize(w, h)
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        if (textureView.isAvailable) openCamera()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!active || opening || cameraDevice != null) return
        try {
            val mgr = getSystemService(CAMERA_SERVICE) as CameraManager
            val ids = mgr.cameraIdList
            if (ids.isEmpty()) { toast("Perangkat tidak punya kamera"); return }
            cameraId = ids.firstOrNull {
                mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: ids.first()
            val chars = mgr.getCameraCharacteristics(cameraId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            chooseVideoConfig(chars)

            opening = true
            mgr.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    opening = false
                    if (!active) { camera.close(); return }
                    cameraDevice = camera
                    startSession()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    opening = false
                    camera.close(); cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    opening = false
                    camera.close(); cameraDevice = null
                    toast("Kamera error: $error")
                }
            }, bgHandler)
        } catch (e: Exception) {
            opening = false
            Log.e(TAG, "openCamera gagal", e)
            toast("Gagal membuka kamera: ${e.message}")
        }
    }

    private fun chooseVideoConfig(chars: CameraCharacteristics) {
        val id = cameraId.toIntOrNull() ?: 0
        val q = intArrayOf(
            CamcorderProfile.QUALITY_1080P, CamcorderProfile.QUALITY_720P,
            CamcorderProfile.QUALITY_HIGH, CamcorderProfile.QUALITY_LOW
        ).firstOrNull { CamcorderProfile.hasProfile(id, it) }
        val prof: CamcorderProfile? = q?.let { CamcorderProfile.get(id, it) }
        var w = prof?.videoFrameWidth ?: 1280
        var h = prof?.videoFrameHeight ?: 720
        videoBitRate = prof?.videoBitRate ?: 10_000_000
        videoFps = prof?.videoFrameRate ?: 30

        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java)
        if (sizes != null && sizes.none { it.width == w && it.height == h }) {
            val fit = sizes.filter { it.width <= 1920 && it.height <= 1080 }
            val best = fit.filter { it.width * 9 == it.height * 16 }.maxByOrNull { it.width * it.height }
                ?: fit.maxByOrNull { it.width * it.height }
            if (best != null) { w = best.width; h = best.height }
        }
        frameW = w; frameH = h
    }

    private fun startSession() {
        val cam = cameraDevice ?: return
        try {
            val st = textureView.surfaceTexture ?: throw IllegalStateException("TextureView belum siap")
            val p = GlPipeline(frameW, frameH, sensorOrientation)
            val camSurface = p.start(Surface(st), textureView.width, textureView.height)
            pipeline = p
            if (!active) { p.release(); pipeline = null; return }

            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply { addTarget(camSurface) }
            @Suppress("DEPRECATION")
            cam.createCaptureSession(listOf(camSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!active || cameraDevice == null) { s.close(); return }
                    session = s
                    try { s.setRepeatingRequest(req.build(), null, bgHandler) }
                    catch (e: Exception) { Log.e(TAG, "setRepeatingRequest gagal", e) }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { toast("Gagal menyiapkan kamera") }
            }, bgHandler)
        } catch (e: Exception) {
            Log.e(TAG, "startSession gagal", e)
            toast("Gagal memulai pratinjau: ${e.message}")
        }
    }

    private fun toggleRecording() {
        if (recording) stopRecording() else startRecording()
    }

    private fun buildRecorder(): MediaRecorder {
        val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        val file = File(dir, "clearcam_${System.currentTimeMillis()}.mp4").also { outputFile = it }
        return (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()).apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(file.absolutePath)
            setVideoEncodingBitRate(videoBitRate)
            setVideoFrameRate(videoFps)
            setVideoSize(frameW, frameH)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setOrientationHint(sensorOrientation)
            prepare()
        }
    }

    private fun startRecording() {
        val p = pipeline
        if (p == null) { toast("Kamera belum siap"); return }
        var r: MediaRecorder? = null
        try {
            r = buildRecorder()
            r.start()
            p.setRecorder(r.surface)
            recorder = r
            recording = true
            recordButton.text = "STOP"
        } catch (e: Exception) {
            Log.e(TAG, "startRecording gagal", e)
            p.setRecorder(null)
            try { r?.release() } catch (_: Exception) {}
            recorder = null
            outputFile?.delete()
            toast("Gagal mulai rekam: ${e.message}")
        }
    }

    private fun stopRecording() {
        recording = false
        pipeline?.setRecorder(null)
        var ok = true
        try { recorder?.stop() } catch (_: RuntimeException) { ok = false }
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        recordButton.text = "REC"

        val file = outputFile
        if (ok && file != null && file.exists() && file.length() > 0) saveToGallery(file)
        else { file?.delete(); toast("Rekaman terlalu pendek, tidak disimpan") }
    }

    private fun saveToGallery(file: File) {
        if (Build.VERSION.SDK_INT < 29) {
            toast("Tersimpan: ${file.absolutePath}")
            return
        }
        val appCtx = applicationContext
        Thread {
            try {
                copyToMediaStore(appCtx, file)
                file.delete()
                toast("Tersimpan di Galeri: Movies/ClearCam")
            } catch (e: Exception) {
                Log.e(TAG, "saveToGallery gagal", e)
                toast("Gagal ke Galeri, file ada di: ${file.absolutePath}")
            }
        }.start()
    }

    @TargetApi(29)
    private fun copyToMediaStore(ctx: android.content.Context, file: File) {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ClearCam")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore menolak insert")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("Tidak bisa menulis")
            out.use { o -> file.inputStream().use { it.copyTo(o) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun toast(msg: String) {
        val appCtx = applicationContext
        mainHandler.post { Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show() }
    }

    companion object { private const val TAG = "ClearCam" }
}
