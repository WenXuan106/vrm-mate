package com.example.vrmmate

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.WindowManager
import com.google.android.filament.*
import com.google.android.filament.android.UiHelper
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sin

/**
 * Renders the chosen VRM/glTF model in a small always-on-top window using
 * Filament. Battery strategy (this is the part that makes it different from
 * Desktop Mate's always-60fps desktop renderer):
 *
 *  - Render on a Handler loop, NOT a per-vsync Choreographer callback.
 *  - ~10 fps while idle, ~30 fps only while you're actively dragging/tapping.
 *  - Rendering is fully paused (no frames, no CPU/GPU work) while the screen
 *    is off, via a screen on/off BroadcastReceiver.
 *  - No continuous physics simulation — idle motion is one cheap sine wave.
 */
class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: SurfaceView
    private lateinit var layoutParams: WindowManager.LayoutParams

    private lateinit var engine: Engine
    private lateinit var renderer: Renderer
    private lateinit var scene: Scene
    private lateinit var view: com.google.android.filament.View
    private lateinit var camera: Camera
    private var swapChain: SwapChain? = null
    private lateinit var uiHelper: UiHelper

    private lateinit var assetLoader: AssetLoader
    private lateinit var resourceLoader: ResourceLoader
    private var modelAsset: FilamentAsset? = null
    private var springBones = SpringBoneSystem.parse(ByteArray(0)) // replaced on model load

    private val handler = Handler(Looper.getMainLooper())
    private var isScreenOn = true
    private var frameMillis = IDLE_FRAME_MS
    private var bounceEndTime = 0L
    private var lastFrameNanos = 0L

    private var dragStartX = 0f
    private var dragStartY = 0f
    private var paramsStartX = 0
    private var paramsStartY = 0
    private var didDrag = false

    private lateinit var companionVoice: CompanionVoice

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOn = false
                    handler.removeCallbacks(frameLoop)
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenOn = true
                    handler.post(frameLoop)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(1, buildNotification())
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        })
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        setupOverlayWindow()
        setupFilament()

        // Riko-style "the mate talks back" — see CompanionVoice.kt for scope/limits.
        companionVoice = CompanionVoice(
            context = this,
            windowManager = windowManager,
            handler = handler,
            anchorPosition = { layoutParams.x to layoutParams.y },
            isScreenOn = { isScreenOn }
        )
        companionVoice.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.getStringExtra("model_uri")?.let { loadModel(Uri.parse(it)) }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val channelId = "vrm_mate_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "Desktop Mate", NotificationManager.IMPORTANCE_MIN
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        return Notification.Builder(this, channelId)
            .setContentTitle("Desktop Mate running")
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .build()
    }

    private fun setupOverlayWindow() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        layoutParams = WindowManager.LayoutParams(
            BUBBLE_SIZE_PX, BUBBLE_SIZE_PX,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 100
            y = 300
        }

        overlayView = SurfaceView(this)
        overlayView.setZOrderOnTop(true)
        overlayView.holder.setFormat(PixelFormat.TRANSLUCENT)

        overlayView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    frameMillis = ACTIVE_FRAME_MS
                    dragStartX = event.rawX
                    dragStartY = event.rawY
                    paramsStartX = layoutParams.x
                    paramsStartY = layoutParams.y
                    didDrag = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - dragStartX).toInt()
                    val dy = (event.rawY - dragStartY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) didDrag = true
                    layoutParams.x = paramsStartX + dx
                    layoutParams.y = paramsStartY + dy
                    windowManager.updateViewLayout(overlayView, layoutParams)
                    companionVoice.followAnchor()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!didDrag) onTapped()
                    frameMillis = IDLE_FRAME_MS
                    true
                }
                else -> false
            }
        }

        windowManager.addView(overlayView, layoutParams)
    }

    /** Tap reaction: visual bounce + a spoken/bubble line via CompanionVoice. */
    private fun onTapped() {
        bounceEndTime = System.currentTimeMillis() + 300
        companionVoice.onTap()
    }

    private fun setupFilament() {
        engine = Engine.create()
        renderer = engine.createRenderer()
        scene = engine.createScene()
        view = engine.createView()
        val cameraEntity = EntityManager.get().create()
        camera = engine.createCamera(cameraEntity)
        view.scene = scene
        view.camera = camera
        view.blendMode = com.google.android.filament.View.BlendMode.TRANSLUCENT

        assetLoader = AssetLoader(engine, UbershaderProvider(engine), EntityManager.get())
        resourceLoader = ResourceLoader(engine)

        uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
        uiHelper.renderCallback = object : UiHelper.RendererCallback {
            override fun onNativeWindowChanged(surface: android.view.Surface?) {
                swapChain?.let { engine.destroySwapChain(it) }
                swapChain = surface?.let { engine.createSwapChain(it) }
            }
            override fun onDetachedFromSurface() {
                swapChain?.let { engine.destroySwapChain(it) }
                swapChain = null
            }
            override fun onResized(width: Int, height: Int) {
                val aspect = width.toDouble() / height.toDouble()
                camera.setProjection(28.0, aspect, 0.1, 100.0, Camera.Fov.VERTICAL)
                view.viewport = Viewport(0, 0, width, height)
            }
        }
        uiHelper.attachTo(overlayView)

        handler.post(frameLoop)
    }

    private val frameLoop = object : Runnable {
        override fun run() {
            if (isScreenOn) {
                val now = System.nanoTime()
                // Clamp dt so a pause (e.g. screen was off) can't make physics jump/explode.
                val dt = if (lastFrameNanos == 0L) 1f / 30f
                    else ((now - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.1f)
                lastFrameNanos = now

                val t = System.currentTimeMillis() / 1000.0
                val tm = engine.transformManager
                modelAsset?.let { asset ->
                    val root = tm.getInstance(asset.root)
                    val scale = if (System.currentTimeMillis() < bounceEndTime) 1.15f else 1.0f
                    val bob = (sin(t) * 0.02).toFloat()
                    tm.setTransform(
                        root, floatArrayOf(
                            scale, 0f, 0f, 0f,
                            0f, scale, 0f, 0f,
                            0f, 0f, scale, 0f,
                            0f, bob, 0f, 1f
                        )
                    )
                }
                // Jiggle physics for hair/cloth spring bone chains, if the model has any.
                springBones.update(tm, dt)

                val sc = swapChain
                if (uiHelper.isReadyToRender && sc != null) {
                    if (renderer.beginFrame(sc, System.nanoTime())) {
                        renderer.render(view)
                        renderer.endFrame()
                    }
                }
                handler.postDelayed(this, frameMillis)
            }
        }
    }

    private fun loadModel(uri: Uri) {
        try {
            // Converts OBJ/STL into an in-memory GLB if needed; passes VRM/GLB through untouched.
            val bytes = ModelImporter.toGlb(this, uri) ?: return
            val buffer = ByteBuffer.allocateDirect(bytes.size).put(bytes)
            buffer.rewind()
            modelAsset?.let { assetLoader.destroyAsset(it) }
            val asset = assetLoader.createAsset(buffer) ?: return
            resourceLoader.loadResources(asset)
            asset.releaseSourceData()
            scene.addEntities(asset.entities)
            modelAsset = asset

            // Parse + bind the VRM's spring bone chains (hair/cloth jiggle), if any.
            springBones = SpringBoneSystem.parse(bytes)
            springBones.bind(asset, engine.transformManager)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        companionVoice.destroy()
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        modelAsset?.let { assetLoader.destroyAsset(it) }
        resourceLoader.destroy()
        assetLoader.destroy()
        swapChain?.let { engine.destroySwapChain(it) }
        engine.destroyRenderer(renderer)
        engine.destroyView(view)
        engine.destroyScene(scene)
        engine.destroyCameraComponent(camera.entity)
        engine.destroy()
        if (::overlayView.isInitialized) {
            try {
                windowManager.removeView(overlayView)
            } catch (_: Exception) {
            }
        }
        super.onDestroy()
    }

    companion object {
        const val BUBBLE_SIZE_PX = 500
        const val IDLE_FRAME_MS = 100L   // ~10 fps idle — main battery saver
        const val ACTIVE_FRAME_MS = 33L  // ~30 fps while you're interacting
    }
}
