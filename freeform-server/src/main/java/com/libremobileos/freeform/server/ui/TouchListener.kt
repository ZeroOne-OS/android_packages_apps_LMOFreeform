package com.libremobileos.freeform.server.ui

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.libremobileos.freeform.server.LMOFreeformServiceHolder
import com.libremobileos.freeform.server.util.dpToPx
import kotlin.math.abs
import kotlin.math.roundToInt

class MoveTouchListener(
    private val window: FreeformWindow
) : View.OnTouchListener {
    private var startX = 0.0f
    private var startY = 0.0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> {
                runCatching {
                    window.windowManager.updateViewLayout(window.freeformLayout, window.windowParams.apply {
                        x = (x + event.rawX - startX).roundToInt()
                        y = (y + event.rawY - startY).roundToInt()
                    })
                }
                startX = event.rawX
                startY = event.rawY
            }
            MotionEvent.ACTION_UP -> {
                window.makeSureFreeformInScreen()
            }
        }
        return true
    }
}

class LeftViewClickListener(private val window: FreeformWindow) : View.OnClickListener {
    override fun onClick(v: View) {
        window.close()
    }
}

/**
 * Expand floating window to full screen on default display.
 */
class LeftViewLongClickListener(private val window: FreeformWindow) : View.OnLongClickListener {
    override fun onLongClick(v: View): Boolean {
        window.maximizeToFullscreen()
        return true
    }
}

class MaximizeViewClickListener(private val window: FreeformWindow) : View.OnClickListener {
    override fun onClick(v: View) {
        window.maximizeToFullscreen()
    }
}

class HangUpViewClickListener(private val window: FreeformWindow) : View.OnClickListener {
    override fun onClick(v: View) {
        window.postOnHandler {
            handleHangUp()
        }
    }
}

/**
 * Collapse floating window into edge bubble on long-press.
 */
class RightViewLongClickListener(private val window: FreeformWindow) : View.OnLongClickListener {
    override fun onLongClick(v: View): Boolean {
        window.postOnHandler {
            handleHangUp()
        }
        return true
    }
}

class RightViewClickListener(private val window: FreeformWindow) : View.OnClickListener {
    override fun onClick(v: View) {
        LMOFreeformServiceHolder.back(window.displayId)
    }
}

class MinimizeViewClickListener(private val window: FreeformWindow) : View.OnClickListener {
    override fun onClick(v: View) {
        window.minimizeToRecents()
    }
}

class MinimizeViewLongClickListener(private val window: FreeformWindow) : View.OnLongClickListener {
    override fun onLongClick(v: View): Boolean {
        window.postOnHandler {
            handleHangUp()
        }
        return true
    }
}

class ScaleTouchListener(
    private val window: FreeformWindow,
    private val isRight: Boolean = true
) : View.OnTouchListener {
    private var startX = 0.0f
    private var startY = 0.0f

    companion object {
        private const val MIN_WINDOW_WIDTH_DP = 200
        private const val MIN_WINDOW_HEIGHT_DP = 260
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> {
                val minW = MIN_WINDOW_WIDTH_DP.dpToPx(v.context).roundToInt()
                val minH = MIN_WINDOW_HEIGHT_DP.dpToPx(v.context).roundToInt()
                val maxW = (window.defaultDisplayWidth * 0.94f).roundToInt().coerceAtLeast(minW)
                val maxH = (window.defaultDisplayHeight * 0.85f).roundToInt().coerceAtLeast(minH)
                window.freeformRootView.layoutParams = window.freeformRootView.layoutParams.apply {
                    val xDelta = if (isRight) (event.rawX - startX) else (startX - event.rawX)
                    val yDelta = event.rawY - startY
                    width = (window.freeformRootView.width + xDelta).roundToInt().coerceIn(minW, maxW)
                    height = (window.freeformRootView.height + yDelta).roundToInt().coerceIn(minH, maxH)
                }
                startX = event.rawX
                startY = event.rawY
            }
            MotionEvent.ACTION_UP -> {
                if (window.freeformView.surfaceTexture != null) {
                    window.freeformConfig.width = window.freeformRootView.layoutParams.width
                    window.freeformConfig.height = window.freeformRootView.layoutParams.height
                    window.postOnHandler { makeSureFreeformInScreen() }
                    window.measureScale()
                    window.resizeFreeformDisplay()
                }
            }
        }
        return true
    }
}

class MinimizedIconTouchListener(private val window: FreeformWindow) : View.OnTouchListener {
    private var startRawY = 0f
    private var startWindowY = 0
    private var hasMoved = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startRawY = event.rawY
                startWindowY = window.windowParams.y
                hasMoved = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.rawY - startRawY
                if (abs(dy) > ViewConfiguration.get(v.context).scaledTouchSlop) {
                    hasMoved = true
                }
                val iconSizePx = window.windowParams.height
                val maxY = window.defaultDisplayHeight / 2 - iconSizePx / 2
                val minY = -(window.defaultDisplayHeight / 2 - iconSizePx / 2)
                runCatching {
                    window.windowManager.updateViewLayout(window.freeformLayout, window.windowParams.apply {
                        y = (startWindowY + dy).roundToInt().coerceIn(minY, maxY)
                    })
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!hasMoved) {
                    window.postOnHandler { handleHangUp() }
                }
            }
        }
        return true
    }
}
