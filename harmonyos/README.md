# Codex Go for HarmonyOS NEXT (ArkTS · Stage Model API 12+)

Native HarmonyOS NEXT edition of **Codex Go** (`ai.sol.next.harmony`) built with ArkTS Stage Model, featuring ultra-low-latency multi-protocol inference, HarmonyOS `@ohos.net.connection` + HTTP/2/HTTP/3 streaming turbo, local sandboxed workspace, and a built-in APK/HAP validator + one-tap system installer / EasyAbroad (卓易通) handoff.

> **平台说明**：`iOS 和鸿蒙版本暂不支持虚拟屏任务`。所有虚拟屏手机自动化相关工具已彻底移除，当发起虚拟屏任务时应用将明确提示 `iOS 和鸿蒙版本暂不支持虚拟屏任务`。
>
> **安装说明**：
> - **鸿蒙 3.x / 4.x**：可直接下载安装最新 Android ARM64 APK（`Sol-Next-v0.3.8-build.1085-arm64.apk`），开箱即用。
> - **鸿蒙 NEXT (5.0+)**：使用 DevEco Studio 5.0+ 打开本目录一键编译签名 `.hap` 安装包；内置 APK/HAP 安装器支持校验本地安装包并一键唤起系统安装器或华为「卓易通」兼容容器。

## Core Highlights

- **4 Protocols at Full Strength & Ultra-Low Latency**:
  - OpenAI Responses API, OpenAI Chat Completions (`stream_options`, DeepSeek 64K + `reasoning_content` replay), Anthropic Messages (Extended Thinking + signed thinking replay + 3-breakpoint Prompt Caching + 64K output), Google Gemini Native (`thinkingConfig` + `thoughtSignature` + 65K output), and zero-wasted-RTT Auto-Detect.
- **HarmonyOS Network Turbo**:
  - `@ohos.net.connection` live Wi-Fi ↔ 5G ↔ VPN monitor + debounced credential-free TLS pre-warming + `@ohos.net.http` zero-buffering `requestInStream` SSE delivery.

## Run Core Unit Tests

```bash
bun test
```
