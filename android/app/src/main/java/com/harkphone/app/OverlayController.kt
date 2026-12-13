package com.harkphone.app

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * Screen par dikhne wale teen halke nishan, teeno Accessibility overlay
 * (TYPE_ACCESSIBILITY_OVERLAY) se — alag "draw over apps" permission nahi
 * chahiye, Accessibility ON hona hi kaafi hai:
 *
 *  1. Neela glow kinara — jab agent command chala raha ho, chaaron kinaare
 *     halki neeli roshni, dheemi pulse (sirf kaam ke samay, khatm ke
 *     ~1.5 second baad band). Touch-through hai.
 *  2. Floating button — chhota gol button, ghaseet kar jagah badlo (jagah
 *     yaad rehti hai). Rang = haalat (juda neela / kaam chamakta neela /
 *     Pause amber / offline grey). Tap = Pause on/off turant.
 *     Lamba dabaye = app khule.
 *  3. Tap nishaan — jahan agent tap kare wahan kuch pal gol ripple.
 *     Touch-through hai.
 *
 * Halkaapan: koi lagatar drawing nahi. Glow pulse view-alpha se hota hai
 * (compositor, dobara draw nahi), ripple 650ms me khatm, floating button
 * sthir hai. Screenshot ke pal teeno chhup jate hain taaki tasveer saaf aaye.
 *
 * Saare view kaam main thread par hote hain; public method kisi bhi
 * thread se bulaye ja sakte hain.
 */
class OverlayController(private val service: HarkAccessibilityService) {

    private val handler = Handler(Looper.getMainLooper())
    private val windowManager: WindowManager? =
        service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

    private var destroyed = false
    private var screenshotHidden = false

    // Glow
    private var glowView: GlowView? = null
    private var glowAnimator: ValueAnimator? = null
    private var activeCommands = 0
    private var glowShown = false
    private val hideGlowRunnable = Runnable {
        if (activeCommands <= 0) hideGlow()
    }

    // Floating button
    private var floatingView: TextView? = null
    private var floatingParams: WindowManager.LayoutParams? = null

    // Tap nishaan
    private val markers = mutableListOf<View>()

    fun start() {
        handler.post { refreshFloating() }
    }

    fun destroy() {
        handler.post {
            destroyed = true
            handler.removeCallbacks(hideGlowRunnable)
            hideGlow()
            removeFloating()
            for (marker in markers.toList()) removeView(marker)
            markers.clear()
        }
    }

    // ------------------------------------------------------------ command

    /** Command shuru: glow on, floating button "kaam" rang me. */
    fun commandStarted() {
        handler.post {
            if (destroyed) return@post
            activeCommands++
            handler.removeCallbacks(hideGlowRunnable)
            showGlow()
            refreshFloating()
        }
    }

    /** Command khatm: ~1.5 second baad glow band (lagataar kaam me jhapke nahi). */
    fun commandFinished() {
        handler.post {
            if (activeCommands > 0) activeCommands--
            if (activeCommands <= 0) {
                handler.removeCallbacks(hideGlowRunnable)
                handler.postDelayed(hideGlowRunnable, 1500L)
            }
        }
    }

    /** Pause / judav haalat badli — floating button ka rang taaza karo. */
    fun refreshState() {
        handler.post { refreshFloating() }
    }

    fun onConfigurationChanged() {
        handler.post {
            // Ghumav par floating button screen ke andar rakho.
            val params = floatingParams
            val view = floatingView
            if (params != null && view != null) {
                clampFloating(params)
                updateView(view, params)
            }
        }
    }

    /** Screenshot ke pal overlay chhupao taaki tasveer me na aaye. */
    fun setScreenshotHidden(hidden: Boolean) {
        handler.post {
            screenshotHidden = hidden
            val visibility = if (hidden) View.INVISIBLE else View.VISIBLE
            glowView?.visibility = visibility
            floatingView?.visibility = visibility
            for (marker in markers) marker.visibility = visibility
        }
    }

    // ---------------------------------------------------------------- glow

    private fun showGlow() {
        if (glowShown || destroyed) return
        val wm = windowManager ?: return
        val view = GlowView(service)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        try {
            wm.addView(view, params)
        } catch (e: Exception) {
            return // Overlay na bane to kaam phir bhi chalega, bas nishan nahi.
        }
        glowView = view
        glowShown = true
        view.visibility = if (screenshotHidden) View.INVISIBLE else View.VISIBLE
        // Dheemi pulse: alpha 0.45 <-> 1, 1.4s ek or. Alpha compositor se
        // badalta hai, view dobara draw nahi hota — battery halki.
        glowAnimator = ValueAnimator.ofFloat(0.45f, 1f).apply {
            duration = 1400L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { view.alpha = it.animatedValue as Float }
            start()
        }
    }

    private fun hideGlow() {
        glowAnimator?.cancel()
        glowAnimator = null
        glowView?.let { removeView(it) }
        glowView = null
        glowShown = false
        refreshFloating()
    }

    /** Chaaron kinaare neeli roshni wali patti. Ek baar draw, phir sthir. */
    private class GlowView(context: Context) : View(context) {
        private val softPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(70, 59, 130, 246)
            strokeWidth = Design.dp(context, 14).toFloat()
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(235, 96, 165, 250)
            strokeWidth = Design.dp(context, 3).toFloat()
        }
        private val rect = RectF()

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val inset = Design.dp(context, 2).toFloat()
            rect.set(inset, inset, width - inset, height - inset)
            val radius = Design.dp(context, 18).toFloat()
            canvas.drawRoundRect(rect, radius, radius, softPaint)
            canvas.drawRoundRect(rect, radius, radius, linePaint)
        }
    }

    // ------------------------------------------------------- floating button

    private fun refreshFloating() {
        if (destroyed) return
        if (!DeviceStore.isFloatingEnabled(service)) {
            removeFloating()
            return
        }
        val wm = windowManager ?: return
        var view = floatingView
        var params = floatingParams
        if (view == null || params == null) {
            val size = Design.dp(service, 56)
            view = TextView(service).apply {
                text = "H"
                textSize = 20f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                contentDescription = "HarkPhone floating button"
                elevation = Design.dp(service, 6).toFloat()
            }
            params = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START }
            val saved = DeviceStore.floatingPosition(service)
            if (saved != null) {
                params.x = saved.first
                params.y = saved.second
            } else {
                val metrics = service.resources.displayMetrics
                params.x = metrics.widthPixels - size - Design.dp(service, 14)
                params.y = (metrics.heightPixels * 0.38f).toInt()
            }
            clampFloating(params)
            attachFloatingTouch(view, params)
            try {
                wm.addView(view, params)
            } catch (e: Exception) {
                return
            }
            floatingView = view
            floatingParams = params
        }
        view.visibility = if (screenshotHidden) View.INVISIBLE else View.VISIBLE
        paintFloating(view)
    }

    /** Haalat ke rang: kaam chamakta neela, Pause amber, juda neela, offline grey. */
    private fun paintFloating(view: TextView) {
        val paused = DeviceStore.isPaused(service)
        val working = glowShown || activeCommands > 0
        val online = RelayClient.state == RelayClient.State.JUDA
        val (fill, stroke, textColor, label) = when {
            paused -> Quad(Design.Surface2, Design.Amber, Design.Amber, "Pause hai")
            working -> Quad(Design.Accent, Design.AccentBright, Color.WHITE, "Kaam chal raha hai")
            online -> Quad(Design.Surface2, Design.Accent, Design.AccentBright, "Juda hai")
            else -> Quad(Design.Surface2, Design.Grey, Design.Muted, "Offline hai")
        }
        view.background = Design.circle(service, fill, stroke, strokeDp = if (working) 3 else 2)
        view.setTextColor(textColor)
        view.contentDescription =
            "HarkPhone: $label. Tap = Pause on/off, lamba dabaye = app khule."
    }

    private data class Quad(val fill: Int, val stroke: Int, val text: Int, val label: String)

    private fun attachFloatingTouch(view: TextView, params: WindowManager.LayoutParams) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var longPressed = false
        val slop = Design.dp(service, 8)
        val longPressRunnable = Runnable {
            if (!moved) {
                longPressed = true
                openApp()
            }
        }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    longPressed = false
                    handler.postDelayed(longPressRunnable, 550L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > slop || abs(dy) > slop) {
                        moved = true
                        handler.removeCallbacks(longPressRunnable)
                    }
                    if (moved) {
                        params.x = startX + dx
                        params.y = startY + dy
                        clampFloating(params)
                        updateView(view, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    when {
                        longPressed -> Unit // App khul gaya, tap nahi.
                        moved -> DeviceStore.setFloatingPosition(service, params.x, params.y)
                        event.actionMasked == MotionEvent.ACTION_UP -> togglePause()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun togglePause() {
        val now = !DeviceStore.isPaused(service)
        DeviceStore.setPaused(service, now)
        RelayService.refresh(service)
        refreshFloating()
        Toast.makeText(
            service,
            if (now) "HarkPhone Pause — sab command band" else "HarkPhone Resume — command chalenge",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun openApp() {
        try {
            service.startActivity(
                Intent(service, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        } catch (e: Exception) {
            // App na khule to floating button phir bhi kaam karta rahega.
        }
    }

    private fun clampFloating(params: WindowManager.LayoutParams) {
        val metrics = service.resources.displayMetrics
        val size = Design.dp(service, 56)
        params.x = params.x.coerceIn(0, (metrics.widthPixels - size).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (metrics.heightPixels - size).coerceAtLeast(0))
    }

    private fun removeFloating() {
        floatingView?.let { removeView(it) }
        floatingView = null
        floatingParams = null
    }

    // ------------------------------------------------------------ tap nishaan

    /** Jahan agent tap kare, wahan kuch pal gol ripple. Touch-through. */
    fun showTapMarker(x: Int, y: Int) {
        handler.post {
            if (destroyed || screenshotHidden) return@post
            val wm = windowManager ?: return@post
            val size = Design.dp(service, 84)
            val view = TapMarkerView(service)
            val params = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = x - size / 2
                this.y = y - size / 2
            }
            try {
                wm.addView(view, params)
            } catch (e: Exception) {
                return@post
            }
            markers.add(view)
            view.startRipple {
                markers.remove(view)
                removeView(view)
            }
        }
    }

    private class TapMarkerView(context: Context) : View(context) {
        private var progress = 0f
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = Design.dp(context, 3).toFloat()
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(220, 96, 165, 250)
        }

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun startRipple(onDone: () -> Unit) {
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 650L
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        onDone()
                    }
                })
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val maxRadius = width / 2f - Design.dp(context, 4)
            val radius = maxRadius * (0.25f + 0.75f * progress)
            ringPaint.color = Color.argb(
                (220 * (1f - progress)).toInt().coerceIn(0, 255), 96, 165, 250
            )
            canvas.drawCircle(cx, cy, radius, ringPaint)
            dotPaint.alpha = (220 * (1f - progress)).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, Design.dp(context, 5).toFloat(), dotPaint)
        }
    }

    // ----------------------------------------------------------------- madad

    private fun updateView(view: View, params: WindowManager.LayoutParams) {
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (e: Exception) {
            // View hat chuka ho to kuch nahi.
        }
    }

    private fun removeView(view: View) {
        try {
            windowManager?.removeView(view)
        } catch (e: Exception) {
            // Pehle se hata hua.
        }
    }
}
