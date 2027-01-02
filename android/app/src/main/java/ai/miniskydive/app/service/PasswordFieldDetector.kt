package ai.miniskydive.app.service

import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Finds out whether the keyboard focus in any visible window is on a password field. */
object PasswordFieldDetector {

    /** True if a password field has focus, or if that cannot be checked. */
    fun isPasswordFocused(): Boolean {
        val service = MiniSkydiveAccessibilityService.activeInstance ?: return true
        return service.windows.any { window ->
            val root = window.root
            if (root == null) {
                window.isActive && window.type == AccessibilityWindowInfo.TYPE_APPLICATION
            } else {
                hasFocusedPassword(root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: root)
            }
        }
    }

    /**
     * Searches [node] and everything below it, because `findFocus` does not report fields inside web pages.
     *
     * ponytail: walks the whole window on the calling thread. A 1500-row web page added under a second per request on
     * the emulator. If that hurts, remember the field from the last TYPE_VIEW_FOCUSED event instead.
     */
    private fun hasFocusedPassword(node: AccessibilityNodeInfo): Boolean =
        (node.isFocused && isPasswordNode(node)) ||
            (0 until node.childCount).any { index -> node.getChild(index)?.let(::hasFocusedPassword) == true }

    /** Also checks the input type, because `isPassword` turns false when the user taps "show password". */
    private fun isPasswordNode(node: AccessibilityNodeInfo): Boolean =
        node.isPassword || isPasswordInputType(node.inputType)

    /** True for every text and number password variation. */
    fun isPasswordInputType(inputType: Int): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }
}
