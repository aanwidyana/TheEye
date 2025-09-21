package com.project.theeye

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.animation.Animation
import android.view.animation.AnimationUtils
import android.view.animation.ScaleAnimation
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var cameraPreview: PreviewView
    private lateinit var leftPupil: View
    private lateinit var rightPupil: View
    private lateinit var leftEyeContainer: View
    private lateinit var rightEyeContainer: View
    private lateinit var permissionStatus: TextView

    // Animasi
    private lateinit var blinkAnimation: Animation
    private lateinit var scaleAnimation: ScaleAnimation
    private var lastBlinkTime = 0L
    private val blinkInterval = 3000L // 3 detik

    // Kamera
    private var cameraPermissionGranted = false
    private var cameraProvider: ProcessCameraProvider? = null
    private var isFrontCamera = true
    private lateinit var analyzerExecutor: ExecutorService

    // Batas gerak pupil (diturunkan dari ukuran riil view)
    private var metricsReady = false
    private var leftMaxMoveX = 0f
    private var leftMaxMoveY = 0f
    private var rightMaxMoveX = 0f
    private var rightMaxMoveY = 0f

    // Cooldown anim zoom
    private var lastZoomTime = 0L
    private val zoomInterval = 5000L // 5 detik
    // ===== Random Wink =====
    private var lastWinkTime = 0L
    private val winkCooldownMs = 3500L   // minimal jeda antar wink
    private val winkChancePercent = 10   // 0..100, peluang wink saat dicek

    // ===== Idle Movement (mikrosakkade) =====
    private var lastFaceSeenAt = 0L
    private var lastXR = 0f
    private var lastYR = 0f
    private var idleOffsetX = 0f
    private var idleOffsetY = 0f
    private var isIdleMoving = false

    private val idleThresholdMs = 2500L     // kalau tidak ada perubahan signifikan selama ini → idle
    private val idleMoveIntervalMs = 450L   // seberapa sering mikrosakkade
    private val idleMaxOffset = 0.20f       // batas offset idle di rasio (±0.20 dari pusat)

    // ===== Follow Touch Mode =====
    private var followTouchActive = false
    private var touchTargetXR = 0f
    private var touchTargetYR = 0f
    private var displayXR = 0f  // posisi yang sedang ditampilkan (untuk smoothing)
    private var displayYR = 0f
    private val touchLerpAlpha = 0.25f  // 0..1 (semakin besar, makin cepat mengikuti)
    private var touchFollowRunnable: Runnable? = null

    // ===== Eye-Drag Mode (drag langsung di area mata) =====
    private enum class EyeDrag { NONE, LEFT, RIGHT }
    private var eyeDragMode = EyeDrag.NONE
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastTouchT = 0L
    private var velX = 0f
    private var velY = 0f

    // Physics bounce
    private var bounceRunnableLeft: Runnable? = null
    private var bounceRunnableRight: Runnable? = null
    private var isBouncingLeft = false
    private var isBouncingRight = false

    // Spring-damper params (boleh di-tune)
    private val springK = 30f       // kekuatan pegas menuju pusat
    private val damping = 0.8f     // redaman per step (0.7..0.95)
    private val dtMs = 16L          // ~60 FPS

    // ===== SFX Boing =====
    private var soundPool: android.media.SoundPool? = null
    private var boingId: Int = 0
    private var sfxLoaded = false

    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var idleRunnable: Runnable? = null

    private companion object {
        private const val CAMERA_PERMISSION_REQUEST_CODE = 100
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cameraPreview = findViewById(R.id.cameraPreview)
        leftPupil = findViewById(R.id.leftPupil)
        rightPupil = findViewById(R.id.rightPupil)
        leftEyeContainer = findViewById(R.id.leftEyeContainer)
        rightEyeContainer = findViewById(R.id.rightEyeContainer)
        permissionStatus = findViewById(R.id.permissionStatus)

        setupAnimations()
        analyzerExecutor = Executors.newSingleThreadExecutor()

        // Hitung batas gerak setelah layout siap
        computeMaxMovementWhenLaidOut()
        setupFollowTouch()
        initSfx()
        checkCameraPermission()
    }

    private fun initSfx() {
        soundPool = android.media.SoundPool.Builder()
            .setMaxStreams(2)
            .build()
        // siapkan file: app/src/main/res/raw/boing.mp3 (atau .wav)
        boingId = soundPool!!.load(this, R.raw.boing, 1)
        soundPool!!.setOnLoadCompleteListener { _, _, status ->
            sfxLoaded = (status == 0)
        }
    }

    private fun playBoing() {
        if (sfxLoaded) {
            soundPool?.play(boingId, 1f, 1f, 1, 0, 1f)
        }
    }


    private fun isInside(view: View, x: Float, y: Float): Boolean {
        // x,y relatif ke rootContainer
        val l = view.left.toFloat()
        val t = view.top.toFloat()
        val r = view.right.toFloat()
        val b = view.bottom.toFloat()
        return x >= l && x <= r && y >= t && y <= b
    }

    private fun setPupilGrey(pupil: View, grey: Boolean) {
        val bg = pupil.background
        val color = if (grey) 0xFF777777.toInt() else 0xFF000000.toInt()
        try {
            // shape xml -> GradientDrawable
            val gd = bg.mutate() as android.graphics.drawable.GradientDrawable
            gd.setColor(color)
        } catch (_: Throwable) {
            // fallback tint
            androidx.core.view.ViewCompat.setBackgroundTintList(
                pupil,
                android.content.res.ColorStateList.valueOf(color)
            )
        }
    }

    private fun setupFollowTouch() {
        val root = findViewById<View>(R.id.rootContainer)

        if (touchFollowRunnable == null) {
            touchFollowRunnable = object : Runnable {
                override fun run() {
                    if (followTouchActive) {
                        displayXR += (touchTargetXR - displayXR) * touchLerpAlpha
                        displayYR += (touchTargetYR - displayYR) * touchLerpAlpha
                        updatePupilPosition(displayXR, displayYR)
                        uiHandler.postDelayed(this, 16L)
                    }
                }
            }
        }

        root.setOnTouchListener { v, ev ->
            val w = v.width.toFloat().coerceAtLeast(1f)
            val h = v.height.toFloat().coerceAtLeast(1f)
            val x = ev.x.coerceIn(0f, w)
            val y = ev.y.coerceIn(0f, h)

            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                    // Apakah down di area mata?
                    eyeDragMode = when {
                        isInside(leftEyeContainer, x, y) -> EyeDrag.LEFT
                        isInside(rightEyeContainer, x, y) -> EyeDrag.RIGHT
                        else -> EyeDrag.NONE
                    }

                    lastTouchX = x
                    lastTouchY = y
                    lastTouchT = System.currentTimeMillis()
                    velX = 0f; velY = 0f

                    // Stop bounce saat akan drag lagi
                    //if (eyeDragMode == EyeDrag.LEFT && isBouncingLeft) { isBouncingLeft = false }
                    //if (eyeDragMode == EyeDrag.RIGHT && isBouncingRight) { isBouncingRight = false }

                    if (eyeDragMode == EyeDrag.LEFT) {
                        if (isBouncingLeft) {
                            isBouncingLeft = false
                            bounceRunnableLeft?.let { uiHandler.removeCallbacks(it) }
                            bounceRunnableLeft = null
                        }
                    } else if (eyeDragMode == EyeDrag.RIGHT) {
                        if (isBouncingRight) {
                            isBouncingRight = false
                            bounceRunnableRight?.let { uiHandler.removeCallbacks(it) }
                            bounceRunnableRight = null
                        }
                    }




                    if (eyeDragMode != EyeDrag.NONE) {
                        // Masuk Eye-Drag Mode: pupil jadi abu-abu & ikuti jari tanpa clamp
                        followTouchActive = false
                        when (eyeDragMode) {
                            EyeDrag.LEFT -> setPupilGrey(leftPupil, true)
                            EyeDrag.RIGHT -> setPupilGrey(rightPupil, true)
                            else -> {}
                        }
                    } else {
                        // Mode follow-touch biasa (di area non-mata)
                        followTouchActive = true
                        displayXR = lastXR
                        displayYR = lastYR
                        val nx = (x / w).coerceIn(0f, 1f)
                        val ny = (y / h).coerceIn(0f, 1f)
                        touchTargetXR = ((nx - 0.5f) * 2f).coerceIn(-1f, 1f)
                        touchTargetYR = ((ny - 0.5f) * 2f).coerceIn(-1f, 1f)
                        uiHandler.post(touchFollowRunnable!!)
                    }
                    true
                }

                android.view.MotionEvent.ACTION_MOVE -> {
                    val now = System.currentTimeMillis()
                    val dt = (now - lastTouchT).coerceAtLeast(1L).toFloat() / 1000f
                    val dx = x - lastTouchX
                    val dy = y - lastTouchY
                    velX = dx / dt
                    velY = dy / dt
                    lastTouchX = x
                    lastTouchY = y
                    lastTouchT = now

                    if (eyeDragMode != EyeDrag.NONE) {
                        // Hitung rasio [-1..1] relatif ke PUSAT mata yang sedang di-drag
                        val eye = if (eyeDragMode == EyeDrag.LEFT) leftEyeContainer else rightEyeContainer
                        val cx = (eye.left + eye.width / 2f)
                        val cy = (eye.top + eye.height / 2f)
                        val xr = ((x - cx) / (eye.width / 2f)).coerceIn(-2f, 2f)   // biarkan bisa jauh keluar
                        val yr = ((y - cy) / (eye.height / 2f)).coerceIn(-2f, 2f)

                        // Terapkan HANYA ke mata yang di-drag; mata lain tetap
                        if (eyeDragMode == EyeDrag.LEFT) {
                            leftPupil.translationX = leftMaxMoveX * xr   // tanpa clamp KETAT
                            leftPupil.translationY = leftMaxMoveY * yr
                        } else {
                            rightPupil.translationX = rightMaxMoveX * xr
                            rightPupil.translationY = rightMaxMoveY * yr
                        }
                    } else if (followTouchActive) {
                        val nx = (x / w).coerceIn(0f, 1f)
                        val ny = (y / h).coerceIn(0f, 1f)
                        touchTargetXR = ((nx - 0.5f) * 2f).coerceIn(-1f, 1f)
                        touchTargetYR = ((ny - 0.5f) * 2f).coerceIn(-1f, 1f)
                    }
                    true
                }

                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_POINTER_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    if (eyeDragMode != EyeDrag.NONE) {
                        // Lepas: kembalikan warna & mulai bounce ke dalam mata
                        when (eyeDragMode) {
                            EyeDrag.LEFT -> {
                                setPupilGrey(leftPupil, false)
                                startBounce(EyeDrag.LEFT, velX, velY)
                            }
                            EyeDrag.RIGHT -> {
                                setPupilGrey(rightPupil, false)
                                startBounce(EyeDrag.RIGHT, velX, velY)
                            }
                            else -> {}
                        }
                        eyeDragMode = EyeDrag.NONE
                    }
                    followTouchActive = false
                    true
                }
                else -> false
            }
        }
    }

    private fun startBounce(which: EyeDrag, initVx: Float, initVy: Float) {
        val dt = dtMs / 1000f

        if (which == EyeDrag.LEFT) {
            // cabut runnable lama bila ada
            bounceRunnableLeft?.let { uiHandler.removeCallbacks(it) }
            isBouncingLeft = true

            // inisialisasi posisi & kecepatan BARU
            var xr = (leftPupil.translationX / leftMaxMoveX).coerceIn(-2f, 2f)
            var yr = (leftPupil.translationY / leftMaxMoveY).coerceIn(-2f, 2f)
            var vx = initVx / (leftEyeContainer.width.coerceAtLeast(1))
            var vy = initVy / (leftEyeContainer.height.coerceAtLeast(1))

            bounceRunnableLeft = object : Runnable {
                override fun run() {
                    if (!isBouncingLeft) return

                    // Pegas ke pusat + redaman
                    val ax = -springK * xr
                    val ay = -springK * yr
                    vx = (vx + ax * dt) * damping
                    vy = (vy + ay * dt) * damping

                    xr += vx
                    yr += vy

                    // Tabrak dinding (±1), pantul + boing
                    var collided = false
                    if (xr > 1f) { xr = 1f; vx = -vx * 0.6f; collided = true }
                    if (xr < -1f){ xr = -1f; vx = -vx * 0.6f; collided = true }
                    if (yr > 1f) { yr = 1f; vy = -vy * 0.6f; collided = true }
                    if (yr < -1f){ yr = -1f; vy = -vy * 0.6f; collided = true }
                    if (collided) playBoing()

                    leftPupil.translationX = leftMaxMoveX * xr
                    leftPupil.translationY = leftMaxMoveY * yr

                    // stop kalau energi kecil & dekat pusat
                    val speed2 = vx*vx + vy*vy
                    if (speed2 < 0.0005f && !collided && kotlin.math.abs(xr) < 0.02f && kotlin.math.abs(yr) < 0.02f) {
                        isBouncingLeft = false
                        bounceRunnableLeft = null
                        return
                    }
                    uiHandler.postDelayed(this, dtMs)
                }
            }
            uiHandler.post(bounceRunnableLeft!!)

        } else if (which == EyeDrag.RIGHT) {
            // cabut runnable lama bila ada
            bounceRunnableRight?.let { uiHandler.removeCallbacks(it) }
            isBouncingRight = true

            var xr = (rightPupil.translationX / rightMaxMoveX).coerceIn(-2f, 2f)
            var yr = (rightPupil.translationY / rightMaxMoveY).coerceIn(-2f, 2f)
            var vx = initVx / (rightEyeContainer.width.coerceAtLeast(1))
            var vy = initVy / (rightEyeContainer.height.coerceAtLeast(1))

            bounceRunnableRight = object : Runnable {
                override fun run() {
                    if (!isBouncingRight) return

                    val ax = -springK * xr
                    val ay = -springK * yr
                    vx = (vx + ax * dt) * damping
                    vy = (vy + ay * dt) * damping

                    xr += vx
                    yr += vy

                    var collided = false
                    if (xr > 1f) { xr = 1f; vx = -vx * 0.6f; collided = true }
                    if (xr < -1f){ xr = -1f; vx = -vx * 0.6f; collided = true }
                    if (yr > 1f) { yr = 1f; vy = -vy * 0.6f; collided = true }
                    if (yr < -1f){ yr = -1f; vy = -vy * 0.6f; collided = true }
                    if (collided) playBoing()

                    rightPupil.translationX = rightMaxMoveX * xr
                    rightPupil.translationY = rightMaxMoveY * yr

                    val speed2 = vx*vx + vy*vy
                    if (speed2 < 0.0005f && !collided && kotlin.math.abs(xr) < 0.02f && kotlin.math.abs(yr) < 0.02f) {
                        isBouncingRight = false
                        bounceRunnableRight = null
                        return
                    }
                    uiHandler.postDelayed(this, dtMs)
                }
            }
            uiHandler.post(bounceRunnableRight!!)
        }
    }



    private fun setupAnimations() {
        // blink.xml yang kamu kirim
        blinkAnimation = AnimationUtils.loadAnimation(this, R.anim.blink)

        // efek zoom ringan (bolak-balik)
        scaleAnimation = ScaleAnimation(
            1.0f, 1.3f,
            1.0f, 1.3f,
            Animation.RELATIVE_TO_SELF, 0.5f,
            Animation.RELATIVE_TO_SELF, 0.5f
        ).apply {
            duration = 500
            repeatCount = 1
            repeatMode = Animation.REVERSE
        }
    }

    private fun computeMaxMovementWhenLaidOut() {
        // Jalankan saat semua view sudah punya ukuran
        val r = Runnable {
            val (lmx, lmy) = computeMaxMove(leftEyeContainer, leftPupil)
            val (rmx, rmy) = computeMaxMove(rightEyeContainer, rightPupil)
            leftMaxMoveX = lmx; leftMaxMoveY = lmy
            rightMaxMoveX = rmx; rightMaxMoveY = rmy
            metricsReady = lmx > 0 && rmx > 0
        }
        // Jika belum ter-layout, jadwalkan di message queue UI
        if (leftEyeContainer.width == 0 || rightEyeContainer.width == 0) {
            leftEyeContainer.post(r)
        } else {
            r.run()
        }
    }

    private fun computeMaxMove(container: View, pupil: View): Pair<Float, Float> {
        val w = container.width.toFloat()
        val h = container.height.toFloat()
        val pw = pupil.width.toFloat()
        val ph = pupil.height.toFloat()
        // Aman di 95% supaya tidak “nembus” tepi
        val maxX = ((w - pw) / 2f) * 0.95f
        val maxY = ((h - ph) / 2f) * 0.95f
        return maxX to maxY
    }

    private fun checkCameraPermission() {
        cameraPermissionGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (cameraPermissionGranted) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                CAMERA_PERMISSION_REQUEST_CODE
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_PERMISSION_REQUEST_CODE) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                cameraPermissionGranted = true
                startCamera()
            } else {
                Toast.makeText(
                    this, "Izin kamera diperlukan untuk menggunakan aplikasi ini", Toast.LENGTH_LONG
                ).show()
                permissionStatus.visibility = View.VISIBLE
                permissionStatus.text =
                    "Izin kamera ditolak. Silakan buka pengaturan untuk memberikan izin."
            }
        }
    }

    private fun startCamera() {
        if (!cameraPermissionGranted) return
        permissionStatus.visibility = View.GONE
        initializeCamera()
    }

    private fun initializeCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            try {
                cameraProvider = cameraProviderFuture.get()

                // Preview (tetap attach supaya rotasi akurat)
                val preview = Preview.Builder().build().also {
                    cameraPreview.visibility = View.INVISIBLE
                    it.setSurfaceProvider(cameraPreview.surfaceProvider)
                }

                val imageAnalysis = ImageAnalysis.Builder()
                    .setTargetResolution(android.util.Size(1280, 720))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                val options = FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .setContourMode(FaceDetectorOptions.CONTOUR_MODE_ALL)
                    .build()
                val detector = FaceDetection.getClient(options)

                imageAnalysis.setAnalyzer(analyzerExecutor) { imageProxy ->
                    val mediaImage = imageProxy.image
                    if (mediaImage != null) {
                        val rotation = imageProxy.imageInfo.rotationDegrees
                        val image = InputImage.fromMediaImage(mediaImage, rotation)
                        val imgW = mediaImage.width
                        val imgH = mediaImage.height

                        detector.process(image)
                            .addOnSuccessListener { faces ->
                                if (faces.isNotEmpty()) {
                                    processFaceDetectionResults(faces[0], imgW, imgH, rotation)
                                }
                                imageProxy.close()
                            }
                            .addOnFailureListener {
                                imageProxy.close()
                            }
                    } else {
                        imageProxy.close()
                    }
                }

                val cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
                isFrontCamera = true

                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(
                    this as LifecycleOwner,
                    cameraSelector,
                    preview,
                    imageAnalysis
                )
            } catch (exc: Exception) {
                exc.printStackTrace()
                Toast.makeText(this, "Gagal memulai kamera: ${exc.message}", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("SetTextI18n")
    private fun processFaceDetectionResults(face: Face, imgW: Int, imgH: Int, rotation: Int) {
        val bounds: Rect = face.boundingBox
        val cx = bounds.left + bounds.width() / 2f
        val cy = bounds.top + bounds.height() / 2f

        // Normalisasi upright (versi kamu yang sudah benar)
        val (nx, ny) = normalizeUpright(cx, cy, imgW, imgH, rotation)

        // Mirror front camera
        val nxMirrored = if (isFrontCamera) 1f - nx else nx

        // Rasio [-1..1]
        val xRatio = ((nxMirrored - 0.5f) * 2f).coerceIn(-1f, 1f)
        val yRatio = ((ny         - 0.5f) * 2f).coerceIn(-1f, 1f)

        // Untuk verifikasi awal, kamu bisa set blend=0f dulu; kalau sudah ok, pakai 0.35f
        val blend = 0.35f
        val yaw = (face.headEulerAngleY) / 30f
        val pitch = (face.headEulerAngleX) / 25f
        val xBlended = (1 - blend) * xRatio + blend * (-yaw)
        val yBlended = (1 - blend) * yRatio + blend * (pitch)

        // Simpan state terbaru (buat idle movement)
        lastFaceSeenAt = System.currentTimeMillis()
        lastXR = xBlended.coerceIn(-1f, 1f)
        lastYR = yBlended.coerceIn(-1f, 1f)

        runOnUiThread {
            // Kalau sedang eye-drag atau bouncing, biarkan animasi itu yang mengontrol pupil
            val eyeBusy = (eyeDragMode != EyeDrag.NONE) || isBouncingLeft || isBouncingRight
            if (!eyeBusy && !followTouchActive) {
                idleOffsetX *= 0.85f
                idleOffsetY *= 0.85f
                displayXR = lastXR
                displayYR = lastYR
                updatePupilPosition(lastXR + idleOffsetX, lastYR + idleOffsetY)
            }
            randomEyeAnimations()
            checkIdleLoop()
        }

    }
    private fun checkIdleLoop() {
        val now = System.currentTimeMillis()
        val idle = now - lastFaceSeenAt > idleThresholdMs

        if (idle && !isIdleMoving) {
            startIdleLoop()
        } else if (!idle && isIdleMoving) {
            stopIdleLoop()
        }
    }

    private fun startIdleLoop() {
        isIdleMoving = true
        if (idleRunnable == null) {
            idleRunnable = object : Runnable {
                override fun run() {
                    // Langkah random kecil untuk offset (mikrosakkade)
                    fun step(curr: Float): Float {
                        val delta = (java.util.concurrent.ThreadLocalRandom.current().nextDouble(-0.06, 0.06)).toFloat()
                        val next = (curr + delta).coerceIn(-idleMaxOffset, idleMaxOffset)
                        // Sedikit “gesek” ke tengah biar natural
                        return next * 0.98f
                    }

                    idleOffsetX = step(idleOffsetX)
                    idleOffsetY = step(idleOffsetY)

                    updatePupilPosition((lastXR + idleOffsetX).coerceIn(-1f, 1f),
                        (lastYR + idleOffsetY).coerceIn(-1f, 1f))

                    if (isIdleMoving) {
                        uiHandler.postDelayed(this, idleMoveIntervalMs)
                    }
                }
            }
        }
        // Mulai loop pertama
        uiHandler.postDelayed(idleRunnable!!, idleMoveIntervalMs)
    }

    private fun stopIdleLoop() {
        isIdleMoving = false
        idleRunnable?.let { uiHandler.removeCallbacks(it) }
        // Pulangkan offset ke 0 secara halus
        idleOffsetX *= 0.6f
        idleOffsetY *= 0.6f
    }

    // ML Kit sudah kasih bounding box dalam koordinat "upright".
// Yang kita butuhkan hanya dimensi efektif (swap W/H saat 90/270).
    private fun normalizeUpright(
        cx: Float, cy: Float, imgW: Int, imgH: Int, rotation: Int
    ): Pair<Float, Float> {
        val rot = ((rotation % 360) + 360) % 360
        val effectiveW = if (rot == 90 || rot == 270) imgH.toFloat() else imgW.toFloat()
        val effectiveH = if (rot == 90 || rot == 270) imgW.toFloat() else imgH.toFloat()
        val nx = (cx / effectiveW).coerceIn(0f, 1f)
        val ny = (cy / effectiveH).coerceIn(0f, 1f)
        return nx to ny
    }


    private fun updatePupilPosition(xRatio: Float, yRatio: Float) {
        if (!metricsReady) {
            // Coba hitung lagi kalau belum siap
            computeMaxMovementWhenLaidOut()
            if (!metricsReady) return
        }

        val xr = xRatio.coerceIn(-1f, 1f)
        val yr = yRatio.coerceIn(-1f, 1f)

        val ltx = leftMaxMoveX * xr
        val lty = leftMaxMoveY * yr
        val rtx = rightMaxMoveX * xr
        val rty = rightMaxMoveY * yr

        leftPupil.translationX = ltx
        leftPupil.translationY = lty
        rightPupil.translationX = rtx
        rightPupil.translationY = rty
    }

    private fun randomEyeAnimations() {
        val currentTime = System.currentTimeMillis()

        // Blink dua mata periodik
        if (currentTime - lastBlinkTime > blinkInterval) {
            leftEyeContainer.startAnimation(blinkAnimation)
            rightEyeContainer.startAnimation(blinkAnimation)
            lastBlinkTime = currentTime
        }

        // Zoom acak dengan cooldown ringan
        if (currentTime - lastZoomTime > zoomInterval && (0..100).random() < 5) {
            lastZoomTime = currentTime
            if ((0..1).random() == 0) {
                leftEyeContainer.startAnimation(scaleAnimation)
            } else {
                rightEyeContainer.startAnimation(scaleAnimation)
            }
        }

        // === Random Wink (kedip sebelah) ===
        if (currentTime - lastWinkTime > winkCooldownMs && (0..100).random() < winkChancePercent) {
            lastWinkTime = currentTime
            if ((0..1).random() == 0) {
                leftEyeContainer.startAnimation(blinkAnimation)
            } else {
                rightEyeContainer.startAnimation(blinkAnimation)
            }
        }
    }


    override fun onResume() {
        super.onResume()
        if (cameraPermissionGranted) startCamera()
    }

    override fun onPause() {
        super.onPause()
        cameraProvider?.unbindAll()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::analyzerExecutor.isInitialized) analyzerExecutor.shutdown()
        soundPool?.release()
        soundPool = null
    }

}
