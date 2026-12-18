package com.libremobileos.freeform.server.ui

import android.content.Context
import android.graphics.PixelFormat
import android.provider.Settings
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceView

class FreeformSurfaceView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : SurfaceView(context, attrs) {

    var highRefreshEnabled: Boolean = true
        set(value) {
            field = value
            applyFrameRatePreference()
        }

    var targetRefreshRate: Float = 0f
        set(value) {
            field = value
            applyFrameRatePreference()
        }

    init {
        // Use 32-bit opaque RGBX_8888 instead of SurfaceView's default 16-bit RGB_565
        // so colors stay banding-free while allowing zero-blend HWC overlay composition.
        holder.setFormat(PixelFormat.RGBX_8888)
        applyFrameRatePreference()
    }

    private fun applyFrameRatePreference() {
        val desired = when {
            !highRefreshEnabled -> REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE
            targetRefreshRate > 60.5f -> targetRefreshRate
            else -> REQUESTED_FRAME_RATE_CATEGORY_HIGH
        }
        super.setRequestedFrameRate(desired)
        applySurfaceFrameRate()
    }

    fun applySurfaceFrameRate() {
        val surface = holder.surface ?: return
        if (!surface.isValid) return
        val rate = if (highRefreshEnabled && targetRefreshRate > 60.5f) targetRefreshRate else 0f
        runCatching {
            surface.setFrameRate(
                rate,
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
            )
        }
    }

    fun applySurfaceAlpha(alpha: Float) {
        val sc = surfaceControl ?: return
        if (!sc.isValid) return
        val clamped = alpha.coerceIn(0f, 1f)
        SurfaceControl.Transaction().use { t ->
            t.setAlpha(sc, clamped)
            val vri = viewRootImpl
            if (vri != null) {
                vri.applyTransactionOnDraw(t)
            } else {
                t.apply()
            }
        }
    }

    fun applySecure(isSecure: Boolean) {
        setSecure(isSecure)
        val blastSc = renderingSurfaceControl ?: return
        if (!blastSc.isValid) return
        val ignoreSecure = Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.WINDOW_IGNORE_SECURE,
            0
        ) == 1
        val effectiveSecure = isSecure && !ignoreSecure
        SurfaceControl.Transaction().use { t ->
            t.setSecure(blastSc, effectiveSecure)
            val vri = viewRootImpl
            if (vri != null) {
                vri.applyTransactionOnDraw(t)
            } else {
                t.apply()
            }
        }
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchGenericPointerEvent(event: MotionEvent?): Boolean {
        return super.dispatchGenericPointerEvent(event)
    }
}
