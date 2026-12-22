package com.libremobileos.freeform.server.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.util.Slog
import android.view.Gravity
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import com.libremobileos.freeform.server.util.dpToPx
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Resizing by a bottom corner: the corner follows the finger, the opposite one stays where it is
 * and the app stays live and in proportion.
 *
 * The app only takes a new size when the finger is lifted, because every new size makes it lay
 * itself out again (or restart). Until then its picture is shown at the scale it will have at the
 * new size, cut off or with the frame's color beside it, never stretched. When the finger is lifted
 * the last picture covers the app until it has drawn itself at the new size.
 *
 * A window that wraps its content and is centered grows to both sides and needs a new surface for
 * every step. So the window is as large as the display while a finger resizes it, and only the
 * frame inside moves and grows, which costs no more than a layout per frame.
 *
 * Everything runs on the thread that owns the window's views.
 */
class FreeformResizer(private val window: FreeformWindow) {

    /** A resize from the first move until the app has been given its new size. */
    private class Stage(
        val isRight: Boolean,
        /** Where the frame was on the screen. */
        val left: Int,
        val top: Int,
        val shellWidth: Int,
        /** The size of the app's view, the window around it and the window's position. */
        val startWidth: Int,
        val startHeight: Int,
        val windowWidth: Int,
        val windowHeight: Int,
        val windowX: Int,
        val windowY: Int,
        /** Twice the point the window's position is counted from, to keep the half pixel. */
        val originX: Int,
        val originY: Int,
        /** From the frame to the edge of the window: its margin. */
        val inset: Int,
        val insetTop: Int,
    ) {
        var width = startWidth
        var height = startHeight
        var released = false

        /** The left edge of the frame when it is [shellWidth] wide. */
        fun leftFor(shellWidth: Int) = if (isRight) left else left + this.shellWidth - shellWidth
    }

    private var stage: Stage? = null
    private var cover: View? = null
    private val location = IntArray(2)

    private val placeShell = ViewTreeObserver.OnPreDrawListener {
        val s = stage
        val shell = window.freeformShell
        if (s != null && shell != null) {
            // Before the frame is drawn, so the position belongs to the size it was laid out with
            window.freeformLayout.getLocationOnScreen(location)
            shell.translationX = (s.leftFor(shell.width) - location[0] - shell.left).toFloat()
            shell.translationY = (s.top - location[1] - shell.top).toFloat()
        }
        true
    }

    /** @return false when it cannot start now; the next move may try again. */
    fun begin(isRight: Boolean): Boolean {
        val shell = window.freeformShell ?: return false
        val layout = window.freeformLayout
        if (stage != null || window.freeformConfig.isHangUp || layout.isLayoutRequested) return false
        removeCover()
        window.stopMoving()
        shell.animate().cancel()
        shell.alpha = 1f
        shell.scaleX = 1f
        shell.scaleY = 1f

        val params = window.windowParams
        layout.getLocationOnScreen(location)
        stage = Stage(
            isRight = isRight,
            left = location[0] + shell.left,
            top = location[1] + shell.top,
            shellWidth = shell.width,
            startWidth = window.freeformRootView.width,
            startHeight = window.freeformRootView.height,
            windowWidth = layout.width,
            windowHeight = layout.height,
            windowX = params.x,
            windowY = params.y,
            originX = 2 * (location[0] - params.x) + layout.width,
            originY = 2 * (location[1] - params.y) + layout.height,
            inset = shell.left,
            insetTop = shell.top,
        )
        // Past the edges, as the window is centered between the system bars and not on the display
        val margin = STAGE_MARGIN_DP.dpToPx(window.context).roundToInt()
        params.apply {
            x = 0
            y = 0
            width = window.defaultDisplayWidth + 2 * margin
            height = window.defaultDisplayHeight + 2 * margin
        }
        layout.viewTreeObserver.addOnPreDrawListener(placeShell)
        updateWindow()
        return true
    }

    /** The finger is [dx], [dy] away from where the resize began. */
    fun update(dx: Float, dy: Float) {
        val s = stage ?: return
        if (s.released) return
        val minWidth = MIN_WINDOW_WIDTH_DP.dpToPx(window.context).roundToInt()
        val minHeight = MIN_WINDOW_HEIGHT_DP.dpToPx(window.context).roundToInt()
        val maxWidth = (window.defaultDisplayWidth * 0.94f).roundToInt().coerceAtLeast(minWidth)
        val maxHeight = (window.defaultDisplayHeight * 0.85f).roundToInt().coerceAtLeast(minHeight)
        val width = (s.startWidth + if (s.isRight) dx else -dx).roundToInt().coerceIn(minWidth, maxWidth)
        val height = (s.startHeight + dy).roundToInt().coerceIn(minHeight, maxHeight)
        if (width == s.width && height == s.height) return
        s.width = width
        s.height = height
        setAppSize(width, height)
        // The app's picture at the scale it gets with this size, from the top left
        val scale = window.scaleFor(width, height)
        window.freeformView.layoutParams = FrameLayout.LayoutParams(
            ceil(window.freeformConfig.freeformWidth / scale).toInt(),
            ceil(window.freeformConfig.freeformHeight / scale).toInt(),
            Gravity.TOP or Gravity.LEFT,
        )
    }

    /** The finger is up: gives the app its new size. */
    fun release() {
        val s = stage ?: return
        if (s.released) return
        s.released = true
        if (s.width == s.startWidth && s.height == s.startHeight) {
            commit(s, null)
            return
        }
        val view = window.freeformView
        val picture = runCatching {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(view, bitmap, { result ->
                commit(s, bitmap.takeIf { result == PixelCopy.SUCCESS })
            }, window.handler)
        }.onFailure { Slog.w(TAG, "no picture of the app: $it") }
        // Without a picture (or when it takes too long) the app is seen while it resizes
        if (picture.isSuccess) window.handler.postDelayed({ commit(s, null) }, PICTURE_TIMEOUT_MS)
        else commit(s, null)
    }

    private fun commit(s: Stage, picture: Bitmap?) {
        if (stage !== s) return
        val changed = s.width != s.startWidth || s.height != s.startHeight
        val shellWidth = s.shellWidth + s.width - s.startWidth
        val windowWidth = s.windowWidth + s.width - s.startWidth
        val windowHeight = s.windowHeight + s.height - s.startHeight
        if (changed) {
            window.freeformConfig.width = s.width
            window.freeformConfig.height = s.height
            window.measureScale()
        }
        if (picture != null) showCover(picture)
        leaveStage(
            x = s.leftFor(shellWidth) - s.inset - (s.originX - windowWidth) / 2,
            y = s.top - s.insetTop - (s.originY - windowHeight) / 2,
        )
        if (changed) window.resizeFreeformDisplay()
        window.makeSureFreeformInScreen()
    }

    /** Drops a resize that is under way and what is left of the last one. */
    fun cancel() {
        removeCover()
        val s = stage ?: return
        setAppSize(s.startWidth, s.startHeight)
        leaveStage(s.windowX, s.windowY)
    }

    private fun leaveStage(x: Int, y: Int) {
        stage = null
        window.freeformLayout.viewTreeObserver.removeOnPreDrawListener(placeShell)
        window.freeformShell?.apply {
            translationX = 0f
            translationY = 0f
        }
        window.freeformView.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        window.windowParams.apply {
            this.x = x
            this.y = y
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
        }
        updateWindow()
    }

    private fun setAppSize(width: Int, height: Int) {
        window.freeformRootView.layoutParams = window.freeformRootView.layoutParams.also {
            it.width = width
            it.height = height
        }
    }

    private fun updateWindow() {
        runCatching { window.windowManager.updateViewLayout(window.freeformLayout, window.windowParams) }
            .onFailure { Slog.e(TAG, "updateViewLayout failed: $it") }
    }

    private fun showCover(picture: Bitmap) {
        removeCover()
        val image = ImageView(window.context).apply {
            setImageBitmap(picture)
            scaleType = ImageView.ScaleType.FIT_XY
        }
        val view = FrameLayout(window.context).apply {
            setBackgroundColor((window.topBarView.background as? ColorDrawable)?.color ?: Color.BLACK)
            addView(image, FrameLayout.LayoutParams(picture.width, picture.height, Gravity.TOP or Gravity.LEFT))
        }
        cover = view
        window.freeformRootView.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        view.animate()
            .alpha(0f)
            .setStartDelay(COVER_HOLD_MS)
            .setDuration(COVER_FADE_MS)
            .withEndAction { if (cover === view) removeCover() }
            .start()
    }

    private fun removeCover() {
        val view = cover ?: return
        cover = null
        view.animate().cancel()
        window.freeformRootView.removeView(view)
    }

    private companion object {
        const val TAG = "LMOFreeform/FreeformResizer"
        const val MIN_WINDOW_WIDTH_DP = 200
        const val MIN_WINDOW_HEIGHT_DP = 260
        const val STAGE_MARGIN_DP = 64
        const val PICTURE_TIMEOUT_MS = 120L
        // Most apps have drawn their new size by then
        const val COVER_HOLD_MS = 260L
        const val COVER_FADE_MS = 160L
    }
}
