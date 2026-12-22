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
    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                window.stopMoving()
                downX = event.rawX
                downY = event.rawY
                startX = window.windowParams.x
                startY = window.windowParams.y
            }
            MotionEvent.ACTION_MOVE -> {
                // From where the finger went down: adding up rounded steps drifts away from it
                runCatching {
                    window.windowManager.updateViewLayout(window.freeformLayout, window.windowParams.apply {
                        x = startX + (event.rawX - downX).roundToInt()
                        y = startY + (event.rawY - downY).roundToInt()
                    })
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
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

/**
 * Resizes the window by a bottom corner, see [FreeformResizer].
 */
class ScaleTouchListener(
    private val window: FreeformWindow,
    private val isRight: Boolean = true
) : View.OnTouchListener {
    private var startX = 0f
    private var startY = 0f
    private var resizing = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.rawX
                startY = event.rawY
                resizing = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!resizing) {
                    val slop = ViewConfiguration.get(v.context).scaledTouchSlop / 2
                    if (abs(event.rawX - startX) < slop && abs(event.rawY - startY) < slop) return true
                    resizing = window.resizer.begin(isRight)
                    if (!resizing) return true
                    // The corner starts to follow from here, without a jump
                    startX = event.rawX
                    startY = event.rawY
                }
                window.resizer.update(event.rawX - startX, event.rawY - startY)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (resizing) window.resizer.release()
                resizing = false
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
