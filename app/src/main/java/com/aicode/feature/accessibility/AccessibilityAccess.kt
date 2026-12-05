package com.aicode.feature.accessibility

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings

internal fun isAjiuAccessibilityServiceEnabled(context: Context): Boolean {
    val enabledServices = Settings.Secure.getString(
        context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    val service = ComponentName(context, AjiuAccessibilityService::class.java)
    return enabledServices.splitToSequence(':').any { ComponentName.unflattenFromString(it) == service }
}

internal fun openAccessibilitySettings(context: Context): Boolean = try {
    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
