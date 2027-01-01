package com.aicode.feature.devicedebug.data

import android.text.InputType
import android.view.accessibility.AccessibilityWindowInfo
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DeviceRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DeviceUiPolicyTest {
    @Test fun actionsOnlyAllowNodesAndScopedBack() {
        assertEquals(setOf("click", "scrollForward", "scrollBackward", "setText", "back"), DeviceUiPolicy.actions)
        for (action in listOf("click", "scrollForward", "scrollBackward")) {
            DeviceUiPolicy.validateAction(action, "node", null)
        }
        DeviceUiPolicy.validateAction("back", null, null)
        DeviceUiPolicy.validateAction("setText", "node", "")
        for (action in listOf("swipe", "tap", "gesture", "home", "recent", "CLICK")) {
            failure("UNSUPPORTED_ACTION") { DeviceUiPolicy.validateAction(action, "node", null) }
        }
        failure("INVALID_ACTION_ARGUMENT") { DeviceUiPolicy.validateAction("back", "node", null) }
        failure("INVALID_ACTION_ARGUMENT") { DeviceUiPolicy.validateAction("click", null, null) }
        failure("INVALID_ACTION_ARGUMENT") { DeviceUiPolicy.validateAction("click", "", null) }
        failure("INVALID_ACTION_ARGUMENT") { DeviceUiPolicy.validateAction("click", "node", "secret") }
        failure("INVALID_ACTION_ARGUMENT") { DeviceUiPolicy.validateAction("setText", "node", null) }
        failure("INVALID_ACTION_ARGUMENT") {
            DeviceUiPolicy.validateAction("setText", "node", "x".repeat(DeviceUiPolicy.MAX_ACTION_TEXT + 1))
        }
    }

    @Test fun observationExpiryHasAnInclusiveTenSecondLimitAndRejectsClockRollback() {
        DeviceUiPolicy.requireFresh(1_000, 11_000)
        failure("OBSERVATION_STALE") { DeviceUiPolicy.requireFresh(1_000, 11_001) }
        failure("OBSERVATION_STALE") { DeviceUiPolicy.requireFresh(1_000, 999) }
    }

    @Test fun passwordAndSensitiveInputVariationsAreBlockedWithFlagsPresent() {
        for (variation in listOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_PERSON_NAME,
            InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS,
        )) {
            assertTrue(DeviceUiPolicy.sensitiveInputType(InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS))
        }
        assertTrue(DeviceUiPolicy.sensitiveInputType(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertTrue(DeviceUiPolicy.sensitiveInputType(InputType.TYPE_CLASS_PHONE))
        assertFalse(DeviceUiPolicy.sensitiveInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE))
        assertFalse(DeviceUiPolicy.sensitiveInputType(InputType.TYPE_CLASS_NUMBER))
    }

    @Test fun foreignOrMalformedResourceIdsAreNotTreatedAsTargetResources() {
        DeviceUiPolicy.requireResourceScope(null, "com.example.target")
        DeviceUiPolicy.requireResourceScope("com.example.target:id/accept", "com.example.target")
        DeviceUiPolicy.requireResourceScope("android:id/content", "com.example.target")
        for (resource in listOf("accept", "other.package:id/accept", "com.example.target:id/", "com.example.target:other/accept")) {
            failure("NODE_SCOPE_MISMATCH") { DeviceUiPolicy.requireResourceScope(resource, "com.example.target") }
        }
    }

    @Test fun unknownCustomDrawnOrWebContentIsNotInferredSafeFromItsLabel() {
        assertTrue(DeviceUiPolicy.requireInspectable("android.widget.Button", 0, true))
        assertFalse(DeviceUiPolicy.requireInspectable("android.widget.FrameLayout", 1, false))
        DeviceUiPolicy.requireInspectable("android.view.View", 0, true)
        failure("CUSTOM_UI_UNSUPPORTED") { DeviceUiPolicy.requireInspectable("android.view.View", 0, false) }
        for (className in listOf("com.example.CanvasView", "android.view.SurfaceView", "android.view.TextureView")) {
            failure("CUSTOM_UI_UNSUPPORTED") { DeviceUiPolicy.requireInspectable(className, 0, true) }
        }
        for (className in listOf("android.webkit.WebView", "com.example.CustomWebView")) {
            failure("WEBVIEW_UNSUPPORTED") { DeviceUiPolicy.requireInspectable(className, 0, true) }
        }
    }

    @Test fun windowSelectionOnlyAllowsOneForegroundApplicationWithoutObscuration() {
        val target = window()
        val statusBar = window(id = 2, type = AccessibilityWindowInfo.TYPE_SYSTEM, bounds = DeviceRect(0, 0, 100, 10), active = false)
        assertEquals(target, DeviceUiPolicy.selectWindow(listOf(target, statusBar)))
        failure("TARGET_NOT_VISIBLE") { DeviceUiPolicy.selectWindow(emptyList()) }
        failure("TARGET_NOT_VISIBLE") { DeviceUiPolicy.selectWindow(listOf(target.copy(focused = false))) }
        failure("TARGET_NOT_VISIBLE") { DeviceUiPolicy.selectWindow(listOf(target.copy(type = AccessibilityWindowInfo.TYPE_SYSTEM))) }
        failure("TARGET_NOT_VISIBLE") { DeviceUiPolicy.selectWindow(listOf(target.copy(pictureInPicture = true))) }
        failure("WINDOW_AMBIGUOUS") { DeviceUiPolicy.selectWindow(listOf(target, target.copy(id = 2))) }
        failure("WINDOW_SCOPE_UNSUPPORTED") { DeviceUiPolicy.selectWindow(listOf(target.copy(displayId = 1))) }
        failure("WINDOW_OBSCURED") {
            DeviceUiPolicy.selectWindow(listOf(target, statusBar.copy(bounds = DeviceRect(0, 9, 100, 12))))
        }
        failure("WINDOW_OBSCURED") {
            DeviceUiPolicy.selectWindow(listOf(target, statusBar.copy(type = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, bounds = target.bounds)))
        }
        failure("INPUT_METHOD_VISIBLE") {
            DeviceUiPolicy.selectWindow(listOf(target, statusBar.copy(type = AccessibilityWindowInfo.TYPE_INPUT_METHOD)))
        }
    }

    @Test fun boundedTraversalRejectsRatherThanReturningAnUninspectedPartialPage() {
        val nodes = DeviceUiBudget()
        repeat(DeviceUiPolicy.MAX_NODES) { nodes.visit(0, 0) }
        failure("UI_TREE_LIMIT") { nodes.visit(0, 0) }
        failure("UI_TREE_LIMIT") { DeviceUiBudget().visit(DeviceUiPolicy.MAX_DEPTH + 1, 0) }
        failure("UI_TREE_LIMIT") { DeviceUiBudget().visit(0, DeviceUiPolicy.MAX_NODES + 1) }
        val text = DeviceUiBudget()
        repeat(DeviceUiPolicy.MAX_TEXT / DeviceUiPolicy.MAX_NODE_TEXT) { text.read("x".repeat(DeviceUiPolicy.MAX_NODE_TEXT)) }
        failure("UI_TEXT_LIMIT") { text.read("x") }
        failure("UI_TEXT_LIMIT") { DeviceUiBudget().read("x".repeat(DeviceUiPolicy.MAX_NODE_TEXT + 1)) }
    }

    private fun window(
        id: Int = 1,
        type: Int = AccessibilityWindowInfo.TYPE_APPLICATION,
        bounds: DeviceRect = DeviceRect(0, 10, 100, 200),
        active: Boolean = true,
    ) = DeviceUiWindow(id, type, active, active, 1, bounds, 0, false)

    private fun failure(code: String, block: () -> Unit) {
        try {
            block()
            fail("Expected $code")
        } catch (failure: DeviceFailure) {
            assertEquals(code, failure.code)
        }
    }
}
