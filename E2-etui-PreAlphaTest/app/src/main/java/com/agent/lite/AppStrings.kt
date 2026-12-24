package com.agent.lite

enum class AppLang(val code: String, val label: String) {
    ZH("zh", "简体中文"),
    EN("en", "English")
}

class UiStrings(val lang: AppLang) {
    private val zh = lang == AppLang.ZH

    // App Branding
    val appName = "E2 Core"
    val newChatTitle = if (zh) "新对话" else "New Chat"

    // Main Chat Screen
    val historyDrawerDesc = if (zh) "历史会话" else "Chat History"
    val settingsDesc = if (zh) "设置" else "Settings"
    val summarizedBadge = if (zh) "已摘要" else "Summarized"
    val summaryDialogTitle = if (zh) "当前会话摘要" else "Session Summary"
    val close = if (zh) "关闭" else "Close"
    val cancel = if (zh) "取消" else "Cancel"
    val save = if (zh) "保存" else "Save"
    val confirm = if (zh) "确认" else "Confirm"

    val welcomeTitle = if (zh) "嗨，我是 E2 Core" else "Hi, I'm E2 Core"
    fun welcomeSubtitle(activePluginCount: Int): String = if (zh) {
        if (activePluginCount > 0) "已启用 $activePluginCount 个插件 · 纯本地存储"
        else "纯本地存储 · 长对话记忆 · 插件生态"
    } else {
        if (activePluginCount > 0) "$activePluginCount plugin(s) active · Local-First"
        else "Local-First · Long-Term Memory · Plugins"
    }
    val goConfigKeyBtn = if (zh) "打开设置选择模型并填入 API Key" else "Configure Model & API Key"
    val managePluginsLink = if (zh) "管理本地与远程插件 →" else "Manage Local & Remote Plugins →"
    val quickPrompts = if (zh) {
        listOf(
            "帮我定一个明天早上 7 点 30 分的闹钟，备注起床",
            "帮我打开手机系统设置"
        )
    } else {
        listOf(
            "Set an alarm for 7:30 AM tomorrow labeled Wake Up",
            "Open the system Settings app on my phone"
        )
    }

    val inputPlaceholder = if (zh) "给 E2 Core 发送消息..." else "Message E2 Core..."
    val sendDesc = if (zh) "发送" else "Send"
    val addAttachmentDesc = if (zh) "添加附件" else "Attach"
    val pickImageMenu = if (zh) "相册选图" else "Photo Gallery"
    val takePhotoMenu = if (zh) "拍照识图" else "Take Photo"
    val pickDocMenu = if (zh) "文档 / PDF" else "Document / PDF"
    val voiceInputDesc = if (zh) "语音输入" else "Voice Input"
    val listeningHint = if (zh) "正在倾听，点击结束..." else "Listening, tap to stop..."
    val speakReplyBtn = if (zh) "朗读" else "Speak"
    val stopSpeakBtn = if (zh) "停止朗读" else "Stop"
    val copyCodeBtn = if (zh) "复制代码" else "Copy"
    val copiedToast = if (zh) "已复制到剪贴板" else "Copied to clipboard"
    fun toolCallRequest(name: String, args: String) =
        if (zh) "⚡ 调用工具 $name($args)" else "⚡ Tool call: $name($args)"
    fun toolCallReturn(name: String, result: String) =
        if (zh) "✓ ${name.ifBlank { "工具" }} 返回: $result"
        else "✓ ${name.ifBlank { "Tool" }} output: $result"
    fun memoryUpdatedPill(isDelete: Boolean, detail: String): String = if (zh) {
        if (isDelete) "✦ 已清理记忆 · $detail (点击管理)"
        else "✦ 已更新长期记忆 · $detail (点击管理)"
    } else {
        if (isDelete) "✦ Memory removed · $detail (Tap to manage)"
        else "✦ Memory updated · $detail (Tap to manage)"
    }

    // Tool Approval Card
    fun toolApprovalTitle(name: String) =
        if (zh) "工具调用确认 ($name)" else "Approve Tool Execution ($name)"
    fun toolApprovalArgs(args: String) =
        if (zh) "参数: $args" else "Arguments: $args"
    val reject = if (zh) "拒绝" else "Deny"
    val approveRun = if (zh) "允许执行" else "Approve"

    // History Drawer
    fun sessionCount(n: Int) = if (zh) "$n 条" else "$n"
    val startNewChat = if (zh) "开启新对话" else "New Chat"
    val searchHistoryHint = if (zh) "搜索历史对话..." else "Search history..."
    val longPressRenameTip = if (zh) "长按会话可重命名" else "Long-press a chat to rename"
    val hasSummaryHint = if (zh) "含滚动摘要" else "Summarized"
    val renameDialogTitle = if (zh) "重命名会话" else "Rename Chat"
    val sessionTitleLabel = if (zh) "会话标题" else "Chat Title"

    // Settings Screen Header & Tabs
    val settingsTitle = if (zh) "设置" else "Settings"
    val autoSavedHint = if (zh) "实时自动保存" else "Auto-saved"
    val settingsTabs = if (zh) {
        listOf("模型与接口", "插件", "Agent 规则", "上下文记忆", "通用与数据")
    } else {
        listOf("Models & API", "Plugins", "Agent Rules", "Memory", "General & Data")
    }

    // Tab 0: Models & API
    val providerCardTitle = if (zh) "服务商与接口地址 (Provider & Base URL)" else "Provider & Base URL"
    val providerCardHint = if (zh) {
        "已预置各大官方真实 OpenAI 兼容接口地址，也可选择最下方「自定义接口」填入任意地址："
    } else {
        "Select an official OpenAI-compatible provider preset, or choose Custom URL at the bottom:"
    }
    val providerLabel = if (zh) "大模型服务商" else "LLM Provider"
    val customUrlLabel = if (zh) "自定义 Base URL" else "Custom Base URL"
    val presetUrlLabel = if (zh) "官方 API Base URL (修改后自动切为自定义)" else "Official Base URL (edit to switch to Custom)"
    val apiKeyLabel = if (zh) "API Key (仅保存在本机)" else "API Key (stored locally only)"
    val show = if (zh) "显示" else "Show"
    val hide = if (zh) "隐藏" else "Hide"
    fun modelFieldLabel(fetchedCount: Int): String = if (zh) {
        if (fetchedCount > 0) "选择模型 (已拉取 $fetchedCount 个可用模型)"
        else "模型名称 (请先点击上方测试连接拉取)"
    } else {
        if (fetchedCount > 0) "Select Model ($fetchedCount fetched)"
        else "Model Name (verify connection above to fetch)"
    }
    val modelEmptyPlaceholder = if (zh) "测试连接后自动拉取列表，也可手动输入" else "Verify connection to fetch models, or type manually"
    val testingBtn = if (zh) "正在连接并拉取模型..." else "Verifying & fetching models..."
    val verifyAndPullBtn = if (zh) "测试连接并拉取模型列表" else "Verify Connection & Fetch Models"

    val genParamsTitle = if (zh) "生成参数 (Generation Parameters)" else "Generation Parameters"
    val tempLabel = if (zh) "采样温度 (Temperature)" else "Temperature"
    fun tempHint(v: Float): String = when {
        v <= 0.2f -> if (zh) "严谨精准" else "Precise"
        v <= 0.8f -> if (zh) "平衡自然" else "Balanced"
        else -> if (zh) "发散创意" else "Creative"
    }
    val maxTokensLabel = if (zh) "单次最大输出长度 (Max Tokens)" else "Max Output Tokens"
    val unlimitedTokens = if (zh) "默认不限" else "Default"

    // Tab 1: Plugins
    fun installedPluginsTitle(count: Int) =
        if (zh) "已安装插件 ($count)" else "Installed Plugins ($count)"
    val pluginsCardHint = if (zh) {
        "点击右上角「+」号，可从手机本地文件导入插件（.json / .md / .txt）或连接远程 MCP Server。"
    } else {
        "Tap '+' to import a plugin from local files (.json / .md / .txt) or add a remote MCP Server."
    }
    val noExternalPlugins = if (zh) "暂无外部插件" else "No external plugins added"
    val tapToAddPlugin = if (zh) "点击此处或右上角 + 号添加本地文件插件 / 远程 Server" else "Tap here or '+' to add a local file or remote server plugin"
    val testConnBtn = if (zh) "测试连接" else "Test"
    val checkStatusBtn = if (zh) "校验状态" else "Check"
    val builtinSectionTitle = if (zh) "安卓系统内置工具箱" else "Built-in Android System Tools"
    val builtinBadge = if (zh) "系统内置" else "Built-in"
    val grantPermBtn = if (zh) "去授权" else "Grant"
    val grantA11yBtn = if (zh) "开启无障碍" else "Enable Accessibility"
    val grantOverlayBtn = if (zh) "授权悬浮窗" else "Grant Overlay"
    val permGrantedTag = if (zh) "已授权" else "Granted"
    val builtinUiAutoName = if (zh) "跨应用屏幕自动化" else "Cross-App UI Automation"
    val builtinUiAutoDesc = if (zh) "读取屏幕控件树并模拟点击/输入/滑动（配悬浮窗紧急停止与支付页熔断）" else "Read UI tree and simulate tap/type/swipe with floating stop pill & payment fuse"
    val builtinAlarmName = if (zh) "系统时钟闹钟与倒计时" else "Clock Alarm & Timer"
    val builtinAlarmDesc = if (zh) "支持设置系统闹钟 (set_alarm) 与倒计时器 (set_timer)" else "Set system alarms and countdown timers"
    val builtinOpenAppName = if (zh) "桌面应用启动器" else "App Launcher"
    val builtinOpenAppDesc = if (zh) "按应用名称或包名拉起手机上的已安装 App" else "Launch installed apps by name or package"
    val builtinCalendarName = if (zh) "日历日程管理" else "Calendar Events"
    val builtinCalendarDesc = if (zh) "查询近期日程安排或直接写入带提醒的新日程" else "Query upcoming calendar events or add new events"
    val builtinClipboardName = if (zh) "剪贴板与系统分享" else "Clipboard & System Share"
    val builtinClipboardDesc = if (zh) "读写系统剪贴板文本或一键唤起安卓原生分享面板" else "Read/write clipboard text or open the Android share sheet"
    val builtinContactsName = if (zh) "通讯录与拨号短信辅助" else "Contacts & Safe Dial/SMS"
    val builtinContactsDesc = if (zh) "按姓名查号码并打开系统拨号盘或短信预填页（人工确认拨出）" else "Look up contacts and pre-fill the dialer or SMS composer"
    val builtinDeviceName = if (zh) "设备状态与快捷面板" else "Device Status & Quick Panels"
    val builtinDeviceDesc = if (zh) "查询电量/网络/存储/音量、调节音量或弹出 Wi-Fi/蓝牙快捷面板" else "Check battery/network/storage, adjust volume, or open quick settings panels"
    val builtinNotifName = if (zh) "通知栏消息摘要" else "Notification Summary"
    val builtinNotifDesc = if (zh) "汇总近期通知栏消息（仅内存临时读取，绝不落盘存储）" else "Summarize recent status-bar notifications (RAM-only, never saved to disk)"

    // Add Plugin Modal
    val addPluginTitle = if (zh) "添加插件" else "Add Plugin"
    val modeLocalFile = if (zh) "本地文件导入" else "Local File"
    val modeRemoteServer = if (zh) "远程 Server 添加" else "Remote Server"
    val localFileModalDesc = if (zh) {
        "从手机存储中选择插件文件导入，支持：\n" +
            "• 标准 MCP 配置文件 (mcp.json)\n" +
            "• 本地 JSON 插件 (含 HTTP / Intent 工具与系统提示词)\n" +
            "• Markdown / TXT 技能提示词文件 (如 SKILL.md)"
    } else {
        "Import a plugin file from device storage:\n" +
            "• Standard MCP config (mcp.json)\n" +
            "• Local JSON plugin (HTTP / Intent tools & prompt)\n" +
            "• Markdown / TXT skill file (e.g. SKILL.md)"
    }
    val pickFileBtn = if (zh) "浏览手机本地文件导入..." else "Choose File from Device..."
    val downloadSampleBtn = if (zh) "下载示例本地插件 JSON 到手机方便测试" else "Save a sample local plugin JSON to device"
    val remoteServerModalDesc = if (zh) {
        "连接远程或局域网 MCP Server（兼容 /sse 与 Streamable HTTP /mcp）："
    } else {
        "Connect a remote or LAN MCP Server (supports /sse and Streamable HTTP /mcp):"
    }
    val pluginNameInputLabel = if (zh) "插件显示名称" else "Plugin Name"
    val pluginNamePlaceholder = if (zh) "如：天气查询插件" else "e.g. Weather Service"
    val remoteUrlInputLabel = if (zh) "远程 MCP Server URL" else "Remote MCP Server URL"
    val addBtn = if (zh) "确认添加" else "Add"

    // Tab 2: Agent Rules
    val policyCardTitle = if (zh) "工具执行与授权模式 (Authorization Mode)" else "Authorization & Execution Policy"
    fun policyLabel(p: ToolPolicy): String = when (p) {
        ToolPolicy.FULL_AUTO -> if (zh) "⚡ 全自动授权模式 (Full Auto)" else "⚡ Full Auto-Authorization"
        ToolPolicy.AUTO -> if (zh) "标准自动模式 (Standard)" else "Standard Auto"
        ToolPolicy.ASK -> if (zh) "每次询问确认 (Ask)" else "Ask Every Time"
    }
    fun policyDesc(p: ToolPolicy): String = when (p) {
        ToolPolicy.FULL_AUTO -> if (zh) "免确认自动放行所有工具、E2Bot 后台屏幕接管及网页/文件联动操作（仍保留密码与支付收银台安全熔断）"
            else "Auto-authorize all tools, E2Bot screen control, and web/file actions without prompts (keeps password/payment safety fuse)"
        ToolPolicy.AUTO -> if (zh) "常规工具自动执行；E2Bot 首次接管屏幕或读取外部网页后执行本机操作时需人工确认"
            else "Run standard tools automatically; prompt before E2Bot screen takeover or untrusted external-data local actions"
        ToolPolicy.ASK -> if (zh) "执行任何闹钟、应用拉起、屏幕点击或插件工具前均需点击允许"
            else "Prompt for confirmation before running any tool"
    }
    val autoReturnChatTitle = if (zh) "无障碍操作完成后自动返回聊天页" else "Auto-Return to Chat After UI Actions"
    val autoReturnChatDesc = if (zh) "跨应用点击/输入执行完毕并得出结论后，自动切回 E2 Core 当前聊天窗口展示结果"
        else "Automatically return to E2 Core's chat screen once cross-app UI operations complete"
    val globalRulesTitle = if (zh) "全局自定义规则 (Global Rules)" else "Global Rules (Custom System Prompt)"
    val globalRulesHint = if (zh) {
        "此处填写的角色设定或偏好会自动注入所有会话的 System Prompt。"
    } else {
        "Custom instructions entered here are injected into the System Prompt of every chat."
    }
    val globalRulesInputLabel = if (zh) "全局系统指令 (可选)" else "Global Instructions (Optional)"
    val globalRulesPlaceholder = if (zh) "例如：回答尽量精炼，先给结论再列要点。" else "e.g. Keep answers concise and lead with conclusions."

    val scheduledTasksTitle = if (zh) "定时主动任务" else "Scheduled Proactive Tasks"
    val enableScheduledToolTitle = if (zh) "允许在对话中创建定时任务" else "Allow Creating Tasks in Chat"
    val enableScheduledToolDesc = if (zh) "可直接在聊天中说「每天早上 8 点帮我查日程并通知我」自动建任务" else "Ask E2 Core in chat to run daily or one-off background tasks"
    val addScheduledTaskBtn = if (zh) "新建定时任务" else "Add Task"
    val noScheduledTasksHint = if (zh) "暂无定时任务。可点击右上角「+」新建，或直接在聊天中口述创建。" else "No scheduled tasks yet. Tap '+' or ask in chat to create one."
    val schedTitleLabel = if (zh) "任务名称" else "Task Title"
    val schedPromptLabel = if (zh) "定时执行的指令" else "Prompt to Execute"
    val schedHourLabel = if (zh) "小时 (0-23)" else "Hour (0-23)"
    val schedMinLabel = if (zh) "分钟 (0-59)" else "Minute (0-59)"
    val schedRepeatDailyLabel = if (zh) "每天重复执行" else "Repeat Daily"
    val runNowBtn = if (zh) "立即运行" else "Run Now"
    fun schedTimeBadge(hour: Int, min: Int, daily: Boolean): String {
        val t = String.format("%02d:%02d", hour, min)
        return if (zh) "${if (daily) "每天" else "单次"} $t" else "${if (daily) "Daily" else "Once"} $t"
    }

    // Tab 3: Cross-Chat Memory & Context Compression
    val crossMemoryCardTitle = if (zh) "长期记忆" else "Long-Term Memory"
    val enableCrossMemoryTitle = if (zh) "启用长对话记忆" else "Enable Long-Term Memory"
    val enableCrossMemoryDesc = if (zh) {
        "自动记住你的偏好与重要信息，并在后续对话中按需调用。"
    } else {
        "Remember your preferences and key facts across chats."
    }
    val ltSummarySectionTitle = if (zh) "记忆摘要" else "Memory Summary"
    val refreshSummaryBtn = if (zh) "刷新" else "Refresh"
    val ltSummaryBudgetLabel = if (zh) "摘要长度上限" else "Summary Limit"
    fun ltSummaryStats(rawTok: Int, sumTok: Int, inSum: Int, standby: Int): String =
        "$sumTok / $rawTok Tokens"
    val emptyLtSummaryHint = if (zh) "添加记忆后将自动生成摘要。" else "A summary will appear once memories are added."
    val badgeMergedInSummary = if (zh) "已入摘要" else "In Summary"
    val badgeInSummary = if (zh) "已入摘要" else "In Summary"
    val badgeStandbyFragment = if (zh) "按需调用" else "On-Demand"
    val addMemoryInputLabel = if (zh) "添加记忆" else "Add Memory"
    val addMemoryPlaceholder = if (zh) "输入希望记住的信息..." else "Enter something to remember..."
    val addMemoryBtn = if (zh) "添加" else "Add"
    fun savedMemoriesCount(n: Int) =
        if (zh) "记忆列表 ($n)" else "Saved Memories ($n)"
    val emptyMemoriesHint = if (zh) {
        "暂无记忆。可在上方添加，或在聊天中直接说「记住...」。"
    } else {
        "No memories yet. Add one above or say \"Remember...\" in chat."
    }
    val editMemoryDialogTitle = if (zh) "编辑记忆" else "Edit Memory"
    val clearAllMemoriesBtn = if (zh) "清空全部记忆" else "Clear All Memories"
    val clearMemoriesConfirmTitle = if (zh) "清空全部记忆" else "Clear All Memories"
    val clearMemoriesConfirmBody = if (zh) {
        "确定要清空所有长期记忆吗？此操作不会删除历史聊天记录，但不可恢复。"
    } else {
        "Clear all saved memories? Chat history will not be deleted, but memories cannot be recovered."
    }

    val memoryCardTitle = if (zh) "上下文压缩" else "Context Compression"
    val enableCompressTitle = if (zh) "启用上下文压缩" else "Enable Context Compression"
    val enableCompressDesc = if (zh) {
        "对话较长时在本地自动精简历史上下文。"
    } else {
        "Automatically compact long chat history on device."
    }
    val tokenBudgetLabel = if (zh) "上下文长度上限" else "Context Limit"
    fun tokensUnit(n: Int) = "$n Tokens"
    val protectedBadge = if (zh) "重点" else "Pinned"
    fun memMetaSummary(ver: Int, tok: Int, used: Long): String =
        if (zh) "v$ver · 引用 $used 次" else "v$ver · Used $used"
    val historyVersionsTitle = if (zh) "历史版本" else "Version History"
    fun restoreVersionBtn(ver: Int) = if (zh) "恢复 v$ver" else "Restore v$ver"
    val msgThresholdLabel = if (zh) "触发摘要的消息条数阈值" else "Message Count Threshold"
    fun overMsgs(n: Int) = if (zh) "超过 $n 条" else "> $n msgs"
    val charThresholdLabel = if (zh) "触发摘要的累计字符阈值" else "Character Count Threshold"
    fun charsUnit(n: Int) = if (zh) "$n 字" else "$n chars"

    // Tab 4: General & Data
    val languageCardTitle = if (zh) "界面语言 (Language)" else "Language"
    val appearanceCardTitle = if (zh) "界面外观 (Appearance)" else "Appearance"
    val voiceAutoSpeakTitle = if (zh) "语音播报自动朗读" else "Auto-Speak Assistant Replies"
    val voiceAutoSpeakDesc = if (zh) "回复生成时自动调用系统语音引擎流式朗读" else "Automatically read assistant replies aloud via system TTS"
    fun themeLabel(mode: ThemeMode): String = when (mode) {
        ThemeMode.SYSTEM -> if (zh) "跟随系统" else "System"
        ThemeMode.LIGHT -> if (zh) "浅色" else "Light"
        ThemeMode.DARK -> if (zh) "深色" else "Dark"
    }
    val localDataTitle = if (zh) "纯本地数据管理 (Local-First Data)" else "Local-First Data Management"
    fun localDataDesc(count: Int) = if (zh) {
        "所有 API Key、插件配置与 SQLite 聊天记录 100% 存储在手机本地沙盒，不经过任何第三方中转。当前共有 $count 个本地会话。"
    } else {
        "All API keys, plugins, and SQLite chat histories are stored 100% locally on your device. Current local chats: $count."
    }
    val exportJsonBtn = if (zh) "导出全部对话记录为 JSON 文件" else "Export All Chats to JSON"
    val clearAllBtn = if (zh) "清空全部本地历史会话" else "Clear All Local Chat History"
    val clearConfirmTitle = if (zh) "清空全部历史会话" else "Clear All Chat History"
    val clearConfirmBody = if (zh) {
        "确定要永久删除本地数据库中的所有会话和聊天记录吗？此操作不可恢复。"
    } else {
        "Permanently delete all local sessions and messages? This action cannot be undone."
    }
    val clearConfirmAction = if (zh) "确认清空" else "Delete All"
    val aboutTitle = if (zh) "关于 E2 Core" else "About E2 Core"
    val aboutBody = "E2 Core v0.3.0\nKotlin + Jetpack Compose (Material 3) · Native SQLite · OkHttp · Multimodal & MCP Ecosystem"

    fun pluginBadge(type: PluginSourceType): String = when (type) {
        PluginSourceType.REMOTE_MCP -> if (zh) "远程 MCP" else "Remote MCP"
        PluginSourceType.LOCAL_FILE -> if (zh) "本地文件" else "Local File"
    }

    fun providerName(preset: ProviderPreset): String =
        if (zh) preset.displayNameZh else preset.displayNameEn

    // --- E2Bot Background Task Mode (Per-Task Dedicated Chat Box) ---
    val e2BotTopChip = "E2Bot"
    val e2BotNewTaskBtn = if (zh) "新建任务" else "New Task"
    val e2BotNewTaskTitle = if (zh) "新建 E2Bot 任务" else "New E2Bot Task"
    val e2BotCenterTitle = if (zh) "E2Bot 后台任务" else "E2Bot Tasks"
    val e2BotAllTasksBtn = if (zh) "任务列表" else "Tasks"
    fun e2BotStepsBtn(count: Int) = if (zh) "步骤 ($count)" else "Steps ($count)"
    fun e2BotReceiptBanner(id: Long) = if (zh) {
        "✓ 任务 #$id 已接收并在后台运行，现在可按 Home、切走应用或返回"
    } else {
        "✓ Task #$id received & running in background; safe to press Home or leave"
    }
    val e2BotEmptyHint = if (zh) {
        "每个 E2Bot 任务都拥有自己独立的聊天框，并在本机后台异步运行。\n交代任务后即可按 Home 或切去其他应用，有结果或需要屏幕确认时会通知你。"
    } else {
        "Each E2Bot task has its own dedicated chat box and runs asynchronously in the background.\nSubmit a task, press Home or switch apps, and get notified when ready."
    }
    val e2BotNewChatWelcomeTitle = if (zh) "创建独立后台任务" else "New Background Task"
    val e2BotNewChatWelcomeSub = if (zh) {
        "在此聊天框发送任务后，E2Bot 会在本机后台独立执行，不占用常规对话列表。"
    } else {
        "Send a task below. E2Bot will execute it independently in the background."
    }
    val e2BotQuickPrompts = if (zh) {
        listOf(
            "查询当前设备电量与网络状态，整理一份简短报告",
            "先把“后台巡检记录”写入剪贴板，再打开系统设置查看顶部菜单项"
        )
    } else {
        listOf(
            "Check current battery and network status and summarize",
            "Copy 'Inspection Note' to clipboard, then open Settings and read top items"
        )
    }
    val e2BotNewInputPlaceholder = if (zh) "输入交给 E2Bot 后台执行的任务..." else "Enter a task for E2Bot to run in background..."
    val e2BotFollowUpPlaceholder = if (zh) "在此任务聊天框继续追问或补充指令..." else "Send a follow-up instruction in this task..."
    val e2BotWaitingInputPlaceholder = if (zh) "请先在上方卡片确认或停止当前任务..." else "Resolve or stop the action above first..."
    val e2BotDeleteTaskDesc = if (zh) "删除任务" else "Delete task"
    val e2BotSafeLeaveTip = if (zh) "正在后台执行中，可随时按 Home 或离开此窗口" else "Running in background; safe to leave"
    val e2BotStopBtn = if (zh) "停止任务" else "Stop"
    val e2BotHandleNowBtn = if (zh) "进入处理" else "Open"
    val e2BotWaitingCardTitle = if (zh) "⏸ 等待你确认后继续" else "⏸ Waiting for Your Action"
    val e2BotAllowScreenBtn = if (zh) "允许使用屏幕并继续" else "Allow Screen & Continue"
    val e2BotContinueBtn = if (zh) "继续执行" else "Continue"
    val e2BotInterruptedCardTitle = if (zh) "⚠ 执行中断" else "⚠ Execution Interrupted"
    val e2BotResumeCheckpointBtn = if (zh) "从检查点继续" else "Resume from Checkpoint"
    val e2BotSkipUncertainAndContinueBtn = if (zh) "不重做该步，继续后续推理 (推荐)" else "Skip Re-run & Continue Safely"
    val e2BotRetryUncertainStepBtn = if (zh) "确认未生效，重新执行该步" else "Re-run Uncertain Step"
    val e2BotStepsTimelineTitle = if (zh) "执行步骤记录" else "Execution Steps"

    fun e2BotStatusLabel(status: E2BotTaskStatus): String = when (status) {
        E2BotTaskStatus.QUEUED -> if (zh) "排队中" else "Queued"
        E2BotTaskStatus.RUNNING -> if (zh) "运行中" else "Running"
        E2BotTaskStatus.WAITING_USER -> if (zh) "等待用户" else "Waiting"
        E2BotTaskStatus.INTERRUPTED -> if (zh) "执行中断" else "Interrupted"
        E2BotTaskStatus.COMPLETED -> if (zh) "已完成" else "Completed"
        E2BotTaskStatus.FAILED -> if (zh) "失败" else "Failed"
        E2BotTaskStatus.CANCELLED -> if (zh) "已取消" else "Cancelled"
    }
}
