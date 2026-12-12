package com.example.ui.game

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.example.data.prefs.TouchControlPrefs
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Zero-lag single-View Canvas HUD overlay optimized for 2GB–4GB RAM Android phones.
 * - Draws all virtual buttons & optional inventory cursor directly on Canvas (no child ViewGroups).
 * - Pre-allocates all Paint, Path, RectF, and pointer-tracking arrays (zero GC churn per frame).
 * - Pre-computes button pixel bounds ONLY on preset load, edit gestures, or `onSizeChanged()`.
 * - Supports multi-touch WASD + camera look, Toggle Sprint (`GLFW_KEY_LEFT_CONTROL` #1BD96A active state),
 *   F5 Perspective Toggle (`GLFW_KEY_F5`), and toggle/hold Sneak (`GLFW_KEY_LEFT_SHIFT`).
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
    var onCustomModification: (() -> Unit)? = null

    private val prefs = TouchControlPrefs(context)
    private var buttons: List<TouchButtonModel> = prefs.loadLayout()

    private var globalOpacity: Float = prefs.getOpacity(
        fallback = ControlPresetManager.getActivePreset(context).defaultOpacity
    )
    private var globalScale: Float = prefs.getScale(
        fallback = ControlPresetManager.getActivePreset(context).defaultScale
    )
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
    private val pointerDownTimeMs = LongArray(MAX_POINTERS)
    private val pointerPreToggleState = BooleanArray(MAX_POINTERS)

    // Edit mode drag & two-finger pinch resize state
    private var selectedEditIndex: Int = -1
    private var editDragOffsetX: Float = 0f
    private var editDragOffsetY: Float = 0f
    private var pinchActive: Boolean = false
    private var pinchStartDist: Float = 0f
    private var pinchStartW: Float = 0f
    private var pinchStartH: Float = 0f
    private var pinchStartRelW: Float = 0f
    private var pinchStartRelH: Float = 0f
    private var didModifyInEditGesture: Boolean = false

    // Pre-allocated Paints & Path (zero allocations inside onDraw)
    private val buttonFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val buttonStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_TEXT_PRIMARY
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val editBannerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_AMBER
        textAlign = Paint.Align.CENTER
        textSize = 13f * density
        isFakeBoldText = true
    }
    private val cursorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val cursorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_BG_OBSIDIAN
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
            buttons[i].updateDrawBounds(viewWidth, viewHeight, density, globalScale)
        }
    }

    fun loadPresetLayout(
        newButtons: List<TouchButtonModel>,
        opacity: Float,
        scale: Float
    ) {
        releaseAllActivePointers()
        buttons = newButtons
        globalOpacity = opacity.coerceIn(0.20f, 1.0f)
        globalScale = scale.coerceIn(0.70f, 1.45f)
        selectedEditIndex = -1
        recomputeButtonBounds()
        invalidate()
    }

    fun reloadFromPrefs() {
        releaseAllActivePointers()
        buttons = prefs.loadLayout()
        globalOpacity = prefs.getOpacity(ControlPresetManager.getActivePreset(context).defaultOpacity)
        globalScale = prefs.getScale(ControlPresetManager.getActivePreset(context).defaultScale)
        selectedEditIndex = -1
        recomputeButtonBounds()
        invalidate()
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
        releaseAllActivePointers()
        ControlPresetManager.applyPresetImmediately(
            context = context,
            preset = ControlPreset.SURVIVAL,
            overlay = this,
            syncLauncherSettings = true
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val baseAlpha = if (isEditMode) 235 else (globalOpacity * 255f).toInt().coerceIn(45, 255)
        val defaultTextSize = 12f * density * globalScale

        for (i in buttons.indices) {
            val btn = buttons[i]
            val rect = btn.drawBounds
            val isCursorToggleActive = btn.actionType == TouchActionType.TOGGLE_CURSOR_MODE && isCursorMode
            val isKeyToggleActive = (btn.actionType == TouchActionType.TOGGLE_KEY ||
                btn.actionType == TouchActionType.TOGGLE_OR_HOLD_KEY) && btn.isToggled
            val isActiveHighlight = isCursorToggleActive || isKeyToggleActive
            val isEditSelected = isEditMode && i == selectedEditIndex

            when {
                isEditSelected -> {
                    buttonFillPaint.color = COLOR_EDIT_SELECTED_BG
                    buttonStrokePaint.color = COLOR_AMBER
                    labelPaint.color = COLOR_TEXT_PRIMARY
                }
                isActiveHighlight -> {
                    buttonFillPaint.color = COLOR_EMERALD
                    buttonStrokePaint.color = COLOR_EMERALD
                    labelPaint.color = COLOR_TEXT_ON_EMERALD
                }
                btn.isPressed -> {
                    buttonFillPaint.color = COLOR_PRESSED_BG
                    buttonStrokePaint.color = COLOR_EMERALD
                    labelPaint.color = COLOR_TEXT_PRIMARY
                }
                else -> {
                    buttonFillPaint.color = COLOR_IDLE_BG
                    buttonStrokePaint.color = COLOR_IDLE_STROKE
                    labelPaint.color = COLOR_TEXT_PRIMARY
                }
            }

            buttonFillPaint.alpha = when {
                isActiveHighlight -> 225
                btn.isPressed -> 220
                else -> baseAlpha
            }
            buttonStrokePaint.alpha = when {
                isEditMode || isActiveHighlight || btn.isPressed -> 255
                else -> (baseAlpha + 45).coerceAtMost(255)
            }
            labelPaint.alpha = if (isEditMode || isActiveHighlight) 255 else (baseAlpha + 55).coerceAtMost(255)

            val slotTextSize = if (btn.widthIsScreenRatio) {
                min(defaultTextSize, rect.height() * 0.42f).coerceAtLeast(9f * density)
            } else {
                min(defaultTextSize, rect.width() * 0.34f).coerceAtLeast(9f * density)
            }
            labelPaint.textSize = slotTextSize
            val textOffsetY = -(labelPaint.descent() + labelPaint.ascent()) * 0.5f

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
                didModifyInEditGesture = false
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
                    pinchStartRelW = btn.relWidth
                    pinchStartRelH = btn.relHeight
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val idx = selectedEditIndex
                if (idx >= 0) {
                    val btn = buttons[idx]
                    if (pinchActive && event.pointerCount >= 2) {
                        val ratio = (pointerDistance(event) / pinchStartDist).coerceIn(0.6f, 1.8f)
                        btn.widthDp = (pinchStartW * ratio).coerceIn(32f, 140f)
                        btn.heightDp = (pinchStartH * ratio).coerceIn(32f, 140f)
                        if (pinchStartRelW > 0f) {
                            btn.relWidth = (pinchStartRelW * ratio).coerceIn(0.03f, 0.35f)
                        }
                        if (pinchStartRelH > 0f) {
                            btn.relHeight = (pinchStartRelH * ratio).coerceIn(0.05f, 0.35f)
                        }
                        recomputeButtonBounds()
                        didModifyInEditGesture = true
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
                        didModifyInEditGesture = true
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
                if (selectedEditIndex >= 0 && didModifyInEditGesture) {
                    prefs.saveButton(buttons[selectedEditIndex], buttons)
                    prefs.setHasCustomControlModifications(true)
                    onCustomModification?.invoke()
                }
                didModifyInEditGesture = false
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
                pointerDownTimeMs[slot] = SystemClock.uptimeMillis()

                val hitIdx = findButtonAt(x, y)
                if (hitIdx >= 0) {
                    pointerBindings[slot] = hitIdx
                    pressButton(hitIdx, slot)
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

    private fun pressButton(index: Int, slot: Int) {
        val btn = buttons[index]
        when (btn.actionType) {
            TouchActionType.TOGGLE_CURSOR_MODE -> {
                isCursorMode = !isCursorMode
                btn.isPressed = true
                onHudMessage?.invoke(
                    if (isCursorMode) "[HUD] Switched to Cursor Mode (Inventory/Chests)"
                    else "[HUD] Switched to Camera Look Mode"
                )
            }
            TouchActionType.TOGGLE_KEY -> {
                if (!btn.isPressed) {
                    btn.isPressed = true
                    btn.isToggled = !btn.isToggled
                    inputBridge?.sendKeyEvent(btn.glfwCode, btn.isToggled)
                    onHudMessage?.invoke(
                        "[Input] ${btn.label} TOGGLE=${if (btn.isToggled) "ON" else "OFF"} (GLFW=${btn.glfwCode})"
                    )
                }
            }
            TouchActionType.TOGGLE_OR_HOLD_KEY -> {
                if (!btn.isPressed) {
                    btn.isPressed = true
                    pointerPreToggleState[slot] = btn.isToggled
                    if (!btn.isToggled) {
                        btn.isToggled = true
                        inputBridge?.sendKeyEvent(btn.glfwCode, true)
                        onHudMessage?.invoke("[Input] ${btn.label} DOWN (GLFW=${btn.glfwCode})")
                    }
                }
            }
            TouchActionType.KEY -> {
                if (!btn.isPressed) {
                    btn.isPressed = true
                    inputBridge?.sendKeyEvent(btn.glfwCode, true)
                    onHudMessage?.invoke("[Input] ${btn.label} DOWN (GLFW=${btn.glfwCode})")
                }
            }
            TouchActionType.MOUSE_BUTTON -> {
                if (!btn.isPressed) {
                    btn.isPressed = true
                    inputBridge?.sendMouseEvent(
                        x = if (isCursorMode) cursorX else 0f,
                        y = if (isCursorMode) cursorY else 0f,
                        button = btn.glfwCode,
                        isPressed = true,
                        isRelative = !isCursorMode
                    )
                    onHudMessage?.invoke("[Input] Mouse ${btn.label} DOWN (btn=${btn.glfwCode})")
                }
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
            TouchActionType.TOGGLE_KEY -> {
                // Latched key stays in its toggled ON/OFF state until tapped again
            }
            TouchActionType.TOGGLE_OR_HOLD_KEY -> {
                val heldDuration = SystemClock.uptimeMillis() - pointerDownTimeMs[excludeSlot]
                val wasAlreadyToggled = pointerPreToggleState[excludeSlot]
                if (wasAlreadyToggled || heldDuration >= SNEAK_HOLD_THRESHOLD_MS) {
                    btn.isToggled = false
                    inputBridge?.sendKeyEvent(btn.glfwCode, false)
                    onHudMessage?.invoke("[Input] ${btn.label} UP (GLFW=${btn.glfwCode})")
                } else {
                    btn.isToggled = true
                    onHudMessage?.invoke("[Input] ${btn.label} TOGGLE=ON (GLFW=${btn.glfwCode})")
                }
            }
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
            pointerPreToggleState[s] = false
        }
        for (i in buttons.indices) {
            val btn = buttons[i]
            val wasActive = btn.isPressed || btn.isToggled
            btn.isPressed = false
            btn.isToggled = false
            if (wasActive) {
                when (btn.actionType) {
                    TouchActionType.KEY,
                    TouchActionType.TOGGLE_KEY,
                    TouchActionType.TOGGLE_OR_HOLD_KEY -> inputBridge?.sendKeyEvent(btn.glfwCode, false)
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
        pointerPreToggleState[slot] = false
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
        private const val SNEAK_HOLD_THRESHOLD_MS = 260L

        private val COLOR_BG_OBSIDIAN = Color.parseColor("#111315")
        private val COLOR_IDLE_BG = Color.parseColor("#1A1D21")
        private val COLOR_IDLE_STROKE = Color.parseColor("#2A2E35")
        private val COLOR_PRESSED_BG = Color.parseColor("#133D29")
        private val COLOR_EDIT_SELECTED_BG = Color.parseColor("#3B2B10")
        private val COLOR_EMERALD = Color.parseColor("#1BD96A")
        private val COLOR_AMBER = Color.parseColor("#F59E0B")
        private val COLOR_TEXT_PRIMARY = Color.parseColor("#F1F3F5")
        private val COLOR_TEXT_ON_EMERALD = Color.parseColor("#0B1910")
    }
}
