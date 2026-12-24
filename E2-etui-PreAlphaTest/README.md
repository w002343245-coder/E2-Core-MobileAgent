# E2 Core (`E2-etui-preAlphaTest`)

**E2 Core** is a minimalist, high-performance, **Local-First** native Android AI Agent (Pre-Alpha Test Release).

Built with zero account sign-up and zero cloud relay servers, E2 Core features Bring-Your-Own-Key (**BYOK**) multi-provider LLM streaming, fully offline on-device long-term memory and context compression, **E2Bot** asynchronous background task execution, a 3-tier screen automation stack (including off-screen background **Shizuku VirtualDisplay** and Android **AccessibilityService**), and an extensible **MCP (Model Context Protocol)** plugin ecosystem.

---

## Key Features

- **Zero-Bloat Native Architecture**
  - Pure **Kotlin + Jetpack Compose (Material 3)** targeting `minSdk = 26` (Android 8.0+).
  - No Hilt/Dagger, no Room, and no KSP/KAPT annotation processors. Built directly on Android's native `SQLiteOpenHelper` and `OkHttp` SSE streaming for instant cold starts and a lightweight footprint.
- **Bring Your Own Key (BYOK) & Multi-Provider Support**
  - Built-in presets for **Gemini, ChatGPT, Claude, and DeepSeek**, plus full support for any custom OpenAI-compatible (`/v1/chat/completions`) streaming & Function Calling endpoint with one-tap connection testing and live model discovery.
- **E2Bot Asynchronous Background Runner**
  - Every background task runs in its own isolated task conversation with an independent lifecycle (`Queued`, `Running`, `Waiting for User`, `Completed`, `Failed`, `Cancelled`, and `Interrupted` crash recovery).
  - Delegate a task, leave the app or switch to other apps, and jump back to the exact execution trace via system notifications—complete with side-effect replay protection on process recovery.
- **3-Tier Screen Automation Engine**
  1. **Shizuku Off-Screen VirtualDisplay**: Launches and operates target apps inside an isolated background virtual display without hijacking your physical foreground screen (includes a 1-tap built-in self-test in Settings).
  2. **Shizuku Foreground Input Injection**: High-precision node tapping, swiping, key events, and text entry without requiring a persistent accessibility connection.
  3. **Android AccessibilityService + Emergency Stop Overlay**: Standard UI hierarchy inspection, gesture dispatch, optional auto-authorization mode, and an always-reachable floating emergency stop button.
- **100% Offline Local Memory & Context Compression**
  - Cross-session long-term memory (hybrid rolling summary + semantic fragments) and conversation context compression run entirely offline on the device—zero extra cloud LLM calls and zero data leakage.
- **MCP Ecosystem & Native Android System Tools**
  - Connect remote HTTP/SSE MCP servers or import local plugin definitions to dynamically inject `tools` and `prompts`.
  - Built-in Android system capabilities including app launching, alarms, scheduled tasks, and UI observation/interaction.

---

## Repository Structure

```text
E2-etui-preAlphaTest/
├── app/
│   ├── libs/
│   │   ├── agent-engines-release.aar    # Proprietary core runtime engines (R8-obfuscated binary)
│   │   └── lru-nlp-engine-release.aar   # Proprietary offline memory & compression engine (R8-obfuscated binary)
│   ├── src/
│   │   ├── main/                        # Open-source Android host app (UI / ViewModel / MCP / Screen Drivers / Storage)
│   │   └── test/                        # Unit & regression test suites
│   └── build.gradle.kts
├── gradle/
├── build.gradle.kts
├── settings.gradle.kts
├── LICENSE                              # Apache-2.0 (host app) + Proprietary Binary License (app/libs/*.aar)
└── README.md
```

---

## Getting Started

### Prerequisites
- **Android Studio** Ladybug / Meerkat or newer
- **JDK 17+**
- **Android SDK**: `compileSdk = 37` (`minSdk = 26`, `targetSdk = 36`)

### 1. Build & Run in Android Studio
1. Clone or extract this repository.
2. Open **Android Studio** -> **Open** -> select the `E2-etui-preAlphaTest` root directory.
3. Wait for Gradle Sync to finish, connect a physical Android device (Android 8.0+), and click **Run `app`**.

### 2. Build & Test via Command Line

```bash
# Build Debug APK (output: app/build/outputs/apk/debug/app-debug.apk)
./gradlew assembleDebug

# Run all local unit tests
./gradlew testDebugUnitTest
```

*(On Windows PowerShell, use `.\gradlew.bat assembleDebug` and `.\gradlew.bat testDebugUnitTest`.)*

---

## Licensing (Open-Source Host + Closed-Source Binary Engines)

This repository uses a **dual-component licensing model** (see [`LICENSE`](./LICENSE) for full terms):

1. **Open-Source Host Application (`Apache License 2.0`)**:
   All Android host source code under `app/src/`, UI layers, MCP client, screen driver routing, and Gradle build scripts are open-sourced under the **Apache License, Version 2.0**.
2. **Proprietary Closed-Source Binary Engines (`All Rights Reserved`)**:
   The prebuilt R8-obfuscated binary archives under `app/libs/` (`lru-nlp-engine-release.aar` and `agent-engines-release.aar`) are proprietary closed-source software owned exclusively by **Ge&luke / E2 Core**. They are distributed strictly for compiling, linking, and non-commercial evaluation of E2 Core; decompilation, reverse engineering, disassembly, or standalone commercial redistribution is strictly prohibited.

---

Maintained by **Ge&luke** · **E2 Core**
