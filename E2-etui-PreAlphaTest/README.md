# E2 Core (`E2-etui-preAlphaTest`)

**E2 Core** 是一款极简、高性能、纯本地优先（Local-First）的原生 Android AI Agent（Pre-Alpha 测试版）。

无需注册账号、无云端中间商服务器，支持自带 API Key（BYOK）、本地离线长短期记忆与上下文压缩、**E2Bot** 本机异步后台任务运行、三层屏幕自动化（含 Shizuku 离屏虚拟屏后台操作与无障碍自动化），并以 **MCP（Model Context Protocol）** 作为插件扩展生态。

---

## 核心特性

- **极简原生架构（Zero-Bloat）**
  - 纯 Kotlin + Jetpack Compose（Material 3），`minSdk = 26`。
  - 无 Hilt/Dagger、无 Room/KSP/KAPT 注解处理器，基于 Android 原生 `SQLiteOpenHelper` + `OkHttp` SSE 流式通信，冷启动快、安装包轻量。
- **自带 API Key（BYOK）与多模型兼容**
  - 内置 **Gemini、ChatGPT、Claude、DeepSeek** 服务商预设并支持任意自定义 OpenAI `/v1/chat/completions` 兼容接口，支持一键连接测试与动态模型列表拉取。
- **E2Bot 本机后台异步任务**
  - 每项后台任务拥有独立对话窗口与独立生命周期（排队、运行、等待授权、完成、失败、取消、中断恢复）。
  - 交代任务后即可切回桌面或切换其他应用，任务完成后通过系统通知直达对应执行记录，并内置副作用动作防重放保护。
- **三层屏幕自动化驱动**
  1. **Shizuku 后台离屏虚拟屏（VirtualDisplay）**：应用在后台虚拟屏幕中独立启动并操作，不抢占用户当前前台屏幕（设置页支持一键自检）。
  2. **Shizuku 前台输入注入**：无需保持无障碍长连接即可执行高精度控件点击、滑动与文本输入。
  3. **Android 无障碍服务（AccessibilityService）+ 紧急停止悬浮窗**：标准无障碍控件树观测、手势分发、自动授权模式与一键悬浮急停。
- **纯本地离线记忆与上下文压缩**
  - 跨会话长期记忆（摘要 + 记忆片段）与长对话上下文压缩全部在手机本地离线完成，零额外云端 Token 消耗、零隐私外泄。
- **MCP 插件与原生系统工具**
  - 支持连接远程 HTTP/SSE MCP Server 或导入本地插件配置，动态注入 `tools` 与 `prompts`。
  - 内置打开应用、设置闹钟、定时任务、屏幕读取与交互等原生 Android 能力。

---

## 仓库目录结构

```text
E2-etui-preAlphaTest/
├── app/
│   ├── libs/
│   │   ├── agent-engines-release.aar    # 闭源核心引擎二进制库（R8 混淆编译产物）
│   │   └── lru-nlp-engine-release.aar   # 闭源本地记忆与压缩算法二进制库（R8 混淆编译产物）
│   ├── src/
│   │   ├── main/                        # Android 宿主应用开源代码（UI / ViewModel / MCP / 屏幕驱动 / 存储）
│   │   └── test/                        # 单元测试与回归测试套件
│   └── build.gradle.kts
├── gradle/
├── build.gradle.kts
├── settings.gradle.kts
├── LICENSE                              # Apache-2.0（宿主代码）+ 专有二进制许可声明（app/libs/*.aar）
└── README.md
```

---

## 快速编译与运行

### 环境要求
- **Android Studio** Ladybug / Meerkat 或更新版本
- **JDK 17+**
- **Android SDK**：`compileSdk = 37`（`minSdk = 26`，`targetSdk = 36`）

### 1. 使用 Android Studio 打开
1. 克隆或解压本仓库到本地。
2. 打开 Android Studio -> **Open** -> 选择 `E2-etui-preAlphaTest` 根目录。
3. 等待 Gradle Sync 完成后，连接 Android 真机（Android 8.0+）点击 **Run `app`** 即可安装体验。

### 2. 使用命令行构建与测试

```bash
# 编译 Debug 安装包（输出至 app/build/outputs/apk/debug/app-debug.apk）
./gradlew assembleDebug

# 运行全部本地单元测试
./gradlew testDebugUnitTest
```

*(Windows PowerShell 请使用 `.\gradlew.bat assembleDebug` 与 `.\gradlew.bat testDebugUnitTest`。)*

---

## 开源与闭源许可说明

本项目采用 **开源宿主 + 闭源核心算法二进制库** 的混合发布模式（详见 [`LICENSE`](./LICENSE)）：

1. **开源部分（Apache License 2.0）**：`app/src/` 下的 Android 客户端宿主代码、UI 交互、MCP 客户端、屏幕驱动调度层与构建脚本遵循 **Apache-2.0** 协议开源。
2. **闭源部分（Proprietary Binary Notice）**：`app/libs/` 目录下的 `lru-nlp-engine-release.aar` 与 `agent-engines-release.aar` 为 **Ge&luke / E2 Core** 专有闭源算法模块，仅以预编译混淆二进制形式随包提供，仅供本工程编译运行与非商业测试使用，禁止反编译、逆向工程或独立提取商用。

---

Maintained by **Ge&luke** · **E2 Core**
