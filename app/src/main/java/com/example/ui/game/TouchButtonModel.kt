package com.example.ui.game

import android.graphics.RectF

/**
 * Standard LWJGL3 / GLFW3 key & mouse button codes expected by Minecraft Java Edition.
 */
object GlfwKeys {
    const val GLFW_KEY_SPACE = 32
    const val GLFW_KEY_A = 65
    const val GLFW_KEY_D = 68
    const val GLFW_KEY_E = 69
    const val GLFW_KEY_Q = 81
    const val GLFW_KEY_S = 83
    const val GLFW_KEY_W = 87
    const val GLFW_KEY_ESCAPE = 256
    const val GLFW_KEY_LEFT_SHIFT = 340

    const val GLFW_MOUSE_BUTTON_LEFT = 0
    const val GLFW_MOUSE_BUTTON_RIGHT = 1
    const val NO_CODE = -1
}

enum class TouchActionType {
    KEY,
    MOUSE_BUTTON,
    TOGGLE_CURSOR_MODE
}

/**
 * Lightweight immutable-config + pre-allocated RectF model for Canvas-drawn HUD controls.
 * Keeping drawBounds pre-allocated avoids object churn during 60fps onDraw / onTouchEvent.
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
    var isPressed: Boolean = false,
    val drawBounds: RectF = RectF()
) {
    companion object {
        fun defaultLayout(): List<TouchButtonModel> = listOf(
            // Left thumb WASD movement cluster
            TouchButtonModel("key_w", "W", TouchActionType.KEY, GlfwKeys.GLFW_KEY_W, 0.105f, 0.48f, 52f, 52f),
            TouchButtonModel("key_a", "A", TouchActionType.KEY, GlfwKeys.GLFW_KEY_A, 0.040f, 0.64f, 52f, 52f),
            TouchButtonModel("key_s", "S", TouchActionType.KEY, GlfwKeys.GLFW_KEY_S, 0.105f, 0.79f, 52f, 52f),
            TouchButtonModel("key_d", "D", TouchActionType.KEY, GlfwKeys.GLFW_KEY_D, 0.170f, 0.64f, 52f, 52f),

            // Top-left utility controls
            TouchButtonModel("key_esc", "ESC", TouchActionType.KEY, GlfwKeys.GLFW_KEY_ESCAPE, 0.025f, 0.05f, 54f, 40f),
            TouchButtonModel("toggle_cursor", "MOUSE", TouchActionType.TOGGLE_CURSOR_MODE, GlfwKeys.NO_CODE, 0.025f, 0.17f, 64f, 40f),

            // Right thumb action & mouse cluster
            TouchButtonModel("key_jump", "JMP", TouchActionType.KEY, GlfwKeys.GLFW_KEY_SPACE, 0.855f, 0.72f, 66f, 66f),
            TouchButtonModel("key_sneak", "SNK", TouchActionType.KEY, GlfwKeys.GLFW_KEY_LEFT_SHIFT, 0.755f, 0.77f, 56f, 48f),
            TouchButtonModel("key_inv", "INV", TouchActionType.KEY, GlfwKeys.GLFW_KEY_E, 0.755f, 0.60f, 56f, 48f),
            TouchButtonModel("key_drop", "Q", TouchActionType.KEY, GlfwKeys.GLFW_KEY_Q, 0.675f, 0.77f, 48f, 48f),
            TouchButtonModel("mouse_lmb", "ATK", TouchActionType.MOUSE_BUTTON, GlfwKeys.GLFW_MOUSE_BUTTON_LEFT, 0.865f, 0.45f, 60f, 54f),
            TouchButtonModel("mouse_rmb", "USE", TouchActionType.MOUSE_BUTTON, GlfwKeys.GLFW_MOUSE_BUTTON_RIGHT, 0.765f, 0.41f, 60f, 54f)
        )
    }
}
