package com.example.ui.game

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.example.data.prefs.TouchControlPrefs
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Zero-lag single-View Canvas HUD overlay optimized for 2GB–4GB RAM Android phones.
 * - Draws all virtual buttons & optional inventory cursor directly on Canvas (no child ViewGroups).
 * - Pre-allocates all Paint, Path, RectF, and pointer-tracking arrays (zero GC churn per frame).
 * - Supports full multi-touch (simultaneous WASD + camera look + jump/attack).
 */
class TouchControlOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface InputBridge {
        fun sendKeyEvent(glfwKeyCode: Int, isPressed: Boolean)
        fun sendMouseEvent(x: Float, y: Float, button: Int, isPressed: Boolean, isRelative: Boolean)
    }

    var inputBridge: InputBridge? = null
    var onHudMessage: ((String) -> Unit)? = null

    private val prefs = TouchControlPrefs(context)
    private var buttons: List<TouchButtonModel> = prefs.loadLayout()

    private var globalOpacity: Float = prefs.getOpacity()
    private var globalScale: Float = prefs.getScale()
    private val density: Float = resources.displayMetrics.density

    var isEditMode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            releaseAllActivePointers()
            if (!value) {
                selectedEditIndex = -1
                prefs.saveLayout(buttons)
            }
            invalidate()
        }

    var isCursorMode: Boolean = false
        private set

    // Virtual cursor position (used when isCursorMode == true for chests/inventory)
    private var cursorX: Float = 0f
    private var cursorY: Float = 0f
    private var cursorInitialized: Boolean = false

    // Fixed-size primitive pointer table (zero HashMap / boxing allocations)
    private val pointerIds = IntArray(MAX_POINTERS) { INVALID_SLOT }
    private val pointerBindings = IntArray(MAX_POINTERS) { BIND_NONE }
    private val pointerLastX = FloatArray(MAX_POINTERS)
    private val pointerLastY = FloatArray(MAX_POINTERS)
    private val pointerDownX = FloatArray(MAX_POINTERS)
    private val pointerDownY = FloatArray(MAX_POINTERS)
    private val pointerMovedDist = FloatArray(MAX_POINTERS)

    // Edit mode drag & two-finger pinch resize state
    private var selectedEditIndex: Int = -1
    private var editDragOffsetX: Float = 0f
    private var editDragOffsetY: Float = 0f
    private var pinchActive: Boolean = false
    private var pinchStartDist: Float = 0f
    private var pinchStartW: Float = 0f
    private var pinchStartH: Float = 0f

    // Pre-allocated Paints & Path (zero allocations inside onDraw)
    private val buttonFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val buttonStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EAF0F6")
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val editBannerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        textAlign = Paint.Align.CENTER
        textSize = 13f * density
        isFakeBoldText = true
    }
    private val cursorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val cursorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0D1318")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val cursorPath = Path().apply {
        val s = density
        moveTo(0f, 0f)
        lineTo(0f, 18f * s)
        lineTo(5f * s, 14f * s)
        lineTo(9f * s, 22f * s)
        lineTo(12f * s, 20.5f * s)
        lineTo(8f * s, 12.5f * s)
        lineTo(14f * s, 12.5f * s)
        close()
    }

    private val cornerRadiusPx = 10f * density

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!cursorInitialized && w > 0 && h > 0) {
            cursorX = w * 0.5f
            cursorY = h * 0.5f
            cursorInitialized = true
        }
        recomputeButtonBounds(w, h)
    }

    private fun recomputeButtonBounds(viewWidth: Int = width, viewHeight: Int = height) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        for (i in buttons.indices) {
            val btn = buttons[i]
            val bw = btn.widthDp * density * globalScale
            val bh = btn.heightDp * density * globalScale
            val left = (btn.xFraction * viewWidth).coerceIn(0f, (viewWidth - bw).coerceAtLeast(0f))
            val top = (btn.yFraction * viewHeight).coerceIn(0f, (viewHeight - bh).coerceAtLeast(0f))
            btn.drawBounds.set(left, top, left + bw, top + bh)
        }
    }

    fun applyConfig(opacity: Float, scale: Float, persist: Boolean = true) {
        globalOpacity = opacity.coerceIn(0.20f, 1.0f)
        globalScale = scale.coerceIn(0.70f, 1.45f)
        if (persist) {
            prefs.saveOpacity(globalOpacity)
            prefs.saveScale(globalScale)
        }
        recomputeButtonBounds()
        invalidate()
    }

    fun getCurrentOpacity(): Float = globalOpacity
    fun getCurrentScale(): Float = globalScale

    fun resetToDefaultLayout() {
        prefs.resetLayout(buttons)
        buttons = TouchButtonModel.defaultLayout()
        globalOpacity = 0.72f
        globalScale = 1.0f
        selectedEditIndex = -1
        recomputeButtonBounds()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val baseAlpha = if (isEditMode) 235 else (globalOpacity * 255f).toInt().coerceIn(45, 255)
        labelPaint.textSize = 12f * density * globalScale
        val textOffsetY = -(labelPaint.descent() + labelPaint.ascent()) * 0.5f

        for (i in buttons.indices) {
            val btn = buttons[i]
            val rect = btn.drawBounds
            val isToggleActive = btn.actionType == TouchActionType.TOGGLE_CURSOR_MODE && isCursorMode
            val isEditSelected = isEditMode && i == selectedEditIndex

            when {
                isEditSelected -> {
                    buttonFillPaint.color = COLOR_EDIT_SELECTED_BG
                    buttonStrokePaint.color = COLOR_AMBER
                }
                btn.isPressed || isToggleActive -> {
                    buttonFillPaint.color = COLOR_PRESSED_BG
                    buttonStrokePaint.color = COLOR_EMERALD
                }
                else -> {
                    buttonFillPaint.color = COLOR_IDLE_BG
                    buttonStrokePaint.color = COLOR_EMERALD_STROKE
                }
            }

            buttonFillPaint.alpha = if (btn.isPressed || isToggleActive) 220 else baseAlpha
            buttonStrokePaint.alpha = if (isEditMode) 255 else (baseAlpha + 30).coerceAtMost(255)
            labelPaint.alpha = if (isEditMode) 255 else (baseAlpha + 40).coerceAtMost(255)

            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, buttonFillPaint)
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, buttonStrokePaint)

            val drawText = if (btn.actionType == TouchActionType.TOGGLE_CURSOR_MODE) {
                if (isCursorMode) "CURSOR" else "MOUSE"
            } else {
                btn.label
            }
            canvas.drawText(drawText, rect.centerX(), rect.centerY() + textOffsetY, labelPaint)
        }

        if (isEditMode) {
            canvas.drawText(
                "EDIT MODE: Drag buttons to move • Pinch with 2 fingers to resize",
                width * 0.5f,
                height - (18f * density),
                editBannerPaint
            )
        } else if (isCursorMode && cursorInitialized) {
            canvas.save()
            canvas.translate(cursorX, cursorY)
            canvas.drawPath(cursorPath, cursorFillPaint)
            canvas.drawPath(cursorPath, cursorStrokePaint)
            canvas.restore()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val actionMasked = event.actionMasked
        if (isEditMode) {
            return handleEditTouch(event, actionMasked)
        }
        return handlePlayTouch(event, actionMasked)
    }

    private fun handleEditTouch(event: MotionEvent, actionMasked: Int): Boolean {
        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.getX(0)
                val y = event.getY(0)
                val hitIdx = findButtonAt(x, y)
                selectedEditIndex = hitIdx
                pinchActive = false
                if (hitIdx >= 0) {
                    val rect = buttons[hitIdx].drawBounds
                    editDragOffsetX = x - rect.left
                    editDragOffsetY = y - rect.top
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (selectedEditIndex >= 0 && event.pointerCount >= 2) {
                    val btn = buttons[selectedEditIndex]
                    pinchActive = true
                    pinchStartDist = pointerDistance(event).coerceAtLeast(10f)
                    pinchStartW = btn.widthDp
                    pinchStartH = btn.heightDp
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val idx = selectedEditIndex
                if (idx >= 0) {
                    val btn = buttons[idx]
                    if (pinchActive && event.pointerCount >= 2) {
                        val ratio = (pointerDistance(event) / pinchStartDist).coerceIn(0.6f, 1.8f)
                        btn.widthDp = (pinchStartW * ratio).coerceIn(48f, 128f)
                        btn.heightDp = (pinchStartH * ratio).coerceIn(48f, 128f)
                        recomputeButtonBounds()
                    } else if (!pinchActive) {
                        val vw = width.coerceAtLeast(1).toFloat()
                        val vh = height.coerceAtLeast(1).toFloat()
                        val newLeft = (event.getX(0) - editDragOffsetX)
                            .coerceIn(0f, (vw - btn.drawBounds.width()).coerceAtLeast(0f))
                        val newTop = (event.getY(0) - editDragOffsetY)
                            .coerceIn(0f, (vh - btn.drawBounds.height()).coerceAtLeast(0f))
                        btn.xFraction = newLeft / vw
                        btn.yFraction = newTop / vh
                        recomputeButtonBounds()
                    }
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount <= 2) {
                    pinchActive = false
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (selectedEditIndex >= 0) {
                    prefs.saveButton(buttons[selectedEditIndex])
                }
                pinchActive = false
                invalidate()
                return true
            }
        }
        return true
    }

    private fun handlePlayTouch(event: MotionEvent, actionMasked: Int): Boolean {
        when (actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val actionIndex = event.actionIndex
                val pointerId = event.getPointerId(actionIndex)
                val x = event.getX(actionIndex)
                val y = event.getY(actionIndex)
                val slot = allocateSlot(pointerId)
                if (slot < 0) return true

                pointerDownX[slot] = x
                pointerDownY[slot] = y
                pointerLastX[slot] = x
                pointerLastY[slot] = y
                pointerMovedDist[slot] = 0f

                val hitIdx = findButtonAt(x, y)
                if (hitIdx >= 0) {
                    pointerBindings[slot] = hitIdx
                    pressButton(hitIdx)
                } else {
                    pointerBindings[slot] = BIND_LOOK_PAD
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                var needsRedraw = false
                for (pIndex in 0 until event.pointerCount) {
                    val pointerId = event.getPointerId(pIndex)
                    val slot = findSlot(pointerId)
                    if (slot < 0) continue

                    val x = event.getX(pIndex)
                    val y = event.getY(pIndex)
                    val dx = x - pointerLastX[slot]
                    val dy = y - pointerLastY[slot]
                    pointerLastX[slot] = x
                    pointerLastY[slot] = y
                    pointerMovedDist[slot] += abs(dx) + abs(dy)

                    if (pointerBindings[slot] == BIND_LOOK_PAD) {
                        if (isCursorMode) {
                            cursorX = (cursorX + dx * 1.25f).coerceIn(0f, width.toFloat())
                            cursorY = (cursorY + dy * 1.25f).coerceIn(0f, height.toFloat())
                            inputBridge?.sendMouseEvent(
                                x = cursorX,
                                y = cursorY,
                                button = GlfwKeys.NO_CODE,
                                isPressed = false,
                                isRelative = false
                            )
                            needsRedraw = true
                        } else if (dx != 0f || dy != 0f) {
                            inputBridge?.sendMouseEvent(
                                x = dx * 1.35f,
                                y = dy * 1.35f,
                                button = GlfwKeys.NO_CODE,
                                isPressed = false,
                                isRelative = true
                            )
                        }
                    }
                }
                if (needsRedraw) invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                releaseAllActivePointers()
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val actionIndex = event.actionIndex
                val pointerId = event.getPointerId(actionIndex)
                val slot = findSlot(pointerId)
                if (slot >= 0) {
                    val binding = pointerBindings[slot]
                    if (binding in buttons.indices) {
                        releaseButtonIfNoOtherPointer(binding, excludeSlot = slot)
                    } else if (binding == BIND_LOOK_PAD && isCursorMode) {
                        // Quick tap on open canvas in Cursor mode performs a left click at virtual cursor
                        if (pointerMovedDist[slot] < 14f * density) {
                            inputBridge?.sendMouseEvent(
                                cursorX, cursorY, GlfwKeys.GLFW_MOUSE_BUTTON_LEFT, true, false
                            )
                            inputBridge?.sendMouseEvent(
                                cursorX, cursorY, GlfwKeys.GLFW_MOUSE_BUTTON_LEFT, false, false
                            )
                            onHudMessage?.invoke("[HUD] Cursor LMB click (${cursorX.toInt()}, ${cursorY.toInt()})")
                        }
                    }
                    freeSlot(slot)
                    invalidate()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun pressButton(index: Int) {
        val btn = buttons[index]
        if (btn.actionType == TouchActionType.TOGGLE_CURSOR_MODE) {
            isCursorMode = !isCursorMode
            btn.isPressed = true
            onHudMessage?.invoke(
                if (isCursorMode) "[HUD] Switched to Cursor Mode (Inventory/Chests)"
                else "[HUD] Switched to Camera Look Mode"
            )
            return
        }
        if (!btn.isPressed) {
            btn.isPressed = true
            when (btn.actionType) {
                TouchActionType.KEY -> {
                    inputBridge?.sendKeyEvent(btn.glfwCode, true)
                    onHudMessage?.invoke("[Input] ${btn.label} DOWN (GLFW=${btn.glfwCode})")
                }
                TouchActionType.MOUSE_BUTTON -> {
                    inputBridge?.sendMouseEvent(
                        x = if (isCursorMode) cursorX else 0f,
                        y = if (isCursorMode) cursorY else 0f,
                        button = btn.glfwCode,
                        isPressed = true,
                        isRelative = !isCursorMode
                    )
                    onHudMessage?.invoke("[Input] Mouse ${btn.label} DOWN (btn=${btn.glfwCode})")
                }
                TouchActionType.TOGGLE_CURSOR_MODE -> Unit
            }
        }
    }

    private fun releaseButtonIfNoOtherPointer(buttonIndex: Int, excludeSlot: Int) {
        for (s in 0 until MAX_POINTERS) {
            if (s != excludeSlot && pointerIds[s] != INVALID_SLOT && pointerBindings[s] == buttonIndex) {
                return
            }
        }
        val btn = buttons[buttonIndex]
        if (!btn.isPressed) return
        btn.isPressed = false
        when (btn.actionType) {
            TouchActionType.KEY -> inputBridge?.sendKeyEvent(btn.glfwCode, false)
            TouchActionType.MOUSE_BUTTON -> inputBridge?.sendMouseEvent(
                x = if (isCursorMode) cursorX else 0f,
                y = if (isCursorMode) cursorY else 0f,
                button = btn.glfwCode,
                isPressed = false,
                isRelative = !isCursorMode
            )
            TouchActionType.TOGGLE_CURSOR_MODE -> Unit
        }
    }

    private fun releaseAllActivePointers() {
        for (s in 0 until MAX_POINTERS) {
            pointerIds[s] = INVALID_SLOT
            pointerBindings[s] = BIND_NONE
        }
        for (i in buttons.indices) {
            val btn = buttons[i]
            if (btn.isPressed) {
                btn.isPressed = false
                when (btn.actionType) {
                    TouchActionType.KEY -> inputBridge?.sendKeyEvent(btn.glfwCode, false)
                    TouchActionType.MOUSE_BUTTON -> inputBridge?.sendMouseEvent(
                        0f, 0f, btn.glfwCode, false, !isCursorMode
                    )
                    TouchActionType.TOGGLE_CURSOR_MODE -> Unit
                }
            }
        }
    }

    private fun findButtonAt(x: Float, y: Float): Int {
        for (i in buttons.indices.reversed()) {
            if (buttons[i].drawBounds.contains(x, y)) return i
        }
        return -1
    }

    private fun findSlot(pointerId: Int): Int {
        for (i in 0 until MAX_POINTERS) {
            if (pointerIds[i] == pointerId) return i
        }
        return -1
    }

    private fun allocateSlot(pointerId: Int): Int {
        val existing = findSlot(pointerId)
        if (existing >= 0) return existing
        for (i in 0 until MAX_POINTERS) {
            if (pointerIds[i] == INVALID_SLOT) {
                pointerIds[i] = pointerId
                return i
            }
        }
        return -1
    }

    private fun freeSlot(slot: Int) {
        pointerIds[slot] = INVALID_SLOT
        pointerBindings[slot] = BIND_NONE
    }

    private fun pointerDistance(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        return hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
    }

    companion object {
        private const val MAX_POINTERS = 10
        private const val INVALID_SLOT = -1
        private const val BIND_NONE = -1
        private const val BIND_LOOK_PAD = -2

        private val COLOR_IDLE_BG = Color.parseColor("#151F27")
        private val COLOR_PRESSED_BG = Color.parseColor("#133D29")
        private val COLOR_EDIT_SELECTED_BG = Color.parseColor("#3B2B10")
        private val COLOR_EMERALD = Color.parseColor("#22E584")
        private val COLOR_EMERALD_STROKE = Color.parseColor("#22E584")
        private val COLOR_AMBER = Color.parseColor("#F59E0B")
    }
}
