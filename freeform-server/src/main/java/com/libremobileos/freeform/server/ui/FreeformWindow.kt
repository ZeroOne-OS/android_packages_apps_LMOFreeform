package com.libremobileos.freeform.server.ui

import android.animation.Animator
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Parcel
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.util.Size
import android.util.Slog
import android.view.Display
import android.view.DisplayInfo
import android.view.IRotationWatcher
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.android.server.LocalServices
import com.android.server.ServiceThread
import com.android.server.wm.WindowManagerInternal
import com.libremobileos.freeform.ILMOFreeformDisplayCallback
import com.libremobileos.freeform.server.util.Debug.dlog
import com.libremobileos.freeform.server.LMOFreeformServiceHolder
import com.libremobileos.freeform.server.SystemServiceHolder
import com.libremobileos.freeform.server.util.dpToPx
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class FreeformWindow(
    internal val handler: Handler,
    val context: Context,
    private val appConfig: AppConfig,
    val freeformConfig: FreeformConfig
): SurfaceHolder.Callback, ILMOFreeformDisplayCallback.Stub(), View.OnTouchListener,
    WindowManagerInternal.DisplaySecureContentListener {

    var freeformTaskStackListener: FreeformTaskStackListener? = null
    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    val windowManagerInt = LocalServices.getService(WindowManagerInternal::class.java)
    val windowParams = WindowManager.LayoutParams()
    private val resourceHolder = RemoteResourceHolder(context, FREEFORM_PACKAGE)
    lateinit var freeformLayout: ViewGroup
    lateinit var freeformRootView: ViewGroup
    lateinit var freeformView: FreeformSurfaceView
    internal var freeformShell: View? = null
        private set
    internal lateinit var topBarView: View
        private set
    internal val resizer = FreeformResizer(this)
    private val moveAnimators = mutableListOf<Animator>()
    /** The size the window had before the app asked for landscape, while the app has it. */
    private var sizeBeforeLandscape: Size? = null
    private lateinit var bottomBarView: View
    private lateinit var minimizedIconContainer: View
    private lateinit var minimizedIconImage: ImageView
    var displayId = Display.INVALID_DISPLAY
    private var displayCreateRequested = false
    private var touchPointerProperties: Array<MotionEvent.PointerProperties> = emptyArray()
    private var touchPointerCoords: Array<MotionEvent.PointerCoords> = emptyArray()
    var defaultDisplayWidth = context.resources.displayMetrics.widthPixels
    var defaultDisplayHeight = context.resources.displayMetrics.heightPixels
    var defaultDisplayRotation = context.display.rotation
    private val defaultDisplayInfo = DisplayInfo()
    private val destroyRunnable = Runnable { destroy("destroyRunnable", true) }
    private val minimizeFallbackRunnable = Runnable {
        destroy("minimizeFallbackRunnable", shouldRemoveTask = false, delayDisplayRelease = true)
    }
    private val destroyed = AtomicBoolean(false)
    private var isMinimizing = false
    private val releaseDisplayRunnable = Runnable {
        runCatching {
            LMOFreeformServiceHolder.releaseFreeform(this@FreeformWindow)
        }.onFailure { exception ->
            Slog.e(TAG, "releaseFreeform failed", exception)
        }
        handler.post { removeView(false) }
        workerThread.quitSafely()
    }
    /**
     * For calls into the activity task manager and the display manager: those are synchronous and
     * can block for seconds while the window manager lock is held. Running them on [handler] would
     * stop us from reading this window's input channel, which ANRs the window.
     */
    private val workerThread =
        ServiceThread("FreeformWindow", Process.THREAD_PRIORITY_DISPLAY, false /*allowIo*/)
            .apply { start() }
    private val workerHandler = workerThread.threadHandler

    private val rotationWatcher = object : IRotationWatcher.Stub() {
        override fun onRotationChanged(rotation: Int) {
            dlog(TAG, "onRotationChanged($rotation)")
            handler.post {
                if (::freeformView.isInitialized) resizer.cancel()
                stopMoving()
                defaultDisplayWidth = context.resources.displayMetrics.widthPixels
                defaultDisplayHeight = context.resources.displayMetrics.heightPixels
                defaultDisplayRotation = context.display.rotation
                // The size starts over for the turned screen, but the app still wants its landscape
                val landscape = sizeBeforeLandscape != null
                sizeBeforeLandscape = null
                measureSize()
                if (landscape) turnToLandscape()
                changeOrientation()
                if (freeformConfig.isHangUp) toMinimizedIcon()
                else makeSureFreeformInScreen()
                measureScale()
                resizeFreeformDisplay()
            }
        }
    }

    companion object {
        private const val TAG = "LMOFreeform/FreeformWindow"
        private const val FREEFORM_PACKAGE = "com.libremobileos.freeform"
        private const val FREEFORM_LAYOUT = "view_freeform"
        private const val WINDOW_DESTROY_WAIT_MS = 10000L
        private const val MINIMIZE_FALLBACK_WAIT_MS = 2000L
        // Long enough for the transition that moves the task off this display to finish.
        private const val DISPLAY_RELEASE_DELAY_MS = 500L
        private const val SIDEBAR_PACKAGE = "com.libremobileos.sidebar"
        private const val ALL_APP_ACTIVITY = "com.libremobileos.sidebar.ui.all_app.AllAppActivity"
        private const val MINIMIZED_CONTAINER_WIDTH_DP = 76
        private const val MINIMIZED_CONTAINER_HEIGHT_DP = 60
        private const val MINIMIZED_PEEK_OFFSET_DP = 14
    }

    init {
        if (LMOFreeformServiceHolder.ping()) {
            Slog.i(TAG, "FreeformWindow init")
            populateFreeformConfig()
            handler.post { if (!addFreeformView()) destroy("init:addFreeform failed") }
        } else {
            destroy("init:service not running")
            // NOT RUNNING !!!
        }
    }

    override fun onDisplayPaused() {
        //NOT USED
    }

    override fun onDisplayResumed() {
        //NOT USED
    }

    override fun onDisplayStopped() {
        //NOT USED
    }

    private fun duplicateSurface(surface: Surface?): Surface? {
        if (surface == null || !surface.isValid) return null
        val parcel = Parcel.obtain()
        return try {
            surface.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Surface.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        dlog(TAG, "surfaceCreated displayCreateRequested=$displayCreateRequested")
        holder.setFixedSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
        freeformView.applySurfaceFrameRate()
        freeformView.applySurfaceAlpha((freeformShell ?: freeformLayout).alpha)
        val surfaceCopy = duplicateSurface(holder.surface) ?: return
        if (!displayCreateRequested) {
            displayCreateRequested = true
            workerHandler.post {
                if (destroyed.get()) {
                    surfaceCopy.release()
                } else {
                    LMOFreeformServiceHolder.createDisplay(freeformConfig, appConfig, surfaceCopy, this@FreeformWindow)
                }
            }
        } else {
            workerHandler.post {
                if (destroyed.get()) {
                    surfaceCopy.release()
                } else {
                    LMOFreeformServiceHolder.setFreeformSurface(this@FreeformWindow, surfaceCopy)
                }
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        dlog(TAG, "surfaceChanged format=$format width=$width height=$height")
        freeformView.applySurfaceFrameRate()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        dlog(TAG, "surfaceDestroyed")
        if (displayCreateRequested && !destroyed.get()) {
            workerHandler.post {
                if (!destroyed.get()) {
                    LMOFreeformServiceHolder.setFreeformSurface(this@FreeformWindow, null)
                }
            }
        }
    }

    override fun onDisplayAdd(displayId: Int) {
        Slog.i(TAG, "onDisplayAdd displayId=$displayId, $appConfig")
        handler.post {
            this.displayId = displayId
            freeformTaskStackListener = FreeformTaskStackListener(displayId, this)
            SystemServiceHolder.activityTaskManager.registerTaskStackListener(freeformTaskStackListener)
            if (appConfig.taskId != -1) {
                dlog(TAG, "moving taskId=${appConfig.taskId} to freeform display")
                freeformTaskStackListener!!.taskId = appConfig.taskId
                runCatching {
                    // TODO: find a new way for this since getTaskDescription was removed in fwb commit a7cae90a991e
                    // if (SystemServiceHolder.activityTaskManager.getTaskDescription(appConfig.taskId) == null) {
                    //     throw Exception("stale task")
                    // }
                    SystemServiceHolder.activityTaskManager.moveRootTaskToDisplay(appConfig.taskId, displayId)
                }
                .onFailure { e ->
                    Slog.e(TAG, "failed to move task ${appConfig.taskId}: $e, fallback to startApp")
                    startApp()
                }
            } else if (appConfig.userId == -100) {
                if (appConfig.pendingIntent == null) destroy("onDisplayAdd:userId=-100, but pendingIntent is null")
                else {
                    LMOFreeformServiceHolder.startPendingIntent(appConfig.pendingIntent, displayId)
                }
            } else {
                startApp()
            }
        }
    }

    private fun startApp() {
        if (displayId == Display.INVALID_DISPLAY) {
            Slog.e(TAG, "cannot startApp: displayId not yet set!")
            return
        }
        if (LMOFreeformServiceHolder.startApp(context, appConfig, displayId).not())
            destroy("startApp failed")
    }

    override fun onDisplayHasSecureWindowOnScreenChanged(displayId: Int, hasSecureWindowOnScreen: Boolean) {
        if (displayId != this.displayId) return
        dlog(TAG, "onDisplayHasSecureWindowOnScreenChanged: $hasSecureWindowOnScreen")
        handler.post {
            windowParams.flags = if (hasSecureWindowOnScreen) {
                windowParams.flags or WindowManager.LayoutParams.FLAG_SECURE
            } else {
                windowParams.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
            }
            if (::freeformView.isInitialized) {
                freeformView.applySecure(hasSecureWindowOnScreen)
            }
            runCatching { windowManager.updateViewLayout(freeformLayout, windowParams) }
                .onFailure { Slog.e(TAG, "updateViewLayout failed: $it") }
        }
    }

    private fun ensureTouchScratchCapacity(pointerCount: Int) {
        if (touchPointerProperties.size < pointerCount) {
            touchPointerProperties = Array(pointerCount) { MotionEvent.PointerProperties() }
            touchPointerCoords = Array(pointerCount) { MotionEvent.PointerCoords() }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(view: View, event: MotionEvent): Boolean {
        val pointerCount = event.pointerCount
        if (pointerCount <= 0 || displayId == Display.INVALID_DISPLAY) return true
        // Pass every sample on when it arrives. Batched, they wait for this window's next frame, and
        // whether the app still gets them for its own frame is then a race: the content moves in
        // uneven steps although every frame is drawn.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) view.requestUnbufferedDispatch(event)
        val scale = freeformConfig.scale
        ensureTouchScratchCapacity(pointerCount)
        val pointerProperties = touchPointerProperties
        val pointerCoords = touchPointerCoords
        for (i in 0 until pointerCount) {
            event.getPointerProperties(i, pointerProperties[i])
        }

        val xPrecision = if (scale > 0f) event.xPrecision / scale else event.xPrecision
        val yPrecision = if (scale > 0f) event.yPrecision / scale else event.yPrecision
        val historySize = event.historySize
        val actionMasked = event.actionMasked
        val newEvent: MotionEvent
        if (historySize > 0 &&
            (actionMasked == MotionEvent.ACTION_MOVE || actionMasked == MotionEvent.ACTION_HOVER_MOVE)
        ) {
            // Preserve every batched high-rate touch sample and its timestamp so scrolling,
            // fling velocity, and gesture recognition inside the floating app stay fluid.
            for (i in 0 until pointerCount) {
                val coords = pointerCoords[i]
                coords.clear()
                event.getHistoricalPointerCoords(i, 0, coords)
                coords.x *= scale
                coords.y *= scale
            }
            newEvent = MotionEvent.obtain(
                event.downTime,
                event.getHistoricalEventTime(0),
                event.action,
                pointerCount,
                pointerProperties,
                pointerCoords,
                event.metaState,
                event.buttonState,
                xPrecision,
                yPrecision,
                event.deviceId,
                event.edgeFlags,
                event.source,
                event.flags
            )
            for (h in 1 until historySize) {
                for (i in 0 until pointerCount) {
                    val coords = pointerCoords[i]
                    coords.clear()
                    event.getHistoricalPointerCoords(i, h, coords)
                    coords.x *= scale
                    coords.y *= scale
                }
                newEvent.addBatch(event.getHistoricalEventTime(h), pointerCoords, event.metaState)
            }
            for (i in 0 until pointerCount) {
                val coords = pointerCoords[i]
                coords.clear()
                event.getPointerCoords(i, coords)
                coords.x *= scale
                coords.y *= scale
            }
            newEvent.addBatch(event.eventTime, pointerCoords, event.metaState)
        } else {
            for (i in 0 until pointerCount) {
                val coords = pointerCoords[i]
                coords.clear()
                event.getPointerCoords(i, coords)
                coords.x *= scale
                coords.y *= scale
            }
            newEvent = MotionEvent.obtain(
                event.downTime,
                event.eventTime,
                event.action,
                pointerCount,
                pointerProperties,
                pointerCoords,
                event.metaState,
                event.buttonState,
                xPrecision,
                yPrecision,
                event.deviceId,
                event.edgeFlags,
                event.source,
                event.flags
            )
        }
        LMOFreeformServiceHolder.touch(newEvent, displayId)
        newEvent.recycle()
        return true
    }

    /**
     * get freeform screen dimen / freeform view dimen
     */
    private fun populateFreeformConfig() {
        measureSize()
        measureScale()
        context.display.getDisplayInfo(defaultDisplayInfo)
        val targetRefreshRate = resolveTargetRefreshRate(defaultDisplayInfo)
        val framePeriodNanos = (1_000_000_000L / targetRefreshRate).toLong()
        val deadlineNanos =
            if (defaultDisplayInfo.presentationDeadlineNanos > 0L) {
                min(defaultDisplayInfo.presentationDeadlineNanos, framePeriodNanos)
            } else {
                framePeriodNanos
            }
        freeformConfig.apply {
            refreshRate = targetRefreshRate
            presentationDeadlineNanos = deadlineNanos
            dlog(TAG, "populateFreeformConfig: $this")
        }
    }

    private fun resolveTargetRefreshRate(info: DisplayInfo): Float {
        val currentHz = info.refreshRate.takeIf { it > 0f && it.isFinite() } ?: 60f
        val maxSupportedHz =
            info.supportedModes
                ?.maxOfOrNull { it.refreshRate }
                ?.takeIf { it > 0f && it.isFinite() }
                ?: currentHz
        val userPeakHz = runCatching {
            Settings.System.getFloatForUser(
                context.contentResolver,
                Settings.System.PEAK_REFRESH_RATE,
                0f,
                UserHandle.USER_CURRENT,
            )
        }.getOrDefault(0f)
        return if (userPeakHz > 0f && userPeakHz.isFinite()) {
            min(maxSupportedHz, userPeakHz).coerceAtLeast(60f)
        } else {
            max(maxSupportedHz, currentHz).coerceAtLeast(60f)
        }
    }

    private fun loadAppIcon(): Drawable {
        return runCatching { context.packageManager.getApplicationIcon(appConfig.packageName) }
            .getOrElse { err ->
                Slog.e(TAG, "failed to load app icon: $err")
                context.packageManager.defaultActivityIcon
            }
    }

    private fun loadAppLabel(): CharSequence {
        return runCatching {
            val info = context.packageManager.getApplicationInfo(appConfig.packageName, 0)
            context.packageManager.getApplicationLabel(info)
        }.getOrDefault("")
    }

    fun measureSize() {
        val isPortrait = defaultDisplayRotation == Surface.ROTATION_0 ||
                defaultDisplayRotation == Surface.ROTATION_180
        freeformConfig.apply {
            height = (defaultDisplayHeight * (if (isPortrait) 0.4 else 0.7)).roundToInt()
            width = if (isPortrait) {
                (defaultDisplayWidth * 0.7).roundToInt()
            } else {
                // preserving the aspect ratio
                defaultDisplayHeight * defaultDisplayHeight / defaultDisplayWidth
            }
            dlog(TAG, "measureSize: isPortrait=$isPortrait width=$width height=$height")
        }
    }

    /** How many pixels of the freeform display one pixel of a [width] x [height] view is. */
    fun scaleFor(width: Int, height: Int): Float {
        val widthScale = min(defaultDisplayWidth, defaultDisplayHeight) * 1.0f / min(width, height)
        val heightScale = max(defaultDisplayWidth, defaultDisplayHeight) * 1.0f / max(width, height)
        return min(widthScale, heightScale)
    }

    fun measureScale() {
        freeformConfig.apply {
            scale = scaleFor(width, height)
            freeformWidth = (width * scale).roundToInt()
            freeformHeight = (height * scale).roundToInt()
            dlog(TAG, "measureScale: $scale freeformWidth=$freeformWidth freeformHeight=$freeformHeight")
        }
    }

    /**
     * Called in system handler
     */
    @SuppressLint("WrongConstant")
    private fun addFreeformView(): Boolean {
        dlog(TAG, "addFreeformView")
        val tmpFreeformLayout = resourceHolder.getLayout(FREEFORM_LAYOUT)!! ?: return false
        freeformLayout = tmpFreeformLayout
        freeformShell = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "freeformShell")
        freeformRootView = resourceHolder.getLayoutChildViewByTag<FrameLayout>(freeformLayout, "freeform_root") ?: return false
        topBarView = resourceHolder.getLayoutChildViewByTag(freeformLayout, "topBarView") ?: return false
        bottomBarView = resourceHolder.getLayoutChildViewByTag(freeformLayout, "bottomBarView") ?: return false
        minimizedIconContainer = resourceHolder.getLayoutChildViewByTag(freeformLayout, "minimizedIconContainer") ?: return false
        minimizedIconImage = resourceHolder.getLayoutChildViewByTag(freeformLayout, "minimizedIconImage") ?: return false
        val appIconView = resourceHolder.getLayoutChildViewByTag<ImageView>(freeformLayout, "appIconView")
        val appTitleView = resourceHolder.getLayoutChildViewByTag<TextView>(freeformLayout, "appTitleView")
        appIconView?.setImageDrawable(loadAppIcon())
        appTitleView?.text = loadAppLabel()
        val middleView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "middleView") ?: return false
        val moveTouchListener = MoveTouchListener(this)
        topBarView.setOnTouchListener(moveTouchListener)
        middleView.setOnTouchListener(moveTouchListener)
        val leftView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "leftView") ?: return false
        val rightView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "rightView") ?: return false
        val minimizeView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "minimizeView")
        val maximizeView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "maximizeView")
        val hangUpView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "hangUpView")
        val leftScaleView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "leftScaleView") ?: return false
        val rightScaleView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "rightScaleView") ?: return false
        leftView.setOnClickListener(LeftViewClickListener(this))
        if (!(appConfig.packageName == SIDEBAR_PACKAGE && appConfig.activityName == ALL_APP_ACTIVITY)) {
            // Sidebar all apps activity should not be fullscreen and not allowed to be minimized.
            leftView.setOnLongClickListener(LeftViewLongClickListener(this))
            rightView.setOnLongClickListener(RightViewLongClickListener(this))
            rightView.setOnClickListener(RightViewClickListener(this))
            minimizeView?.setOnClickListener(MinimizeViewClickListener(this))
            minimizeView?.setOnLongClickListener(MinimizeViewLongClickListener(this))
            maximizeView?.setOnClickListener(MaximizeViewClickListener(this))
            hangUpView?.setOnClickListener(HangUpViewClickListener(this))
        } else {
            minimizeView?.visibility = View.GONE
            maximizeView?.visibility = View.GONE
            hangUpView?.visibility = View.GONE
        }
        leftScaleView.setOnTouchListener(ScaleTouchListener(this, false))
        rightScaleView.setOnTouchListener(ScaleTouchListener(this))

        freeformView = FreeformSurfaceView(context).apply {
            targetRefreshRate = freeformConfig.refreshRate
            highRefreshEnabled = freeformConfig.refreshRate > 60.5f
            setOnTouchListener(this@FreeformWindow)
            holder.setFixedSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
            holder.addCallback(this@FreeformWindow)
        }
        freeformRootView.layoutParams = freeformRootView.layoutParams.apply {
            width = freeformConfig.width
            height = freeformConfig.height
        }
        freeformRootView.addView(freeformView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        windowParams.apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            preferredRefreshRate = freeformConfig.refreshRate
            preferredMinDisplayRefreshRate =
                if (freeformConfig.refreshRate > 60.5f) freeformConfig.refreshRate else 0f
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            format = PixelFormat.RGBA_8888
            windowAnimations = 0
            // The window manager would animate every position a finger drags the window to, a step
            // behind it, and would not apply a new position together with a new size
            setCanPlayMoveAnimation(false)
        }
        runCatching {
            windowManager.addView(freeformLayout, windowParams)
            FreeformAnimation.playEnterAnimation(freeformShell ?: freeformLayout, freeformView)
            SystemServiceHolder.windowManager.watchRotation(rotationWatcher, Display.DEFAULT_DISPLAY)
            windowManagerInt.registerDisplaySecureContentListener(this)
        }.onFailure {
            Slog.e(TAG, "addView failed: $it")
            return false
        }
        return true
    }

    /**
     * Called in system handler
     */
    @SuppressLint("ClickableViewAccessibility")
    fun handleHangUp() {
        dlog(TAG, "handleHangUp isHangUp=${freeformConfig.isHangUp}")
        resizer.cancel()
        stopMoving()
        if (freeformConfig.isHangUp) {
            freeformConfig.apply {
                inHangUpX = windowParams.x
                inHangUpY = windowParams.y
            }
            windowParams.apply {
                x = freeformConfig.notInHangUpX
                y = freeformConfig.notInHangUpY
                width = WindowManager.LayoutParams.WRAP_CONTENT
                height = WindowManager.LayoutParams.WRAP_CONTENT
                preferredRefreshRate = freeformConfig.refreshRate
                preferredMinDisplayRefreshRate =
                    if (freeformConfig.refreshRate > 60.5f) freeformConfig.refreshRate else 0f
                flags = flags or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            }
            freeformRootView.layoutParams = freeformRootView.layoutParams.apply {
                width = freeformConfig.width
                height = freeformConfig.height
            }
            runCatching { windowManager.updateViewLayout(freeformLayout, windowParams) }
                .onFailure { Slog.e(TAG, "handleHangUp restore failed: $it") }
            minimizedIconContainer.setOnTouchListener(null)
            minimizedIconContainer.visibility = View.GONE
            if (freeformShell != null) {
                freeformShell!!.visibility = View.VISIBLE
                FreeformAnimation.playEnterAnimation(freeformShell!!, freeformView)
            } else {
                freeformRootView.visibility = View.VISIBLE
                topBarView.visibility = View.VISIBLE
                bottomBarView.visibility = View.VISIBLE
            }
            freeformView.highRefreshEnabled = freeformConfig.refreshRate > 60.5f
            freeformConfig.isHangUp = false
            freeformView.setOnTouchListener(this)
        } else {
            freeformConfig.apply {
                notInHangUpX = windowParams.x
                notInHangUpY = windowParams.y
            }
            if (freeformShell != null) {
                freeformShell!!.visibility = View.GONE
            } else {
                topBarView.visibility = View.GONE
                bottomBarView.visibility = View.GONE
                freeformRootView.visibility = View.GONE
            }
            minimizedIconContainer.visibility = View.VISIBLE
            minimizedIconContainer.setOnTouchListener(MinimizedIconTouchListener(this))
            windowParams.preferredRefreshRate = 0f
            windowParams.preferredMinDisplayRefreshRate = 0f
            windowParams.flags = windowParams.flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()
            freeformView.highRefreshEnabled = false
            freeformConfig.isHangUp = true
            toMinimizedIcon()
        }
    }

    /**
     * Called in system handler
     */
    fun toMinimizedIcon() {
        val appIcon = loadAppIcon()
        val containerWidth = MINIMIZED_CONTAINER_WIDTH_DP.dpToPx(context).roundToInt()
        val containerHeight = MINIMIZED_CONTAINER_HEIGHT_DP.dpToPx(context).roundToInt()
        val peekOffset = MINIMIZED_PEEK_OFFSET_DP.dpToPx(context).roundToInt()
        minimizedIconImage.setImageDrawable(appIcon)
        windowParams.apply {
            width = containerWidth
            height = containerHeight
            x = if (freeformConfig.inHangUpX != -1) freeformConfig.inHangUpX
                else defaultDisplayWidth / 2 - containerWidth / 2 + peekOffset
            y = if (freeformConfig.inHangUpY != -1) freeformConfig.inHangUpY
                else (-defaultDisplayHeight / 2 * 0.7).roundToInt()
        }
        runCatching { windowManager.updateViewLayout(freeformLayout, windowParams) }
            .onFailure { Slog.e(TAG, "$it") }
    }

    /**
     * Called in uiHandler
     */
    fun makeSureFreeformInScreen() {
        if (freeformConfig.isHangUp) return
        val maxWidth = defaultDisplayWidth
        val maxHeight = (defaultDisplayHeight * 0.9).roundToInt()
        if (freeformRootView.layoutParams.width > maxWidth || freeformRootView.layoutParams.height > maxHeight) {
            freeformRootView.layoutParams = freeformRootView.layoutParams.apply {
                width = min(freeformRootView.width, maxWidth)
                height = min(freeformRootView.height, maxHeight)
            }
        }
        stopMoving()
        if (windowParams.x < -(defaultDisplayWidth / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.x, -(defaultDisplayWidth / 2), 300, true, this)
        else if (windowParams.x > (defaultDisplayWidth / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.x, (defaultDisplayWidth / 2), 300, true, this)
        if (windowParams.y < -(defaultDisplayHeight / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.y, -(defaultDisplayHeight / 2), 300, false, this)
        else if (windowParams.y > (defaultDisplayHeight / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.y, (defaultDisplayHeight / 2), 300, false, this)
    }

    /** Runs [animator], which moves the window, until it ends or something else takes over. */
    internal fun startMoving(animator: Animator) {
        moveAnimators += animator
        animator.start()
    }

    /** Ends the animations that move the window, which would fight with a finger. */
    internal fun stopMoving() {
        moveAnimators.forEach { it.cancel() }
        moveAnimators.clear()
    }

    fun resizeFreeformDisplay() {
        val targetWidth = freeformConfig.freeformWidth
        val targetHeight = freeformConfig.freeformHeight
        val targetDpi = freeformConfig.densityDpi
        if (handler.looper.isCurrentThread) {
            freeformView.holder.setFixedSize(targetWidth, targetHeight)
        } else {
            handler.post {
                if (!destroyed.get()) {
                    freeformView.holder.setFixedSize(targetWidth, targetHeight)
                }
            }
        }
        workerHandler.post {
            if (!destroyed.get()) {
                LMOFreeformServiceHolder.resizeFreeform(
                    this@FreeformWindow,
                    targetWidth,
                    targetHeight,
                    targetDpi
                )
            }
        }
    }

    /** The largest size a finger or an app may give the app's view. */
    internal val maxWidth get() = (defaultDisplayWidth * 0.94f).roundToInt()
    internal val maxHeight get() = (defaultDisplayHeight * 0.85f).roundToInt()

    /**
     * The app asked for [requested] (ActivityInfo.screenOrientation): a video that goes full screen
     * or a game. Turns the window with it, and back when the app no longer asks for landscape.
     */
    fun onOrientationRequested(requested: Int) {
        dlog(TAG, "onOrientationRequested: $requested")
        val turned = when {
            ActivityInfo.isFixedOrientationLandscape(requested) -> turnToLandscape()
            ActivityInfo.isFixedOrientationPortrait(requested) -> turnToPortrait()
            // It keeps what it has
            requested == ActivityInfo.SCREEN_ORIENTATION_LOCKED ||
                requested == ActivityInfo.SCREEN_ORIENTATION_BEHIND -> false
            else -> sizeBeforeLandscape != null && turnToPortrait()
        }
        if (!turned) return
        changeOrientation()
        // The display has to turn too: with its old size it fits the app into the middle and the
        // window then stretches that
        measureScale()
        resizeFreeformDisplay()
        makeSureFreeformInScreen()
    }

    private fun turnToLandscape(): Boolean {
        val before = Size(freeformConfig.width, freeformConfig.height)
        if (before.width >= before.height) return false
        turnTo(before.height, before.width)
        sizeBeforeLandscape = before
        return true
    }

    private fun turnToPortrait(): Boolean {
        val before = sizeBeforeLandscape
        sizeBeforeLandscape = null
        if (freeformConfig.width <= freeformConfig.height) return false
        if (before != null) turnTo(before.width, before.height)
        else turnTo(freeformConfig.height, freeformConfig.width)
        return true
    }

    /** Gives the view [width] x [height], smaller in the same shape when that does not fit. */
    private fun turnTo(width: Int, height: Int) {
        val fit = min(1f, min(maxWidth.toFloat() / width, maxHeight.toFloat() / height))
        freeformConfig.width = (width * fit).roundToInt()
        freeformConfig.height = (height * fit).roundToInt()
    }

    /**
     * Change freeform orientation
     * Called in system handler
     */
    fun changeOrientation() {
        if (freeformConfig.isHangUp) return
        resizer.cancel()
        freeformRootView.layoutParams = freeformRootView.layoutParams.apply {
            width = freeformConfig.width
            height = freeformConfig.height
        }
    }

    fun getFreeformId(): String {
        return "${appConfig.packageName},${appConfig.activityName},${appConfig.userId}"
    }

    /**
     * Runs [action] on the thread that owns this window's views.
     */
    fun postOnHandler(action: FreeformWindow.() -> Unit) {
        handler.post { action() }
    }

    /**
     * Runs [action] off the window handler, for calls that can block. See [workerThread].
     */
    fun postOnWorkerHandler(action: FreeformWindow.() -> Unit) {
        workerHandler.post { action() }
    }

    fun maximizeToFullscreen() {
        dlog(TAG, "maximizeToFullscreen()")
        handler.post {
            if (isMinimizing || destroyed.get()) return@post
            val taskId = freeformTaskStackListener?.taskId ?: -1
            if (taskId == -1) {
                Slog.e(TAG, "maximizeToFullscreen: taskId is -1, cannot move")
                return@post
            }
            resizer.cancel()
            // Drop FLAG_ALT_FOCUSABLE_IM and touch interception immediately so the dying overlay
            // cannot hijack the default display's IME layering target while the task reparents.
            val prevFlags = windowParams.flags
            val prevRefreshRate = windowParams.preferredRefreshRate
            val prevMinRefreshRate = windowParams.preferredMinDisplayRefreshRate
            windowParams.preferredRefreshRate = 0f
            windowParams.preferredMinDisplayRefreshRate = 0f
            windowParams.flags = (windowParams.flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()) or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            runCatching { windowManager.updateViewLayout(freeformLayout, windowParams) }
                .onFailure { Slog.e(TAG, "maximizeToFullscreen updateViewLayout failed: $it") }
            freeformView.highRefreshEnabled = false
            workerHandler.post {
                runCatching {
                    SystemServiceHolder.activityTaskManager.moveRootTaskToDisplay(
                        taskId,
                        Display.DEFAULT_DISPLAY,
                    )
                }.onFailure {
                    Slog.e(TAG, "moveRootTaskToDisplay failed: $it")
                    handler.post {
                        if (!destroyed.get()) {
                            windowParams.flags = prevFlags
                            windowParams.preferredRefreshRate = prevRefreshRate
                            windowParams.preferredMinDisplayRefreshRate = prevMinRefreshRate
                            freeformView.highRefreshEnabled = freeformConfig.refreshRate > 60.5f
                            runCatching { windowManager.updateViewLayout(freeformLayout, windowParams) }
                        }
                    }
                }
            }
        }
    }

    fun minimizeToRecents() {
        dlog(TAG, "minimizeToRecents()")
        handler.post {
            if (isMinimizing || destroyed.get()) return@post
            val taskId = freeformTaskStackListener?.taskId ?: -1
            if (taskId == -1) {
                Slog.w(TAG, "minimizeToRecents: taskId is -1, destroying window")
                destroy("minimizeToRecents: taskId is -1", shouldRemoveTask = false)
                return@post
            }
            isMinimizing = true
            resizer.cancel()
            // Stop intercepting touches, release IME layering eligibility, and drop preferred
            // refresh rate immediately while animating out.
            windowParams.preferredRefreshRate = 0f
            windowParams.preferredMinDisplayRefreshRate = 0f
            windowParams.flags = (windowParams.flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()) or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            runCatching { windowManager.updateViewLayout(freeformLayout, windowParams) }
                .onFailure { Slog.e(TAG, "minimizeToRecents updateViewLayout failed: $it") }
            freeformView.highRefreshEnabled = false
            handler.removeCallbacks(minimizeFallbackRunnable)
            handler.postDelayed(minimizeFallbackRunnable, MINIMIZE_FALLBACK_WAIT_MS)
            // Keep SurfaceView attached (INVISIBLE, not GONE) after the quick fade so the WM
            // reparent transition completes cleanly before releasing the virtual display.
            FreeformAnimation.playExitAnimation(freeformShell ?: freeformLayout, freeformView) {
                freeformLayout.visibility = View.INVISIBLE
            }
            workerHandler.post {
                runCatching {
                    SystemServiceHolder.activityTaskManager.moveRootTaskToDisplayOnTopOrBottom(
                        taskId,
                        Display.DEFAULT_DISPLAY,
                        false,
                    )
                }.onFailure { exception ->
                    Slog.e(TAG, "minimizeToRecents moveRootTaskToDisplayOnTopOrBottom failed", exception)
                    handler.post {
                        destroy(
                            "minimizeToRecents fallback",
                            shouldRemoveTask = false,
                            delayDisplayRelease = true,
                        )
                    }
                }
            }
        }
    }

    fun close() {
        dlog(TAG, "close()")
        workerHandler.post {
            runCatching {
                SystemServiceHolder.activityTaskManager.removeTask(freeformTaskStackListener!!.taskId)
                handler.removeCallbacks(destroyRunnable)
                handler.postDelayed(destroyRunnable, WINDOW_DESTROY_WAIT_MS)
            }.onFailure { exception ->
                Slog.e(TAG, "removeTask failed: ", exception)
                destroy("window.close() fallback")
            }
        }
    }

    fun removeView(runDestroy: Boolean = true) {
        dlog(TAG, "removeView($runDestroy)")
        handler.removeCallbacks(destroyRunnable)
        handler.post {
            runCatching {
                windowManager.removeViewImmediate(freeformLayout)
                dlog(TAG, "removeView success")
            }.onFailure { exception ->
                Slog.e(TAG, "removeView failed $exception")
            }
        }
        // wait for onTaskRemoved(), but take it into our own hands in case its never triggered.
        if (runDestroy)
            handler.postDelayed(destroyRunnable, WINDOW_DESTROY_WAIT_MS)
    }

    fun destroy(
        callReason: String,
        shouldRemoveTask: Boolean = false,
        delayDisplayRelease: Boolean = false,
    ) {
        if (!destroyed.compareAndSet(false, true)) return
        Slog.i(TAG, "destroy ${getFreeformId()}, displayId=$displayId callReason: $callReason")
        handler.removeCallbacks(destroyRunnable)
        handler.removeCallbacks(minimizeFallbackRunnable)
        freeformTaskStackListener?.let {
            SystemServiceHolder.activityTaskManager.unregisterTaskStackListener(it)
        }
        SystemServiceHolder.windowManager.removeRotationWatcher(rotationWatcher)
        FreeformWindowManager.removeWindow(getFreeformId())
        windowManagerInt.unregisterDisplaySecureContentListener(this)
        // A task moving to another display still hangs from this display's hierarchy until the
        // transition finishes, so let that settle before pulling the display out from under it.
        workerHandler.removeCallbacks(releaseDisplayRunnable)
        workerHandler.postDelayed(releaseDisplayRunnable,
            if (delayDisplayRelease) DISPLAY_RELEASE_DELAY_MS else 0)
        freeformTaskStackListener?.taskId?.let {
            if (it != -1 && shouldRemoveTask) {
                Slog.i(TAG, "destroy: remove taskId $it again")
                runCatching { SystemServiceHolder.activityTaskManager.removeTask(it) }
            }
        }
    }
}
