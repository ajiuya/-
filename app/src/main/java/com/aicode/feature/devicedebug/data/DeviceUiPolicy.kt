package com.aicode.feature.devicedebug.data

import android.text.InputType
import android.view.accessibility.AccessibilityWindowInfo
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DeviceRect

internal data class DeviceUiWindow(
    val id: Int,
    val type: Int,
    val active: Boolean,
    val focused: Boolean,
    val layer: Int,
    val bounds: DeviceRect,
    val displayId: Int,
    val pictureInPicture: Boolean,
)

internal object DeviceUiPolicy {
    const val MAX_NODES = 400
    const val MAX_DEPTH = 32
    const val MAX_TEXT = 16_384
    const val MAX_NODE_TEXT = 2_048
    const val MAX_ACTION_TEXT = 2_048
    const val OBSERVATION_TTL_MS = 10_000L
    val actions = setOf("click", "scrollForward", "scrollBackward", "setText", "back")

    private val containers = setOf(
        "android.view.ViewGroup", "android.widget.FrameLayout", "android.widget.LinearLayout",
        "android.widget.RelativeLayout", "android.widget.TableLayout", "android.widget.TableRow",
        "android.widget.GridLayout", "android.widget.ScrollView", "android.widget.HorizontalScrollView",
        "android.widget.ListView", "android.widget.GridView", "android.widget.ExpandableListView",
        "android.widget.RadioGroup", "android.widget.ViewAnimator", "android.widget.ViewFlipper",
        "android.widget.ViewSwitcher", "android.widget.Toolbar", "android.widget.TabHost",
        "android.widget.TabWidget", "androidx.recyclerview.widget.RecyclerView",
        "androidx.core.widget.NestedScrollView", "androidx.viewpager.widget.ViewPager",
        "androidx.viewpager2.widget.ViewPager2", "androidx.compose.ui.platform.ComposeView",
        "androidx.compose.ui.platform.AndroidComposeView",
    )
    private val widgets = setOf(
        "android.widget.TextView", "android.widget.EditText", "android.widget.Button",
        "android.widget.ImageView", "android.widget.ImageButton", "android.widget.CheckBox",
        "android.widget.RadioButton", "android.widget.Switch", "android.widget.ToggleButton",
        "android.widget.CheckedTextView", "android.widget.ProgressBar", "android.widget.SeekBar",
        "android.widget.RatingBar", "android.widget.Spinner", "android.widget.AutoCompleteTextView",
        "android.widget.MultiAutoCompleteTextView", "android.widget.NumberPicker",
        "android.widget.DatePicker", "android.widget.TimePicker", "android.widget.CalendarView",
        "android.widget.Chronometer", "android.widget.TextClock", "android.widget.Space",
    )

    fun validateAction(action: String, nodeId: String?, text: String?) {
        if (action !in actions) throw DeviceFailure("UNSUPPORTED_ACTION")
        if ((action == "back") != (nodeId == null) || nodeId?.isBlank() == true) {
            throw DeviceFailure("INVALID_ACTION_ARGUMENT")
        }
        if (action == "setText") {
            if (text == null || text.length > MAX_ACTION_TEXT) throw DeviceFailure("INVALID_ACTION_ARGUMENT")
        } else if (text != null) {
            throw DeviceFailure("INVALID_ACTION_ARGUMENT")
        }
    }

    fun requireFresh(observedAt: Long, now: Long) {
        if (now < observedAt || now - observedAt > OBSERVATION_TTL_MS) {
            throw DeviceFailure("OBSERVATION_STALE")
        }
    }

    fun sensitiveInputType(inputType: Int): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_PHONE -> true
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            InputType.TYPE_CLASS_TEXT -> variation in setOf(
                InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_PERSON_NAME,
                InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS,
            )
            else -> false
        }
    }

    fun requireResourceScope(resourceId: String?, packageName: String) {
        if (resourceId == null) return
        val owner = resourceId.substringBefore(":id/", "")
        if (resourceId.length > 512 || owner !in setOf(packageName, "android") ||
            resourceId.substringAfter(":id/", "").isBlank()
        ) throw DeviceFailure("NODE_SCOPE_MISMATCH")
    }

    fun requireKnownClass(className: String) {
        if (className.contains("webview", ignoreCase = true) || className.startsWith("android.webkit.")) {
            throw DeviceFailure("WEBVIEW_UNSUPPORTED")
        }
        if (className != "android.view.View" && className !in containers && className !in widgets) {
            throw DeviceFailure("CUSTOM_UI_UNSUPPORTED")
        }
    }

    fun requireInspectable(className: String, childCount: Int, hasLabel: Boolean): Boolean {
        requireKnownClass(className)
        if (className == "android.view.View" && childCount == 0 && !hasLabel) {
            throw DeviceFailure("CUSTOM_UI_UNSUPPORTED")
        }
        return hasLabel || className in widgets
    }

    fun selectWindow(windows: List<DeviceUiWindow>): DeviceUiWindow {
        if (windows.any { it.id < 0 } || windows.map { it.id }.toSet().size != windows.size) {
            throw DeviceFailure("WINDOW_AMBIGUOUS")
        }
        val focused = windows.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.active && it.focused &&
                !it.pictureInPicture && !it.bounds.empty()
        }
        if (focused.isEmpty()) throw DeviceFailure("TARGET_NOT_VISIBLE")
        if (focused.size != 1) throw DeviceFailure("WINDOW_AMBIGUOUS")
        val target = focused.single()
        if (target.displayId != 0) throw DeviceFailure("WINDOW_SCOPE_UNSUPPORTED")
        for (other in windows) {
            if (other.id == target.id) continue
            if (other.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                throw DeviceFailure("INPUT_METHOD_VISIBLE")
            }
            if (other.active || other.focused || other.bounds.intersects(target.bounds) ||
                (other.bounds.empty() && other.layer >= target.layer)
            ) throw DeviceFailure("WINDOW_OBSCURED")
        }
        return target
    }

    private fun DeviceRect.empty(): Boolean = right <= left || bottom <= top

    private fun DeviceRect.intersects(other: DeviceRect): Boolean =
        !empty() && !other.empty() && left < other.right && right > other.left &&
            top < other.bottom && bottom > other.top
}

internal class DeviceUiBudget {
    private var nodes = 0
    private var text = 0

    fun visit(depth: Int, childCount: Int) {
        nodes++
        if (nodes > DeviceUiPolicy.MAX_NODES || depth > DeviceUiPolicy.MAX_DEPTH ||
            childCount < 0 || childCount > DeviceUiPolicy.MAX_NODES
        ) throw DeviceFailure("UI_TREE_LIMIT")
    }

    fun read(value: CharSequence?): String? {
        if (value == null) return null
        if (value.length > DeviceUiPolicy.MAX_NODE_TEXT || value.length > DeviceUiPolicy.MAX_TEXT - text) {
            throw DeviceFailure("UI_TEXT_LIMIT")
        }
        text += value.length
        return value.toString()
    }
}
