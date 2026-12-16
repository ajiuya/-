package com.aicode.feature.settings.data.repository

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.aicode.feature.terminal.domain.TaskKeepaliveController

internal class XrayRuntimeSettings(private val context: Context) {
    private val preferences = context.getSharedPreferences(TaskKeepaliveController.PREFS, Context.MODE_PRIVATE)

    private fun enabled(key: String) = preferences.all[key] == true

    val enhancedKeepalive get() = enabled(ENHANCED)
    val routeChecks get() = enabled(CHECKS)
    val restoreOnOpen get() = enabled(RESTORE)
    val pending get() = restoreOnOpen && enabled(TaskKeepaliveController.XRAY_PENDING)

    fun userStopped(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val since = preferences.all[STARTED] as? Long ?: return false
        return try {
            context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 16)
                .any { exit ->
                    exit.processName == context.packageName && exit.timestamp >= since &&
                        (exit.reason == ApplicationExitInfo.REASON_USER_REQUESTED ||
                            exit.reason == ApplicationExitInfo.REASON_USER_STOPPED)
                }
        } catch (_: Exception) {
            false
        }
    }

    fun setEnhanced(enabled: Boolean) = check(preferences.edit().putBoolean(ENHANCED, enabled).commit())

    fun setChecks(enabled: Boolean) = check(preferences.edit().putBoolean(CHECKS, enabled).commit())

    // 与划掉任务共用一次互斥检查，防止刚结束的启动晚于 onTaskRemoved 写回恢复标记。
    fun remember(running: Boolean, restore: Boolean = restoreOnOpen): Boolean = synchronized(TaskKeepaliveController) {
        val resume = running && restore && !TaskKeepaliveController.states.value.suspended
        if (restore == restoreOnOpen && enabled(TaskKeepaliveController.XRAY_PENDING) == resume) return true
        preferences.edit().putBoolean(RESTORE, restore)
            .putLong(STARTED, if (resume) System.currentTimeMillis() else 0L)
            .putBoolean(TaskKeepaliveController.XRAY_PENDING, resume).commit()
    }

    private companion object {
        const val STARTED = "xray_restore_since"
        const val ENHANCED = "xray_enhanced_keepalive"
        const val CHECKS = "xray_route_checks"
        const val RESTORE = "xray_restore_on_open"
    }
}
