package com.droiddeck.launcher.session

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs

class PipEdgeButtons(
    private val context: Context,
    private val onKey: (Int) -> Unit,
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val prefs = context.getSharedPreferences("pip_edge_buttons", Context.MODE_PRIVATE)
    private var view: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var panel: LinearLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var panelBackground: GradientDrawable? = null
    private var panelOutsideClosedAt = 0L
    private var handle: TextView? = null
    private var handleParams: WindowManager.LayoutParams? = null
    private var hiddenByUser = false
    private var edge = prefs.getInt(KEY_EDGE, EDGE_BOTTOM)
    private var ratio = prefs.getFloat(KEY_RATIO, 0.34f)
    private var freePlace = prefs.getBoolean(KEY_FREE_PLACE, false)
    private var posXRatio = prefs.getFloat(KEY_POS_X_RATIO, 0.5f).coerceIn(0f, 1f)
    private var posYRatio = prefs.getFloat(KEY_POS_Y_RATIO, 0.5f).coerceIn(0f, 1f)
    private var horizontal = prefs.getBoolean(KEY_HORIZONTAL, edge == EDGE_BOTTOM)
    private var twoLines = prefs.getBoolean(KEY_TWO_LINES, false)
    private var frameSide = prefs.getInt(KEY_FRAME_SIDE, FRAME_NONE)
    private var frameOffsetRatio = prefs.getFloat(KEY_FRAME_OFFSET_RATIO, 0.5f).coerceIn(0f, 1f)
    private var lastPipRect: Rect? = null
    private val followHandler = Handler(Looper.getMainLooper())
    private val followRunnable = object : Runnable {
        override fun run() {
            if (view == null) return
            val rect = pipRect()
            if (frameSide != FRAME_NONE && !dragging && !pinching && rect != lastPipRect) {
                lastPipRect = rect
                if (rect != null) place()
            }
            followHandler.postDelayed(this, FOLLOW_INTERVAL_MS)
        }
    }
    private var scale = prefs.getFloat(KEY_SCALE, 1f).coerceIn(MIN_SCALE, MAX_SCALE)
    private var bgOpacity = prefs.getFloat(KEY_BG_OPACITY, DEFAULT_BG_OPACITY)
        .coerceIn(MIN_BG_OPACITY, MAX_BG_OPACITY)

    val allowed get() = Settings.canDrawOverlays(context)

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()

    private fun screenSize(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // In PiP, currentWindowMetrics is the PiP window, not the display.
            val bounds = windowManager.maximumWindowMetrics.bounds
            return bounds.width() to bounds.height()
        }
        val metrics = context.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun pipRect(): Rect? {
        val activity = context as? Activity ?: return null
        if (!activity.isInPictureInPictureMode) return null
        val decor = activity.window?.decorView ?: return null
        if (decor.width <= 0 || decor.height <= 0) return null
        val location = IntArray(2)
        decor.getLocationOnScreen(location)
        return Rect(
            location[0], location[1],
            location[0] + decor.width, location[1] + decor.height,
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildButtons(column: LinearLayout) {
        column.removeAllViews()
        // The outer layout stacks the lines: rows for a horizontal strip,
        // columns for a vertical one. One line keeps the original shape.
        column.orientation =
            if (horizontal) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        fun button(label: String, action: () -> Unit) = TextView(context).apply {
            text = label
            textSize = 13f * scale
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.argb((bgOpacity * 255).toInt(), 0, 0, 0))
            }
            val size = dp((34 * scale).toInt().coerceAtLeast(20))
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
            setOnClickListener { action() }
            setOnTouchListener { _, event -> onDrag(event) }
        }
        val buttons = listOf(
            button("←") { onKey(KeyEvent.KEYCODE_DPAD_LEFT) },
            button("↑") { onKey(KeyEvent.KEYCODE_DPAD_UP) },
            button("↓") { onKey(KeyEvent.KEYCODE_DPAD_DOWN) },
            button("→") { onKey(KeyEvent.KEYCODE_DPAD_RIGHT) },
            button("✓") { onKey(KeyEvent.KEYCODE_ENTER) },
            button("▶") { onKey(KeyEvent.KEYCODE_ENTER) },
            button("×") { hideByUser() },
            button("⚙") { togglePanel() },
        )
        val perLine = if (twoLines) (buttons.size + 1) / 2 else buttons.size
        for (chunk in buttons.chunked(perLine)) {
            val line = LinearLayout(context).apply {
                orientation =
                    if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            }
            chunk.forEach { line.addView(it) }
            column.addView(line)
        }
    }

    private fun togglePanel() {
        // Tapping ⚙ first reaches the panel as an outside touch and closes
        // it; the click that follows must not reopen it.
        if (System.currentTimeMillis() - panelOutsideClosedAt < 400) return
        if (panel != null) hidePanel() else showPanel()
    }

    private fun hidePanel() {
        val current = panel ?: return
        panel = null
        panelParams = null
        panelBackground = null
        runCatching { windowManager.removeView(current) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showPanel() {
        if (panel != null || view == null || !allowed) return
        val background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(
                Color.argb(
                    (maxOf(bgOpacity, PANEL_MIN_OPACITY) * 255).toInt(), 0, 0, 0,
                ),
            )
        }
        panelBackground = background
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            this.background = background
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    panelOutsideClosedAt = System.currentTimeMillis()
                    hidePanel()
                    true
                } else {
                    false
                }
            }
        }
        fun label(text: String) = TextView(context).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.WHITE)
        }
        fun slider(progress: Int, onChange: (Int) -> Unit) = SeekBar(context).apply {
            max = 100
            this.progress = progress
            layoutParams = LinearLayout.LayoutParams(dp(200), dp(36))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    if (fromUser) onChange(value)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        }
        container.addView(label("大きさ"))
        container.addView(
            slider(((scale - MIN_SCALE) / (MAX_SCALE - MIN_SCALE) * 100).toInt()) { value ->
                scale = MIN_SCALE + (MAX_SCALE - MIN_SCALE) * value / 100f
                prefs.edit().putFloat(KEY_SCALE, scale).apply()
                view?.let { strip ->
                    buildButtons(strip)
                    strip.post {
                        place()
                        placePanel()
                    }
                }
            },
        )
        container.addView(label("透明度"))
        container.addView(
            slider(
                ((bgOpacity - MIN_BG_OPACITY) /
                    (MAX_BG_OPACITY - MIN_BG_OPACITY) * 100).toInt(),
            ) { value ->
                bgOpacity = MIN_BG_OPACITY +
                    (MAX_BG_OPACITY - MIN_BG_OPACITY) * value / 100f
                prefs.edit().putFloat(KEY_BG_OPACITY, bgOpacity).apply()
                view?.let { buildButtons(it) }
                panelBackground?.setColor(
                    Color.argb(
                        (maxOf(bgOpacity, PANEL_MIN_OPACITY) * 255).toInt(), 0, 0, 0,
                    ),
                )
            },
        )
        container.addView(
            TextView(context).apply {
                text = if (horizontal) "向き: 横並び" else "向き: 縦並び"
                textSize = 13f
                setTextColor(Color.WHITE)
                setPadding(0, dp(6), 0, dp(2))
                setOnClickListener {
                    val strip = view ?: return@setOnClickListener
                    val layout = params ?: return@setOnClickListener
                    val (screenW, screenH) = screenSize()
                    if (!freePlace && frameSide == FRAME_NONE) {
                        freePlace = true
                        posXRatio = ratioOf(layout.x, screenW - strip.width)
                        posYRatio = ratioOf(layout.y, screenH - strip.height)
                    }
                    horizontal = !horizontal
                    text = if (horizontal) "向き: 横並び" else "向き: 縦並び"
                    savePosition()
                    buildButtons(strip)
                    strip.post {
                        place()
                        placePanel()
                    }
                }
            },
        )
        container.addView(
            TextView(context).apply {
                text = if (twoLines) "配置: 2段" else "配置: 1段"
                textSize = 13f
                setTextColor(Color.WHITE)
                setPadding(0, dp(6), 0, dp(2))
                setOnClickListener {
                    val strip = view ?: return@setOnClickListener
                    twoLines = !twoLines
                    text = if (twoLines) "配置: 2段" else "配置: 1段"
                    prefs.edit().putBoolean(KEY_TWO_LINES, twoLines).apply()
                    buildButtons(strip)
                    strip.post {
                        place()
                        placePanel()
                    }
                }
            },
        )
        container.addView(
            TextView(context).apply {
                text = "閉じる"
                textSize = 13f
                setTextColor(Color.WHITE)
                gravity = Gravity.END
                setPadding(0, dp(4), 0, 0)
                setOnClickListener { hidePanel() }
            },
        )
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        panelParams = layout
        runCatching { windowManager.addView(container, layout) }
            .onSuccess {
                panel = container
                container.post { placePanel() }
            }
            .onFailure {
                panelParams = null
                panelBackground = null
            }
    }

    private fun placePanel() {
        val current = panel ?: return
        val layout = panelParams ?: return
        val strip = view ?: return
        val stripLayout = params ?: return
        val (screenW, screenH) = screenSize()
        val width = if (current.width > 0) current.width else dp(228)
        val height = if (current.height > 0) current.height else dp(170)
        if (freePlace || frameSide != FRAME_NONE) {
            layout.x = stripLayout.x + strip.width - width
            layout.y = if (stripLayout.y >= height + dp(6)) {
                stripLayout.y - height - dp(6)
            } else {
                stripLayout.y + strip.height + dp(6)
            }
        } else when (edge) {
            EDGE_LEFT -> {
                layout.x = stripLayout.x + strip.width + dp(6)
                layout.y = stripLayout.y + strip.height - height
            }
            EDGE_BOTTOM -> {
                layout.x = stripLayout.x + strip.width - width
                layout.y = stripLayout.y - height - dp(6)
            }
            else -> {
                layout.x = stripLayout.x - width - dp(6)
                layout.y = stripLayout.y + strip.height - height
            }
        }
        layout.x = layout.x.coerceIn(0, (screenW - width).coerceAtLeast(0))
        layout.y = layout.y.coerceIn(0, (screenH - height).coerceAtLeast(0))
        runCatching { windowManager.updateViewLayout(current, layout) }
    }

    private var downRawX = 0f
    private var downRawY = 0f
    private var downX = 0
    private var downY = 0
    private var dragging = false
    private var pinchDistance = 0f
    private var pinchScale = 1f
    private var pinching = false

    private fun pointerDistance(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun onDrag(event: MotionEvent): Boolean {
        val current = view ?: return false
        val layout = params ?: return false
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount == 2) {
            pinching = true
            dragging = false
            pinchDistance = pointerDistance(event)
            pinchScale = scale
            return true
        }
        if (pinching) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (pinchDistance > 0f) {
                        val next = (pinchScale * pointerDistance(event) / pinchDistance)
                            .coerceIn(MIN_SCALE, MAX_SCALE)
                        current.scaleX = next / scale
                        current.scaleY = next / scale
                        pinchScale = next
                        pinchDistance = pointerDistance(event)
                    }
                    return true
                }
                MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    pinching = false
                    scale = pinchScale
                    current.scaleX = 1f
                    current.scaleY = 1f
                    prefs.edit().putFloat(KEY_SCALE, scale).apply()
                    buildButtons(current)
                    current.post { place() }
                    return true
                }
            }
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                downX = layout.x
                downY = layout.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!dragging && abs(dx) < dp(10) && abs(dy) < dp(10)) return false
                dragging = true
                val (screenW, screenH) = screenSize()
                layout.x = (downX + dx.toInt())
                    .coerceIn(0, (screenW - current.width).coerceAtLeast(0))
                layout.y = (downY + dy.toInt())
                    .coerceIn(0, (screenH - current.height).coerceAtLeast(0))
                runCatching { windowManager.updateViewLayout(current, layout) }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                dragging = false
                finishDrag()
                return true
            }
        }
        return false
    }

    private fun ratioOf(value: Int, range: Int): Float =
        if (range > 0) (value.toFloat() / range).coerceIn(0f, 1f) else 0f

    private fun savePosition() {
        prefs.edit()
            .putInt(KEY_EDGE, edge)
            .putFloat(KEY_RATIO, ratio)
            .putBoolean(KEY_FREE_PLACE, freePlace)
            .putFloat(KEY_POS_X_RATIO, posXRatio)
            .putFloat(KEY_POS_Y_RATIO, posYRatio)
            .putBoolean(KEY_HORIZONTAL, horizontal)
            .putInt(KEY_FRAME_SIDE, frameSide)
            .putFloat(KEY_FRAME_OFFSET_RATIO, frameOffsetRatio)
            .apply()
    }

    private fun finishDrag() {
        val current = view ?: return
        val layout = params ?: return
        val (screenW, screenH) = screenSize()
        val centerX = layout.x + current.width / 2
        val centerY = layout.y + current.height / 2
        // Snap only when dropped close to an edge; elsewhere the strip
        // stays where it was dropped, keeping its current orientation.
        // The bottom threshold includes the gesture-bar margin, since the
        // snapped bottom position itself sits that far from the edge.
        val gaps = listOf(
            EDGE_LEFT to layout.x,
            EDGE_RIGHT to screenW - (layout.x + current.width),
            EDGE_BOTTOM to screenH - (layout.y + current.height) - dp(BOTTOM_MARGIN_DP),
        )
        val nearest = gaps.minByOrNull { it.second }!!
        val frame = pipRect()?.let { rect ->
            val overlapsX = layout.x < rect.right && layout.x + current.width > rect.left
            val overlapsY = layout.y < rect.bottom && layout.y + current.height > rect.top
            listOfNotNull(
                if (overlapsY) FRAME_LEFT to abs(rect.left - (layout.x + current.width)) else null,
                if (overlapsY) FRAME_RIGHT to abs(layout.x - rect.right) else null,
                if (overlapsX) FRAME_BOTTOM to abs(layout.y - rect.bottom) else null,
            ).minByOrNull { it.second }?.let { it to rect }
        }
        if (frame != null && frame.first.second <= dp(SNAP_THRESHOLD_DP)) {
            val rect = frame.second
            frameSide = frame.first.first
            freePlace = false
            frameOffsetRatio = if (frameSide == FRAME_BOTTOM) {
                ratioOf(centerX - rect.left, rect.width())
            } else {
                ratioOf(centerY - rect.top, rect.height())
            }
            posXRatio = ratioOf(layout.x, screenW - current.width)
            posYRatio = ratioOf(layout.y, screenH - current.height)
            lastPipRect = rect
        } else if (nearest.second <= dp(SNAP_THRESHOLD_DP)) {
            frameSide = FRAME_NONE
            edge = nearest.first
            // Orientation is the user's choice (settings panel); dragging
            // and edge snapping never flip it, so a horizontal strip stays
            // horizontal wherever it is dropped.
            freePlace = false
            ratio = if (edge == EDGE_BOTTOM) {
                if (screenW > 0) centerX.toFloat() / screenW else 0.5f
            } else {
                if (screenH > 0) centerY.toFloat() / screenH else 0.5f
            }.coerceIn(0f, 1f)
        } else {
            frameSide = FRAME_NONE
            freePlace = true
            posXRatio = ratioOf(layout.x, screenW - current.width)
            posYRatio = ratioOf(layout.y, screenH - current.height)
        }
        savePosition()
        buildButtons(current)
        // Orientation may have flipped, so width/height are stale until the
        // next layout pass; place again once the new size is known.
        current.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, l: Int, t: Int, r: Int, b: Int,
                ol: Int, ot: Int, or: Int, ob: Int,
            ) {
                if (r - l > 0 && b - t > 0) {
                    v.removeOnLayoutChangeListener(this)
                    place()
                }
            }
        })
        current.post { place() }
    }

    private fun place() {
        val current = view ?: return
        val layout = params ?: return
        val (screenW, screenH) = screenSize()
        val width = if (current.width > 0) current.width else dp(42)
        val height = if (current.height > 0) current.height else dp(42)
        val rect = if (frameSide != FRAME_NONE) pipRect() else null
        if (rect != null) {
            lastPipRect = rect
            when (frameSide) {
                FRAME_LEFT -> {
                    layout.x = rect.left - width - dp(FRAME_GAP_DP)
                    layout.y = (rect.top + frameOffsetRatio * rect.height() - height / 2).toInt()
                }
                FRAME_RIGHT -> {
                    layout.x = rect.right + dp(FRAME_GAP_DP)
                    layout.y = (rect.top + frameOffsetRatio * rect.height() - height / 2).toInt()
                }
                else -> {
                    layout.x = (rect.left + frameOffsetRatio * rect.width() - width / 2).toInt()
                    layout.y = rect.bottom + dp(FRAME_GAP_DP)
                }
            }
        } else if (freePlace || frameSide != FRAME_NONE) {
            layout.x = (posXRatio * (screenW - width).coerceAtLeast(0)).toInt()
            layout.y = (posYRatio * (screenH - height).coerceAtLeast(0)).toInt()
        } else when (edge) {
            EDGE_LEFT -> {
                layout.x = dp(EDGE_MARGIN_DP)
                layout.y = (ratio * screenH - height / 2).toInt()
            }
            EDGE_BOTTOM -> {
                layout.x = (ratio * screenW - width / 2).toInt()
                layout.y = screenH - height - dp(BOTTOM_MARGIN_DP)
            }
            else -> {
                layout.x = screenW - width - dp(EDGE_MARGIN_DP)
                layout.y = (ratio * screenH - height / 2).toInt()
            }
        }
        layout.x = layout.x.coerceIn(0, (screenW - width).coerceAtLeast(0))
        layout.y = layout.y.coerceIn(0, (screenH - height).coerceAtLeast(0))
        runCatching { windowManager.updateViewLayout(current, layout) }
        placePanel()
    }

    fun show() {
        if (view != null || !allowed || hiddenByUser) return
        removeHandle()
        val column = object : LinearLayout(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.pointerCount >= 2 || pinching) {
                    onDrag(event)
                    return true
                }
                return super.dispatchTouchEvent(event)
            }

            override fun onConfigurationChanged(newConfig: android.content.res.Configuration?) {
                super.onConfigurationChanged(newConfig)
                post { place() }
            }
        }.apply {
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        buildButtons(column)
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        params = layout
        runCatching { windowManager.addView(column, layout) }
            .onSuccess {
                view = column
                lastPipRect = pipRect()
                followHandler.removeCallbacks(followRunnable)
                followHandler.postDelayed(followRunnable, FOLLOW_INTERVAL_MS)
                column.post { place() }
                column.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(
                        v: View, l: Int, t: Int, r: Int, b: Int,
                        ol: Int, ot: Int, or: Int, ob: Int,
                    ) {
                        if (r - l > 0 && b - t > 0) {
                            v.removeOnLayoutChangeListener(this)
                            place()
                        }
                    }
                })
            }
            .onFailure {
                params = null
                android.widget.Toast.makeText(
                    context, "PiPボタン列を表示できませんでした", android.widget.Toast.LENGTH_LONG,
                ).show()
            }
    }

    fun hide() {
        hiddenByUser = false
        removeHandle()
        removeStrip()
    }

    private fun removeStrip() {
        followHandler.removeCallbacks(followRunnable)
        hidePanel()
        val current = view ?: return
        view = null
        params = null
        runCatching { windowManager.removeView(current) }
    }

    private fun hideByUser() {
        val layout = params
        val x = layout?.x ?: 0
        val y = layout?.y ?: 0
        hiddenByUser = true
        removeStrip()
        showHandle(x, y)
    }

    private fun removeHandle() {
        val current = handle ?: return
        handle = null
        handleParams = null
        runCatching { windowManager.removeView(current) }
    }

    private fun showHandle(x: Int, y: Int) {
        if (handle != null || !allowed) return
        val tab = TextView(context).apply {
            text = "…"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minWidth = dp(36)
            minHeight = dp(20)
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.argb((bgOpacity * 255).toInt(), 0, 0, 0))
            }
            setOnClickListener {
                hiddenByUser = false
                removeHandle()
                show()
            }
        }
        val (screenW, screenH) = screenSize()
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x.coerceIn(0, (screenW - dp(36)).coerceAtLeast(0))
            this.y = y.coerceIn(0, (screenH - dp(20)).coerceAtLeast(0))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        handleParams = layout
        runCatching { windowManager.addView(tab, layout) }
            .onSuccess { handle = tab }
            .onFailure { handleParams = null }
    }

    private companion object {
        const val EDGE_RIGHT = 0
        const val EDGE_LEFT = 1
        const val EDGE_BOTTOM = 2
        // v2: ignore positions saved before the bottom-edge default took effect.
        const val KEY_EDGE = "edge_v2"
        const val KEY_RATIO = "ratio_v2"
        const val KEY_FREE_PLACE = "free_place"
        const val KEY_POS_X_RATIO = "pos_x_ratio"
        const val KEY_POS_Y_RATIO = "pos_y_ratio"
        const val KEY_HORIZONTAL = "horizontal"
        const val KEY_TWO_LINES = "two_lines"
        const val FRAME_NONE = 0
        const val FRAME_LEFT = 1
        const val FRAME_RIGHT = 2
        const val FRAME_BOTTOM = 3
        const val KEY_FRAME_SIDE = "frame_side"
        const val KEY_FRAME_OFFSET_RATIO = "frame_offset_ratio"
        const val FRAME_GAP_DP = 2
        const val FOLLOW_INTERVAL_MS = 150L
        const val KEY_SCALE = "scale"
        const val KEY_BG_OPACITY = "bg_opacity"
        const val DEFAULT_BG_OPACITY = 0.5f
        const val MIN_BG_OPACITY = 0.15f
        const val MAX_BG_OPACITY = 1f
        const val PANEL_MIN_OPACITY = 0.55f
        const val EDGE_MARGIN_DP = 2
        // Keep the strip clear of the gesture/navigation bar at the screen bottom.
        const val BOTTOM_MARGIN_DP = 56
        // A drop within this distance of an edge snaps to that edge;
        // farther away, the strip stays where it was dropped.
        const val SNAP_THRESHOLD_DP = 32
        const val MIN_SCALE = 0.6f
        const val MAX_SCALE = 2f
    }
}
