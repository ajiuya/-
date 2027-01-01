package com.aicode.feature.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import com.aicode.feature.devicedebug.data.DeviceUiBridge
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class AjiuAccessibilityService : AccessibilityService() {
    @Inject lateinit var uiBridge: DeviceUiBridge

    override fun onServiceConnected() {
        super.onServiceConnected()
        uiBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        uiBridge.invalidate(this)
    }

    override fun onInterrupt() {
        uiBridge.interrupt(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        uiBridge.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        uiBridge.detach(this)
        super.onDestroy()
    }
}
