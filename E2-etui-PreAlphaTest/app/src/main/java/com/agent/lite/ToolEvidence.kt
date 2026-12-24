// GPT-6.3 ASTRA [VERIFICATION] BEGIN
// Purpose: ToolEvidence
package com.agent.lite

import com.e2core.contracts.model.Status

internal class ToolEvidence {
    private val failure = Regex("^(权限拒绝|参数错误|工具参数 JSON|未找到工具|未找到 ID:|未找到定时任务|未在手机上找到|无法|尚未授予|尚未启用|查询日历失败|查询通讯录失败|未授权|错误|定位失败|【安全护栏拦截】|Error:|MCP .*失败|远程 MCP .*失败|远程工具未返回结果|创建日程失败|保存记忆失败|设置闹钟失败|启动倒计时失败|拉起.*失败|唤起分享面板失败|时间格式无法解析|读取剪贴板失败|写入剪贴板失败|调节音量失败|打开快捷面板失败|本地工具|本地插件|HTTP 请求失败|触发系统 Intent 失败|向目标控件写入文本失败|点击.*失败|坐标点击执行失败|执行滑动手势失败|执行双指缩放手势失败|发送按键.*失败|截取屏幕画面失败|执行系统动作失败|已拦截：|未知)")
    // GPT [E2-RUNTIME-SIMPLIFY] P0-01 BEGIN
    // Purpose: 优先使用本次执行状态，旧文本接口保留错误适配。
    fun verify(name:String, output:String, observation:ScreenObservation, target:String?, actual:String?):Status {
        observation.toolStatus?.let { return it }
        if (observation.editorOpened) return Status.VERIFIED
        if (failure.containsMatchIn(output)) return Status.FAILED
        if (output.startsWith("Partial:")) return Status.PARTIALLY_VERIFIED
        if (output.isBlank()) return Status.UNKNOWN
        val confirmed = when (name) {
            "file_exists" -> return if (output == "false" || output == "true") Status.VERIFIED else Status.FAILED
            "open_app" -> (target != null && actual == target) || (actual.isNullOrBlank() && output.startsWith("已"))
            "ui_read_screen" -> observation.observed != null
            "ui_input_text" -> return observation.inputStatus
            "ui_tap","ui_swipe","ui_nav","ui_key","ui_pinch" -> observation.changed
            "ui_screenshot" -> output.startsWith("已截取屏幕画面")
            "clipboard_set" -> observation.clipboardConfirmed
            "calendar_insert" -> (observation.eventId ?: 0) > 0
            "share_text","prepare_call_or_sms" -> false
            "get_device_status" -> output.startsWith("设备状态摘要")
            "set_alarm" -> output.startsWith("已调用系统时钟设置")
            "set_timer" -> output.startsWith("已启动系统倒计时")
            "set_volume" -> "音量调节至" in output
            "create_scheduled_task" -> output.startsWith("已创建定时任务")
            "delete_scheduled_task" -> output.startsWith("已删除定时任务")
            else -> name in V2Tools.tools || name in McpManager.READ_ONLY_BUILTIN_TOOLS ||
                name in setOf("save_memory","delete_memory","open_quick_panel")
        }
        return if (confirmed) Status.VERIFIED else Status.UNKNOWN
    }
    // GPT [E2-RUNTIME-SIMPLIFY] P0-01 END
}
