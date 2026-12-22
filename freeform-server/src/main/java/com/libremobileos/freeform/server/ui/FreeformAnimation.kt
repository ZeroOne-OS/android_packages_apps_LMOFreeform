package com.libremobileos.freeform.server.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.PathInterpolator

object FreeformAnimation {
    private val emphasizedDecelerate = PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f)
    private val emphasizedAccelerate = PathInterpolator(0.3f, 0.0f, 0.8f, 0.15f)

    fun playEnterAnimation(target: View, surfaceView: FreeformSurfaceView? = null) {
        target.animate().cancel()
        target.alpha = 0f
        target.scaleX = 0.92f
        target.scaleY = 0.92f
        surfaceView?.applySurfaceAlpha(0f)
        target.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(220L)
            .setInterpolator(emphasizedDecelerate)
            .setUpdateListener { surfaceView?.applySurfaceAlpha(target.alpha) }
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    target.animate().setListener(null).setUpdateListener(null)
                    surfaceView?.applySurfaceAlpha(1f)
                }
                override fun onAnimationCancel(animation: Animator) {
                    target.animate().setListener(null).setUpdateListener(null)
                    surfaceView?.applySurfaceAlpha(1f)
                }
            })
            .start()
    }

    fun playExitAnimation(
        target: View,
        surfaceView: FreeformSurfaceView? = null,
        onEnd: () -> Unit
    ) {
        target.animate().cancel()
        target.animate()
            .alpha(0f)
            .scaleX(0.90f)
            .scaleY(0.90f)
            .setDuration(110L)
            .setInterpolator(emphasizedAccelerate)
            .setUpdateListener { surfaceView?.applySurfaceAlpha(target.alpha) }
            .setListener(object : AnimatorListenerAdapter() {
                private var finished = false
                override fun onAnimationEnd(animation: Animator) {
                    if (!finished) {
                        finished = true
                        target.animate().setListener(null).setUpdateListener(null)
                        surfaceView?.applySurfaceAlpha(0f)
                        onEnd()
                    }
                }
                override fun onAnimationCancel(animation: Animator) {
                    if (!finished) {
                        finished = true
                        target.animate().setListener(null).setUpdateListener(null)
                        surfaceView?.applySurfaceAlpha(0f)
                        onEnd()
                    }
                }
            })
            .start()
    }

    fun moveInScreenAnimator(start: Int, end: Int, dur: Long, moveX: Boolean, window: FreeformWindow) {
        window.startMoving(ValueAnimator.ofInt(start, end).apply {
            duration = dur
            interpolator = emphasizedDecelerate
            addUpdateListener {
                runCatching {
                    window.windowManager.updateViewLayout(
                        window.freeformLayout,
                        window.windowParams.apply {
                            if (moveX) x = it.animatedValue as Int
                            else y = it.animatedValue as Int
                        }
                    )
                }
            }
        })
    }

    fun toFullScreen(window: FreeformWindow, dur: Long, listener: Animator.AnimatorListener) {
        AnimatorSet().apply {
            play(
                ValueAnimator.ofInt(window.windowParams.x, 0).apply {
                    addUpdateListener {
                        runCatching {
                            window.windowManager.updateViewLayout(
                                window.freeformLayout,
                                window.windowParams.apply {
                                    x = it.animatedValue as Int
                                }
                            )
                        }
                    }
                }
            )
            duration = dur
            interpolator = emphasizedDecelerate
            start()
        }
        AnimatorSet().apply {
            play(
                ValueAnimator.ofInt(window.windowParams.y, 0).apply {
                    addUpdateListener {
                        runCatching {
                            window.windowManager.updateViewLayout(
                                window.freeformLayout,
                                window.windowParams.apply {
                                    y = it.animatedValue as Int
                                }
                            )
                        }
                    }
                }
            )
            duration = dur
            interpolator = emphasizedDecelerate
            start()
        }
        AnimatorSet().apply {
            play(
                ValueAnimator.ofInt(window.freeformConfig.width, window.defaultDisplayWidth).apply {
                    addUpdateListener {
                        window.freeformRootView.layoutParams = window.freeformRootView.layoutParams.apply {
                            width = it.animatedValue as Int
                        }
                    }
                }
            )
            duration = dur
            interpolator = emphasizedDecelerate
            start()
        }
        AnimatorSet().apply {
            play(
                ValueAnimator.ofInt(window.freeformConfig.height, window.defaultDisplayHeight).apply {
                    addUpdateListener {
                        window.freeformRootView.layoutParams = window.freeformRootView.layoutParams.apply {
                            height = it.animatedValue as Int
                        }
                    }
                }
            )
            duration = dur
            interpolator = emphasizedDecelerate
            start()
        }.addListener(listener)
    }
}
