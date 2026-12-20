package com.glowcam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: PreviewRenderer
    private lateinit var flash: View
    private lateinit var shutter: View
    private lateinit var busy: ProgressBar
    private lateinit var thumb: ImageView
    private lateinit var hint: TextView

    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var analyzer: FaceAnalyzer
    private lateinit var stillProcessor: StillProcessor

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    @Volatile private var lensFacing = CameraSelector.LENS_FACING_FRONT
    private var lastUri: Uri? = null

    private val filterNames = listOf("원본", "뽀얀", "따뜻한", "시원한", "핑크", "흑백", "필름")
    private val filterViews = mutableListOf<TextView>()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.CAMERA] == true) startCamera()
            else hint.apply { text = "카메라 권한을 허용해주세요\n(여기를 눌러 다시 요청)"; visibility = View.VISIBLE }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        glView = findViewById(R.id.glView)
        glView.setEGLContextClientVersion(3)
        glView.preserveEGLContextOnPause = true
        renderer = PreviewRenderer(this, glView)
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY

        flash = findViewById(R.id.flash)
        shutter = findViewById(R.id.shutter)
        busy = findViewById(R.id.busy)
        thumb = findViewById(R.id.thumb)
        hint = findViewById(R.id.hint)
        hint.setOnClickListener { requestPermissions() }

        analyzer = FaceAnalyzer(this, { lensFacing == CameraSelector.LENS_FACING_FRONT }) { renderer.submit(it) }
        stillProcessor = StillProcessor(this)

        setupBeautyPanel()
        setupFilterPanel()
        setupTabs()

        findViewById<ImageButton>(R.id.btnFlip).setOnClickListener {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_FRONT)
                CameraSelector.LENS_FACING_BACK else CameraSelector.LENS_FACING_FRONT
            bindCamera()
        }
        shutter.setOnClickListener { takePhoto() }
        thumb.setOnClickListener { openLast() }
        setupCompare(findViewById(R.id.btnCompare))

        if (hasCameraPermission()) startCamera() else requestPermissions()
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) perms += Manifest.permission.WRITE_EXTERNAL_STORAGE
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun startCamera() {
        hint.visibility = View.GONE
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        var selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        if (!provider.hasCamera(selector)) {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_FRONT)
                CameraSelector.LENS_FACING_BACK else CameraSelector.LENS_FACING_FRONT
            selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        }

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                    ).build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
        analysis.setAnalyzer(analysisExecutor, analyzer)

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .build()
            )
            .build()
        imageCapture = capture

        try {
            provider.unbindAll()
            provider.bindToLifecycle(this, selector, analysis, capture)
        } catch (e: Exception) {
            Toast.makeText(this, "카메라를 열 수 없어요: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        shutter.isEnabled = false
        busy.visibility = View.VISIBLE
        flash.alpha = 0.9f
        flash.animate().alpha(0f).setDuration(250).start()
        val mirror = lensFacing == CameraSelector.LENS_FACING_FRONT
        val values = BeautySettings.values
        capture.takePicture(captureExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val rot = image.imageInfo.rotationDegrees
                val bmp = try { image.toBitmap() } finally { image.close() }
                stillProcessor.process(bmp, rot, mirror, values) { out ->
                    runOnUiThread {
                        shutter.isEnabled = true
                        busy.visibility = View.GONE
                        if (out.uri != null) {
                            lastUri = out.uri
                            thumb.setImageBitmap(out.thumbnail)
                            Toast.makeText(this@MainActivity, "저장됨: 사진/GlowCam", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this@MainActivity, "저장에 실패했어요", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }

            override fun onError(exc: ImageCaptureException) {
                runOnUiThread {
                    shutter.isEnabled = true
                    busy.visibility = View.GONE
                    Toast.makeText(this@MainActivity, "촬영 실패: ${exc.message}", Toast.LENGTH_SHORT).show()
                }
            }
        })
    }

    private fun openLast() {
        val uri = lastUri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            Toast.makeText(this, "사진 앱을 열 수 없어요", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCompare(btn: View) {
        btn.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { renderer.bypass = true; v.isPressed = true; glView.requestRender() }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    renderer.bypass = false; v.isPressed = false; glView.requestRender()
                }
            }
            true
        }
    }

    private fun setupBeautyPanel() {
        val panel = findViewById<LinearLayout>(R.id.beautyPanel)
        val v = BeautySettings.values
        addSlider(panel, "피부", v.smooth) { BeautySettings.values = BeautySettings.values.copy(smooth = it) }
        addSlider(panel, "미백", v.whiten) { BeautySettings.values = BeautySettings.values.copy(whiten = it) }
        addSlider(panel, "갸름", v.slim) { BeautySettings.values = BeautySettings.values.copy(slim = it) }
        addSlider(panel, "큰눈", v.eye) { BeautySettings.values = BeautySettings.values.copy(eye = it) }
    }

    private fun addSlider(parent: LinearLayout, label: String, initial: Float, onChange: (Float) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
        }
        val name = TextView(this).apply {
            text = label; setTextColor(Color.WHITE); textSize = 14f
            layoutParams = LinearLayout.LayoutParams(dp(44), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val value = TextView(this).apply {
            text = (initial * 100).toInt().toString(); setTextColor(0xFFFF8FB1.toInt()); textSize = 13f
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(dp(36), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val seek = SeekBar(this).apply {
            max = 100
            progress = (initial * 100).toInt()
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    value.text = p.toString()
                    onChange(p / 100f)
                    glView.requestRender()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        row.addView(name); row.addView(seek); row.addView(value)
        parent.addView(row)
    }

    private fun setupFilterPanel() {
        val strip = findViewById<LinearLayout>(R.id.filterStrip)
        filterNames.forEachIndexed { i, n ->
            val tv = TextView(this).apply {
                text = n; textSize = 14f; gravity = Gravity.CENTER
                setPadding(dp(18), dp(10), dp(18), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(10) }
                setOnClickListener {
                    BeautySettings.values = BeautySettings.values.copy(filter = i)
                    refreshFilters()
                    glView.requestRender()
                }
            }
            filterViews += tv
            strip.addView(tv)
        }
        refreshFilters()
    }

    private fun refreshFilters() {
        val sel = BeautySettings.values.filter
        filterViews.forEachIndexed { i, tv ->
            val on = i == sel
            tv.setTextColor(if (on) Color.WHITE else 0xFFBBBBBB.toInt())
            tv.background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(if (on) 0xFFFF5C8A.toInt() else 0xFF2A2A2A.toInt())
            }
        }
    }

    private fun setupTabs() {
        val tabBeauty = findViewById<TextView>(R.id.tabBeauty)
        val tabFilter = findViewById<TextView>(R.id.tabFilter)
        val beauty = findViewById<View>(R.id.beautyPanel)
        val filter = findViewById<View>(R.id.filterPanel)
        fun select(b: Boolean) {
            beauty.visibility = if (b) View.VISIBLE else View.INVISIBLE
            filter.visibility = if (b) View.INVISIBLE else View.VISIBLE
            tabBeauty.setTextColor(if (b) 0xFFFF5C8A.toInt() else 0xFF999999.toInt())
            tabFilter.setTextColor(if (b) 0xFF999999.toInt() else 0xFFFF5C8A.toInt())
        }
        tabBeauty.setOnClickListener { select(true) }
        tabFilter.setOnClickListener { select(false) }
        select(true)
    }

    private fun dp(v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onResume() {
        super.onResume()
        glView.onResume()
    }

    override fun onPause() {
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraProvider?.unbindAll()
        analysisExecutor.execute { analyzer.close() }
        analysisExecutor.shutdown()
        captureExecutor.shutdown()
        stillProcessor.release()
    }
}
