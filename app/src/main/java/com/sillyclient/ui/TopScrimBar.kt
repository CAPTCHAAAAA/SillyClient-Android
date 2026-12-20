package com.sillyclient.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import kotlin.math.PI
import kotlin.math.sin

/**
 * 酒馆顶部自适应 scrim 条（顶框）——纯视觉，无控件。
 *
 * DO NOT CHANGE —— 已对齐 git 历史 0dfc1e0 / d09a756 的成熟设计，改动前请复盘历史取舍：
 *  · scrim：三段渐变（顶 45% / 中 80% / 底 100% 页面色），顶压暗藏系统图标残留，
 *           底满色无缝衔接 WebView。
 *  · gloss：顶部柔和白色渐层；
 *           - 普通点击时维持原版 45% 高度白色光波（2400ms 渐显/保持/渐隐）；
 *           - 耗时等待期间通过硬件加速 scaleY 展开至全条带范围并柔缓呼吸，
 *             与真实等待时间 100% 同步，等待结束即刻平滑收回（空闲 0 绘制开销）。
 *  · 色波：换色时新色自下而上扫过（2400ms DecelerateInterpolator 1.8f），
 *           三段 stop 各按 底→中→顶 相位过渡。
 * 取色由 MainActivity.sampleTopColor（PixelCopy）驱动，经 setColor() 喂入；
 * gloss 由点击经 sweepGloss() 或等待态 setBusy() 触发。色数学生见 TopColor。
 */
class TopScrimBar(private val activity: Activity) {

    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private lateinit var scrim: View
    private lateinit var gloss: View
    private val scrimDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(0xFF2A2A2A.toInt(), 0xFF1E1E1E.toInt(), 0xFF181818.toInt())
    )
    private var barBand = 0
    private var currentStops: IntArray = intArrayOf(
        0xFF2A2A2A.toInt(), 0xFF1E1E1E.toInt(), 0xFF181818.toInt()
    )
    private var waveAnimator: ValueAnimator? = null
    private var glossAnimator: ValueAnimator? = null
    private var busyPulseAnimator: ValueAnimator? = null
    private var busyActive: Boolean = false

    companion object {
        private const val TAP_GLOSS_SCALE_Y = 0.45f
        private const val BUSY_GLOSS_SCALE_MIN = 0.90f
        private const val BUSY_GLOSS_SCALE_MAX = 1.0f
    }

    /** Attach 到 root 顶部，[statusBarHeight] = 物理状态栏/刘海条带高。 */
    fun attach(root: FrameLayout, statusBarHeight: Int) {
        barBand = statusBarHeight
        scrim = View(activity).apply {
            background = scrimDrawable
            layoutParams = FrameLayout.LayoutParams(MATCH, barBand).apply { gravity = Gravity.TOP }
            isClickable = false
        }
        gloss = View(activity).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x5CFFFFFF.toInt(), 0x2AFFFFFF.toInt(), 0x00FFFFFF.toInt())
            )
            alpha = 0f
            pivotY = 0f
            scaleY = TAP_GLOSS_SCALE_Y
            layoutParams = FrameLayout.LayoutParams(MATCH, barBand.coerceAtLeast(1)).apply { gravity = Gravity.TOP }
            isClickable = false
        }
        root.addView(scrim)
        root.addView(gloss)
    }

    /** 瞬时应用颜色（首帧或恢复缓存时调用，无 2.4s 慢速色波，第 0 毫秒立即完美对齐）。 */
    fun setColorInstant(color: Int) {
        activity.runOnUiThread {
            if (!::scrim.isInitialized) return@runOnUiThread
            waveAnimator?.cancel()
            currentStops = TopColor.scrimStops(color)
            scrimDrawable.setColors(currentStops)
        }
    }

    /** 应用新取色：scrim 自下而上色波（仅色波；gloss 白色光波由点击触发，见 sweepGloss）。 */
    fun setColor(color: Int) {
        activity.runOnUiThread {
            if (!::scrim.isInitialized) return@runOnUiThread
            waveAnimator?.cancel()
            val from = currentStops.copyOf()
            val to = TopColor.scrimStops(color)
            waveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 2400
                interpolator = DecelerateInterpolator(1.8f)
                addUpdateListener { va ->
                    val t = va.animatedValue as Float
                    // 自下而上：底先过渡 → 中 → 顶
                    val botMix: Float; val midMix: Float; val topMix: Float
                    when {
                        t < 0.33f -> { botMix = t / 0.33f; midMix = 0f; topMix = 0f }
                        t < 0.66f -> { botMix = 1f; midMix = (t - 0.33f) / 0.33f; topMix = 0f }
                        else      -> { botMix = 1f; midMix = 1f; topMix = (t - 0.66f) / 0.34f }
                    }
                    val top = TopColor.lerp(from[0], to[0], topMix)
                    val mid = TopColor.lerp(from[1], to[1], midMix)
                    val bot = TopColor.lerp(from[2], to[2], botMix)
                    currentStops[0] = top
                    currentStops[1] = mid
                    currentStops[2] = bot
                    scrimDrawable.setColors(currentStops)
                }
                start()
            }
        }
    }

    /** 点击白色光波（2400ms 原版经典节奏，渐显/保持/渐隐，支持平滑连击重置）。 */
    fun sweepGloss() {
        activity.runOnUiThread {
            if (!::gloss.isInitialized) return@runOnUiThread
            // 等待态泛白期间保持大范围同步状态，不被短点击打断
            if (busyActive) return@runOnUiThread
            glossAnimator?.cancel()
            gloss.pivotY = 0f
            gloss.scaleY = TAP_GLOSS_SCALE_Y
            val startAlpha = gloss.alpha
            glossAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 2400
                interpolator = DecelerateInterpolator(2f)
                addUpdateListener { va ->
                    val t = va.animatedFraction
                    gloss.alpha = when {
                        t < 0.2f -> startAlpha + (0.58f - startAlpha) * (t / 0.2f)
                        t < 0.7f -> 0.58f
                        else     -> (1f - t) / 0.3f * 0.58f
                    }
                }
                start()
            }
        }
    }

    /**
     * 耗时等待同步泛白：直接扩展原生 gloss 泛白范围（45% → 100% 满顶栏）并轻柔呼吸，
     * 持续时间与真实等待完全同步，等待结束即刻平滑收回至空闲状态。
     */
    fun setBusy(active: Boolean) {
        activity.runOnUiThread {
            if (!::gloss.isInitialized) return@runOnUiThread
            if (busyActive == active) return@runOnUiThread
            busyActive = active
            glossAnimator?.cancel()
            busyPulseAnimator?.cancel()
            busyPulseAnimator = null
            gloss.pivotY = 0f

            if (active) {
                val startAlpha = gloss.alpha
                val startScale = gloss.scaleY.coerceIn(TAP_GLOSS_SCALE_Y, BUSY_GLOSS_SCALE_MAX)
                glossAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 320L
                    interpolator = DecelerateInterpolator(1.8f)
                    addUpdateListener { va ->
                        val t = va.animatedValue as Float
                        gloss.alpha = startAlpha + (0.92f - startAlpha) * t
                        gloss.scaleY = startScale + (BUSY_GLOSS_SCALE_MAX - startScale) * t
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            if (busyActive) startBusyPulse()
                        }
                    })
                    start()
                }
            } else {
                val startAlpha = gloss.alpha
                val startScale = gloss.scaleY
                glossAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 340L
                    interpolator = DecelerateInterpolator(1.8f)
                    addUpdateListener { va ->
                        val t = va.animatedValue as Float
                        gloss.alpha = startAlpha * (1f - t)
                        gloss.scaleY = startScale + (TAP_GLOSS_SCALE_Y - startScale) * t
                    }
                    start()
                }
            }
        }
    }

    private fun startBusyPulse() {
        busyPulseAnimator?.cancel()
        busyPulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2000L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                if (!busyActive) return@addUpdateListener
                val phase = va.animatedValue as Float
                // 平滑正弦呼吸，起始点接续展开结束时的 0.92 / 1.0
                val wave = (0.5f + 0.5f * sin(phase * 2.0 * PI + PI / 2.0)).toFloat()
                gloss.alpha = 0.62f + 0.36f * wave
                gloss.scaleY = BUSY_GLOSS_SCALE_MIN + (BUSY_GLOSS_SCALE_MAX - BUSY_GLOSS_SCALE_MIN) * wave
            }
            start()
        }
    }

    /** 复位到中性灰，取消动画（退出酒馆时调用）。 */
    fun reset() {
        activity.runOnUiThread {
            waveAnimator?.cancel()
            glossAnimator?.cancel()
            busyPulseAnimator?.cancel()
            busyPulseAnimator = null
            busyActive = false
            if (!::scrim.isInitialized) return@runOnUiThread
            currentStops = intArrayOf(0xFF2A2A2A.toInt(), 0xFF1E1E1E.toInt(), 0xFF181818.toInt())
            scrimDrawable.setColors(currentStops)
            if (::gloss.isInitialized) {
                gloss.alpha = 0f
                gloss.scaleY = TAP_GLOSS_SCALE_Y
            }
        }
    }
}
