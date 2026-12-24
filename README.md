# E2 Core
A minimalist, local-first native Android AI Agent.
No sign-up. No cloud relay. Pure Kotlin + Jetpack Compose (`minSdk 26`).
## Highlights
- **BYOK Streaming Chat** — Gemini, ChatGPT, Claude, DeepSeek, and custom OpenAI-compatible endpoints.
- **E2Bot Background Runner** — Isolated async tasks with crash recovery and notification callbacks.
- **3-Tier Screen Automation** — Shizuku off-screen `VirtualDisplay`, Shizuku input injection, and Android `AccessibilityService`.
- **Offline Local Memory** — On-device long-term memory and context compression with zero cloud overhead.
- **MCP Ecosystem** — Remote HTTP/SSE MCP plugins and native Android system tools.
## Quick Start
Requirements: **JDK 17+**, **Android Studio** (or Android SDK `compileSdk 37`).
```bash
cd E2-etui-PreAlphaTest
./gradlew assembleDebug
```
## License
- **Host App (`app/src/`)**: [Apache-2.0](./LICENSE)
- **Core Engines (`app/libs/*.aar`)**: Proprietary closed-source binaries — Copyright (c) 2026 **Ge&luke · E2 Core**. All rights reserved.
