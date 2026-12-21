# Codex Go for iOS (SwiftUI · iOS 17+)

Native iOS edition of **Codex Go** (`ai.sol.next.ios`) built with SwiftUI, featuring ultra-low-latency multi-protocol inference, HTTP/3 QUIC 0-RTT + MPTCP mobile networking, local sandboxed coding workspace, and a built-in package/APK verifier + zero-cable LAN installer.

> **平台说明**：`iOS 和鸿蒙版本暂不支持虚拟屏任务`。所有虚拟屏手机自动化相关工具已彻底移除，当发起虚拟屏任务时应用将明确提示 `iOS 和鸿蒙版本暂不支持虚拟屏任务`。

## Core Highlights

- **4 Protocols at Full Strength & Ultra-Low Latency**:
  - **OpenAI Responses API** (`/v1/responses`), **OpenAI Chat Completions** (`/v1/chat/completions`, `stream_options`, DeepSeek 64K `max_tokens` + `reasoning_content` replay, `prompt_cache_key`)
  - **Anthropic Messages API** (`/v1/messages`, Extended Thinking + signed thinking replay, **3-breakpoint Prompt Caching** across system + tools + history, merged parallel `tool_use`/`tool_result` turns, up to `64K` output)
  - **Google Gemini Native API** (`:streamGenerateContent?alt=sse`, `thinkingConfig` for Gemini 2.5 & 3, `thoughtSignature` replay, merged parallel `functionResponse` turns, `65K` output)
  - **Auto-Detect** with zero wasted probe RTTs on known Chat-only official hosts + 5-min per-route capability cache
- **Extreme iOS Mobile Network Stack**:
  - `URLSession` tuned with `assumesHTTP3Capable = true` (HTTP/3 QUIC 0-RTT), Apple MPTCP (`multipathServiceType = .interactive`), `networkServiceType = .responsiveData` (Wi-Fi WMM priority), TLS 1.3, 12 concurrent connections/host
  - Live `NWPathMonitor` Wi-Fi ↔ 5G ↔ VPN handoff watcher with automatic credential-free TLS 1.3 / HTTP/3 pre-warming
- **Direct Install `.ipa` & Built-in Package / APK LAN Installer**:
  - Prebuilt ARM64 `.ipa` (`CodexGo-v0.3.8-build.1085-iOS.ipa`) ready for AltStore / SideStore / TrollStore / Sideloadly / enterprise signing
  - Built-in `.apk` / `.hap` / `.ipa` validator + instant local Wi-Fi HTTP installer URL so nearby Android / HarmonyOS 3/4 devices can install APKs in one tap (note: Apple iOS itself cannot natively execute Android `.apk` binaries)

## Build & Test

```bash
swift test
```
