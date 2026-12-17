package com.libremobileos.freeform.server.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.TextureView

/**
 * @author KindBrave
 * @since 2023/9/16
 */
class FreeformTextureView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : TextureView(context, attrs) {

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
        applyFrameRatePreference()
    }

    private fun applyFrameRatePreference() {
        val desired = when {
            !highRefreshEnabled -> REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE
            targetRefreshRate > 60.5f -> targetRefreshRate
            else -> REQUESTED_FRAME_RATE_CATEGORY_HIGH
        }
        super.setRequestedFrameRate(desired)
    }

    override fun setRequestedFrameRate(frameRate: Float) {
        if (!highRefreshEnabled) {
            super.setRequestedFrameRate(frameRate)
            return
        }
        // Prevent TextureView's internal SurfaceTexture listener from downgrading a 120Hz
        // virtual display back to NORMAL (60Hz) when frames arrive without an explicit rate.
        val effective = when {
            frameRate.isNaN() || frameRate == 0f || frameRate == REQUESTED_FRAME_RATE_CATEGORY_NORMAL -> {
                if (targetRefreshRate > 60.5f) targetRefreshRate else REQUESTED_FRAME_RATE_CATEGORY_HIGH
            }
            frameRate > 0f && targetRefreshRate > 60.5f -> maxOf(frameRate, targetRefreshRate)
            else -> frameRate
        }
        super.setRequestedFrameRate(effective)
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
