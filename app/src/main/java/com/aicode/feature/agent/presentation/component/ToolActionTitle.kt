package com.aicode.feature.agent.presentation.component

import androidx.annotation.StringRes
import com.aicode.R
import com.aicode.feature.agent.domain.analysis.ProjectTool
import com.aicode.feature.agent.domain.tool.engineeringReadIds
import com.aicode.feature.agent.domain.tool.engineeringWriteIds
import com.aicode.feature.apkanalysis.domain.ApkTool
import java.util.Locale

@StringRes
internal fun toolActionPlaceholderRes(toolName: String?): Int = when (val name = toolName?.lowercase(Locale.ROOT)) {
    "readfile", in ApkTool.lowercaseIds, in ProjectTool.lowercaseIds, in engineeringReadIds -> R.string.chat_tool_action_read_file
    "editfile", in engineeringWriteIds -> R.string.chat_tool_action_edit_file
    "writefile" -> R.string.chat_tool_action_write_file
    "sendfile" -> R.string.chat_tool_action_send_file
    "viewimage" -> R.string.chat_tool_action_view_image
    "generateimage" -> R.string.chat_tool_action_generate_image
    "list" -> R.string.chat_tool_action_list_directory
    "search" -> R.string.chat_tool_action_search_code
    "websearch" -> R.string.chat_tool_action_search_web
    "webfetch" -> R.string.chat_tool_action_fetch_page
    "bash", "root", "shizuku", "runtests" -> R.string.chat_tool_action_execute_command
    "terminal" -> R.string.chat_tool_action_manage_terminal
    "task" -> R.string.chat_tool_action_manage_subagent
    "todo" -> R.string.chat_tool_action_update_todo
    "memory" -> R.string.chat_tool_action_manage_memory
    "chathistory" -> R.string.chat_tool_action_read_history
    "browser" -> R.string.chat_tool_action_operate_browser
    "devicesession" -> R.string.chat_tool_action_device_session
    "deviceinfo" -> R.string.chat_tool_action_device_info
    "deviceapps" -> R.string.chat_tool_action_device_apps
    "devicescreenshot" -> R.string.chat_tool_action_device_screenshot
    "deviceuitree" -> R.string.chat_tool_action_device_ui_tree
    "deviceaction" -> R.string.chat_tool_action_device_action
    "devicewait" -> R.string.chat_tool_action_device_wait
    "deviceinstall" -> R.string.chat_tool_action_device_install
    "devicelaunch" -> R.string.chat_tool_action_device_launch
    "devicelogcat" -> R.string.chat_tool_action_device_logcat
    "devicecrashtrace" -> R.string.chat_tool_action_device_crash_trace
    "deviceperformance" -> R.string.chat_tool_action_device_performance
    "deviceuitest" -> R.string.chat_tool_action_device_ui_test
    "devicevisualdiff" -> R.string.chat_tool_action_device_visual_diff
    "askuserquestion" -> R.string.chat_tool_action_ask_user
    "submitplan" -> R.string.chat_tool_action_submit_plan
    "loadskill" -> R.string.chat_tool_action_load_skill
    "messageparent" -> R.string.chat_tool_action_message_parent
    "goalstatus" -> R.string.chat_tool_action_update_goal
    "managemcp" -> R.string.chat_tool_action_manage_services
    else -> if (name?.startsWith("mcp__") == true) R.string.chat_tool_action_external
        else R.string.chat_tool_action_generic
}
