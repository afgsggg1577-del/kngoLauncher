package com.example.ui.game

import android.graphics.RectF
import kotlin.math.min

/**
 * Standard LWJGL3 / GLFW3 key & mouse button codes expected by Minecraft Java Edition.
 */
object GlfwKeys {
    const val GLFW_KEY_SPACE = 32
    const val GLFW_KEY_1 = 49
    const val GLFW_KEY_2 = 50
    const val GLFW_KEY_3 = 51
    const val GLFW_KEY_4 = 52
    const val GLFW_KEY_5 = 53
    const val GLFW_KEY_6 = 54
    const val GLFW_KEY_7 = 55
    const val GLFW_KEY_8 = 56
    const val GLFW_KEY_9 = 57
    const val GLFW_KEY_A = 65
    const val GLFW_KEY_D = 68
    const val GLFW_KEY_E = 69
    const val GLFW_KEY_Q = 81
    const val GLFW_KEY_S = 83
    const val GLFW_KEY_T = 84
    const val GLFW_KEY_W = 87
    const val GLFW_KEY_ESCAPE = 256
    const val GLFW_KEY_F5 = 294
    const val GLFW_KEY_LEFT_SHIFT = 340
    const val GLFW_KEY_LEFT_CONTROL = 341

    const val GLFW_MOUSE_BUTTON_LEFT = 0
    const val GLFW_MOUSE_BUTTON_RIGHT = 1
    const val NO_CODE = -1
}

enum class TouchActionType {
    KEY,
    TOGGLE_KEY,
    TOGGLE_OR_HOLD_KEY,
    MOUSE_BUTTON,
    TOGGLE_CURSOR_MODE
}

/**
 * Lightweight pre-allocated Canvas HUD control model.
 * Uses normalized screen coordinates (`xFraction`/`yFraction` in `0f..1f`) and
 * relative screen-proportion sizes (`relWidth`/`relHeight`) so presets align across
 * all aspect ratios and resolutions without per-frame allocations in `onDraw()`.
 */
data class TouchButtonModel(
    val id: String,
    val label: String,
    val actionType: TouchActionType,
    val glfwCode: Int,
    var xFraction: Float,
    var yFraction: Float,
    var widthDp: Float = 54f,
    var heightDp: Float = 54f,
    var relWidth: Float = 0f,
    var relHeight: Float = 0f,
    var widthIsScreenRatio: Boolean = false,
    var isPressed: Boolean = false,
    var isToggled: Boolean = false,
    val drawBounds: RectF = RectF()
) {
    /**
     * Pure pixel bounds calculation called ONLY on preset load, pinch/drag edit, or `onSizeChanged()`.
     */
    fun computePixelSize(viewWidth: Int, viewHeight: Int, density: Float, globalScale: Float): Pair<Float, Float> {
        val minDim = min(viewWidth, viewHeight).toFloat().coerceAtLeast(1f)
        return if (relWidth > 0f && relHeight > 0f) {
            val rawW = if (widthIsScreenRatio) {
                // Keep horizontal hotbar strips non-overlapping across 4:3, 16:9, and 21:9 screens
                (relWidth * viewWidth * globalScale).coerceAtMost(relWidth * viewWidth * 1.06f)
            } else {
                (relWidth * minDim * globalScale).coerceIn(36f * density, 144f * density)
            }
            val rawH = if (widthIsScreenRatio) {
                (relHeight * minDim * globalScale).coerceIn(28f * density, 76f * density)
            } else {
                (relHeight * minDim * globalScale).coerceIn(36f * density, 144f * density)
            }
            rawW to rawH
        } else {
            (widthDp * density * globalScale) to (heightDp * density * globalScale)
        }
    }

    fun computePixelRect(viewWidth: Int, viewHeight: Int, density: Float, globalScale: Float): FloatArray {
        val (bw, bh) = computePixelSize(viewWidth, viewHeight, density, globalScale)
        val left = (xFraction * viewWidth).coerceIn(0f, (viewWidth - bw).coerceAtLeast(0f))
        val top = (yFraction * viewHeight).coerceIn(0f, (viewHeight - bh).coerceAtLeast(0f))
        return floatArrayOf(left, top, left + bw, top + bh)
    }

    fun updateDrawBounds(viewWidth: Int, viewHeight: Int, density: Float, globalScale: Float) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val rect = computePixelRect(viewWidth, viewHeight, density, globalScale)
        drawBounds.set(rect[0], rect[1], rect[2], rect[3])
    }

    companion object {
        fun defaultLayout(): List<TouchButtonModel> =
            ControlPresetManager.presetButtons(ControlPreset.SURVIVAL)
    }
}
