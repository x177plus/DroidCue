<div align="center">

<img src="./assets/logo.png" width="120" height="120" alt="DroidCue">

<h1>DroidCue</h1>

<p><b>The Android phone that listens</b> — sees the screen, decides, acts, and asks before key steps</p>

<p>
  <a href="./LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0--or--later-blue.svg" alt="License"></a>
  <img src="https://img.shields.io/badge/platform-Android%2011%2B%20%7C%20API%2030--35-3DDC84.svg?logo=android&logoColor=white" alt="Platform">
  <img src="https://img.shields.io/badge/Kotlin-2.0-7F52FF.svg?logo=kotlin&logoColor=white" alt="Kotlin">
  <img src="https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4.svg?logo=jetpackcompose&logoColor=white" alt="Jetpack Compose">
  <img src="https://img.shields.io/badge/ONNX%20Runtime-1.28-005CED.svg" alt="ONNX Runtime">
  <img src="https://img.shields.io/badge/sherpa--onnx-2.0.4-FF6B35.svg" alt="sherpa-onnx">
  <img src="https://img.shields.io/badge/MCP-JSON--RPC%202.0-162A2E.svg" alt="MCP">
  <img src="https://img.shields.io/badge/Gemini%20Live-WebSocket-8E75B2.svg?logo=google&logoColor=white" alt="Gemini Live">
</p>

<p><a href="./README.zh-CN.md">简体中文</a> | <b>English</b></p>

</div>

DroidCue is an "Android phone that listens to you": give it a task by text or voice, and the app uses the Accessibility service to read the current screen and take screenshots, calls the multimodal models you configure to perform screen understanding, decision-making, and tapping/typing/swiping, and asks for your confirmation before critical actions such as sending, paying, or deleting. The phone itself is the execution endpoint, and it also provides an MCP remote task interface, a web console, live sessions (Live), and deterministically replayable automation workflows.

DroidCue is an open-source alternative to [OpenAI Skydive](https://openai.com/index/meet-skydive) for Android: the floating control bar and live-interaction idea are inspired by Skydive, and DroidCue is an independent Android implementation based on Accessibility. It is not affiliated with OpenAI.

> **Experimental / Early-stage software**
>
> DroidCue is still experimental. Device vendors, Android versions, app UI changes, model behavior, and accessibility limitations can cause actions to fail, behave unexpectedly, or contain bugs. Please test carefully and avoid unattended high-risk operations. If you run into a problem, please [open an issue](https://github.com/x177plus/DroidCue/issues) with your device model, Android version, DroidCue version, reproduction steps, and any useful logs or screenshots.

> Documentation languages: [简体中文](README.zh-CN.md) · [English](README.md)  
> Official website: [app.177.plus/DroidCue](https://app.177.plus/DroidCue/)  
> Download: [GitHub Releases](https://github.com/x177plus/DroidCue/releases) · [gh-proxy mirror](https://gh-proxy.com/https://github.com/x177plus/DroidCue/releases)

![DroidCue capabilities: inputs, on-device Agent Core, outcomes and safety boundaries](./assets/diagrams/capabilities.en.png)

![DroidCue screenshots: task home, Live voice, and creating an automation](./assets/screenshots/overview.en.png)

## Key Capabilities

### Standalone Phone Tasks (Mode A)

- Minimal home screen: text task input (including single-turn voice dictation) and a live-instruction entry point; the Live entry is hidden when live sessions are not configured.
- Hybrid perception: `AccessibilityService` reads the active window and multi-window UI trees and compresses them into numbered elements; `takeScreenshot` captures are scaled based on path (768 on the long edge for regular loops, 1280 for single-step visual grounding, 1536 for retries) and are used only in memory; `FLAG_SECURE` pages fall back to the UI tree only.
- Model access: OpenAI-compatible Chat Completions, Anthropic Messages, and Google Gemini; supports image input, SSE streaming output, tool calling, and thinking mode. API keys are encrypted and stored via Android Keystore AES-GCM.
- Agent Loop: up to 30 steps / 10 minutes; supports sequential execution of multiple tools in a single batch, fresh snapshots within a batch, and `snapshot_stale` handling; ordinary steps succeed on dispatch, only explicit post-verification (`expect`) is validated, and the final step is not re-read; `LoopGuard` intercepts repeated actions, no-UI-change actions, and cyclic patterns.
- Tool set: `tap`, `long_press`, `type`, `clear_text`, `scroll`, `swipe`, `press_key`, `launch_app` (package name or app display name), `open_url`, `wait_for`, `wait`, `set_toggle`, `repeat`, `overlay_control`, `plan_routes`, `next_route`, `finish`.
- App launch verification: after `launch_app` or tapping a desktop icon, the foreground app is verified by explicit package name, or by app-label containment when only a display name is given (e.g. "浏览器" matches "华为浏览器"); unnamed requests such as "打开第二个应用" end right after the foreground switch without guessing or looping. Desktop icons use a real coordinate tap first when needed (some OEM launchers report accessibility `ACTION_CLICK` success without actually launching the app).
- Complex instructions: supports sequential compound instructions, planning steps according to on-screen task descriptions/questions, and answering questions in the input box after reading them; check-in tasks without provided steps can open the app by name and try-and-observe with a host-recorded **exploration tree** (`plan_routes` gives candidate routes, `next_route` records a dead end and suggests backtracking to the parent screen). There is no fixed route count or stall quota: every screen node keeps its tried actions, repeating the same ineffective action on the same screen is rejected before dispatch (`exploration_edge_repeat`), a screen with too many distinct ineffective actions is closed (`exploration_node_exhausted`), and only when all planned candidates fail does the run end with `route_budget_exhausted`. Global limits remain 30 actions / 10 minutes.
- Task memory & exploration record: successful standalone tasks with replayable steps save a local memory card (normalized instruction, target app, successful step route, failed branches; 90-day TTL; never screenshots or raw page text). On a later matching instruction the app asks for confirmation before reusing the recorded route as a reference hint; declining or a timeout falls back to normal exploration. The record detail shows the exploration tree (success path plus failed/no-change branches).
- Local apps first: requirements that can be fulfilled by local apps—such as weather, alarms, calendars, calculators, notes, contacts, SMS, music, and navigation—prefer system or installed apps rather than opening browser search by default.
- Language settings: follows system by default; can be set to "Follow system / 简体中文 / English" in Settings; the onboarding screen, settings page, and all Compose UI switch immediately without restart.
- Floating control bar: stays at the top while tasks/live instructions run, showing status and progress; supports swiping up to collapse into a thin strip at the screen edge and tapping to expand; its own overlay is controlled via `overlay_control`, not gesture dragging. When a task fails or is stopped, the bar briefly shows a simplified failure reason (full details remain in History).
- Tap-to-type on the floating bar: tapping the center text area turns the floating bar itself into an inline text field (no separate dialog, no placeholder). While you type, the active task pauses between steps and live microphone input is paused; the submitted text is routed as a live instruction (append or switch task, or start a new one) and is sent directly to an active Live session.

![How a task runs: hybrid perception, model decisions, safety gate, on-device action and read-back verification](./assets/diagrams/task-flow.en.png)

### Offline OCR Fallback

- Local inference: ONNX Runtime Android + PP-OCRv6 Small (about 30 MB, downloaded on demand on first use with byte count and SHA-256 verification).
- Triggering: when the UI tree is missing or text is sparse, workflow targets are missing, and during offline verification, OCR results are merged into the snapshot as `source="ocr"` elements; OCR elements support tap/long-press, while input/clear and toggle states still defer to the UI tree.
- Confirmation policy: ordinary taps on OCR/vision-recognized text (including canvas/game pages with no accessibility tree) no longer force confirmation just because no tree target matches; recognized text that hits payment, send, delete, security, or other risk words still goes through the safety gate.
- Safety boundaries unchanged: hard-protected apps, sensitive apps, password/verification-code pages, and `FLAG_SECURE` are neither screenshotted nor OCR'd; screenshots are never written to disk.

### Live Instructions

- Two-stage offline Chinese recognition on-device (sherpa-onnx: streaming draft + Silero VAD + Paraformer-small finalization, models downloaded on demand about 104 MB); can switch to the system `SpeechRecognizer`.
- Continuous real-time voice listening: as soon as a sentence is judged complete, it is understood and executed; when idle it starts a new task, while with an active task it can decide to append/correct or replace the task, and supports a local stop word for immediate cancellation.
- Local rules first try deterministic steps (system keys, swipe, scroll, open app, tap text, collapse/expand floating window, etc.), executing with zero model calls on a match; on a miss, it proceeds to no-screenshot text planning (`TextPlanner`) with node-tree-first execution; if text planning misses again, it falls back to the visual loop or visual grounding.
- Recorded segments: successful execution steps can be recorded during live instructions, and segments can be deterministically converted into automation drafts by checkbox, without calling a model.
- Focusing/typing in/clearing an input box does not trigger confirmation; only critical steps such as tapping Send, Pay, or Delete require confirmation.

### Live Sessions (Live · Beta)

- Separate opt-in entry point using Gemini Live WebSocket (`BidiGenerateContent`); must be enabled in "Settings → Live Sessions (Live)" with a Gemini API key and model name configured.
- Audio (16 kHz PCM16), screen summaries, and throttled JPEG frames are uploaded in memory; supports model tool calls reusing the Agent safety pipeline and confirmation flow.
- Hard safety boundaries: lock screen, WeChat hard protection, sensitive apps, password/verification-code pages, and `FLAG_SECURE` pages do not send frames or reject operations. DroidCue's own UI is readable/operable like any other app, except secret operations (API Key, Bearer Token, access code, password/lock credentials — reveal/copy/refresh/input are refused and those controls are hidden from snapshots). Only absolutely dangerous actions (money/delete always, send by default) ask for confirmation.
- Shares the execution lock with phone/web live instructions, regular tasks, automation, and MCP, mutually exclusive across the entire chain.

### MCP Remote Tasks (Mode B)

- Embedded Streamable HTTP JSON-RPC 2.0 service (`POST /mcp`) with Bearer Token authentication; defaults to `127.0.0.1:28765`, with optional LAN access.
- Tools: `run_task`, `get_task`, `stop_task`, `send_instruction`; asynchronous execution, with `get_task` supporting long polling up to 30 seconds; does not return screenshots or UI trees.
- `run_task.max_duration_ms` (default 300000, range 5000–1800000) applies across direct starts, queueing, and matched automation workflows; `on_busy=queue|reject`, queue limits, and `idempotency_key` (persisted for 24h) are all implemented.
- Confirmation can only be completed on the phone or a paired web console; MCP cannot approve on the user's behalf. While a task is blocked on a confirmation, `get_task` reports `pending_user_action` with `type: "confirmation"` and the action being confirmed.

### Web Console (Desktop Browser)

- Standalone HTTPS service built into the phone (default `28766`, self-signed certificate; must be enabled in Settings as "Enable Web Console", with LAN access sharing a toggle with MCP).
- Access `https://<phone LAN IP>:28766/` in a browser, or use USB `adb forward tcp:28766 tcp:28766` and then access `https://127.0.0.1:28766/`; pair by entering the 6-digit access code (cookie valid for 30 days).
- Features: text commands, voice dictation, live instructions (real-time text + WebSocket live voice stream), task progress/results, stop task, append/correct instructions, view the current screen frame (automatically hidden on privacy pages), recent tasks, line-by-line live instruction status, and confirmation banner (type/voice "Allow / Deny").
- Layout: desktop-first responsive multi-column layout (sidebar navigation, task input and live status side by side, confirmations and recent tasks in side panels; stacks on narrow screens); shares the same warm neutral light theme and brand color as the app, independent of the desktop's dark mode.
- High-risk confirmations remain bound to a one-time instance and exact phrase; pages do not depend on external network resources and must not be exposed to the public internet.

### Automation (Mode C)

- Workflow data and drafts: edits create a new draft without overwriting saved history; templates and run records are separate; workflow version numbers are internal and not shown in the UI.
- Creation methods: enter an automation sentence to generate a draft, record manual actions to generate a draft, or convert live instruction segments to automation.
- Step editing: action type, target selector, input text, pre-wait, post-verification, timeout/retry, before/after waits, repeat blocks (fixed count or until a feature appears, 1–50 times, max 300 seconds), with manual immediate execution and repeated execution.
- Trigger editing: daily/workdays pick a time with a two-wheel hour/minute picker and quick chips; one-time triggers pick a date on a swipeable month calendar with Today / Tomorrow / Day-after / Next Monday shortcuts, then a time; intervals use a stepper. Trigger summaries show the resolved date, weekday and time.
- Deterministic replay (zero LLM requests on the normal path); when a failure occurs and `aiFallback` is enabled, bounded AI repair is performed only for the failed step (up to 6 steps, `actor=ai_repair`), without automatically rewriting the workflow.
- Immediate execution: global keys (Home/Back/Recents/Notifications) dispatch directly even when DroidCue is in the foreground; if a saved workflow's first screen step is bound to another app while DroidCue is in front, the bound app is launched first, so a saved workflow can be executed right away.
- Scheduling: exact `AlarmManager` triggers (degrade with a prompt if no permission), rescheduling on boot/timezone/time changes, trigger instance persistence and atomic consumption, missed-run inspection, and "Scheduled workflow did not run" notifications (no automatic catch-up runs).
- Lock-screen execution: only for local scheduled workflows with `allowLockedRun` explicitly enabled may a PIN/pattern stored encrypted in Keystore be used to unlock; the run wakes the screen, swipes up from the lock-screen clock/notification view into the credential input, and makes at most one attempt per run; `restoreLockState` requires device administrator permission. A lock-screen wake-up and unlock that returns to DroidCue does not cancel the run.
- Run constraints: idle only (accessibility user-interaction lookback window, default 60 seconds), charging only, Wi-Fi only.

![Automation: build once from a sentence, recording or clip, then replay deterministically with optional bounded AI repair](./assets/diagrams/automation.en.png)

### Security and Privacy

- WeChat `com.tencent.mm` hard protection: blocked end-to-end across perception, screenshots, actions, launching, and Deep Links, failing fast.
- Regular sensitive apps (banking, payment, wallets, password managers) are denied reading and operations by default.
- Password/verification-code pages, system permission/installation dialogs, and lock-screen credential pages pause automation and leave them to the user; verification codes and passwords are neither read nor typed.
- Prompt-injection protection: screen text, web pages, and notifications are untrusted data and must not change rules or bypass safety boundaries; to accomplish the user's explicit goal, reading questions/referring to on-screen instructions is allowed as needed.
- Control confirmation: payment and deletion always require confirmation; sending, changing settings, and security-related operations can be relaxed per settings. Focusing and typing in an input box itself does not require confirmation; ordinary vision/OCR taps do not confirm merely because the accessibility tree target is missing.
- Confirmation UI: confirmations are approved only in the floating overlay, whose bar keeps only Reject / Allow; it never launches DroidCue automatically and no longer uses a full-screen notification to bring the app forward.
- DroidCue's own UI: pages are readable and operable like other apps, including buttons and settings; operations involving keys or credentials (API Key, Bearer Token, web access code, password/lock credentials: reveal/copy/refresh/input) are refused and hidden; only genuinely dangerous actions ask for extra confirmation.
- Data minimization: raw audio and screenshots are not saved by default; API keys, MCP tokens, and lock-screen credentials are encrypted with Keystore AES-GCM; one-tap clearing of local data is provided.
- Stop mechanisms: notification bar, run page, floating window, live-instruction stop word, returning to DroidCue from another app, MCP, and the web console can all cancel and record the source.

### Records, Settings, and Self-Check

- Records page: All/Completed/Stopped/Needs confirmation/Failed/Segments filters, date grouping, actual step flow, voice transcriptions, repeat-block iteration paths, AI repair markers, and "Save as draft".
- Settings page order: Pre-run self-check → Voice and live instructions → Models → Live Sessions (Live) → OCR → Lock screen and auto-unlock → Security and protection → Remote connections (MCP) → Web console → **Language** → **Version Updates** → Data and privacy.
- The language block is below the web console, with options "Follow system / 简体中文 / English", defaulting to Follow system.
- Version updates: checks the [GitHub Releases](https://github.com/x177plus/DroidCue/releases) latest release via the GitHub API, switching to the [gh-proxy](https://gh-proxy.com/)-fronted GitHub API when GitHub is unreachable or rate-limited; shows current version, release notes and APK size, downloads the APK into the app cache (GitHub direct URL first, then gh-proxy on failure or a too-slow transfer), verifies package name, version and signing certificate, and opens the system installer; release tag `vX.Y.Z` should match the APK version. Gitee is only a transitional mirror for apps ≤v0.0.3 and will be retired once old versions are covered.
- Data and privacy: locally stores operation records, workflow drafts and historical snapshots, and redacted audit logs; does not save raw audio; can clear all local data.

## Build

Requires JDK 17+, Android SDK Platform 35, and build-tools.

```powershell
$env:JAVA_HOME = "D:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease
```

- Packages `arm64-v8a` only; offline voice models (about 104 MB) and OCR models (about 30 MB) are not bundled into the APK and are downloaded and verified on demand on first use.

## Installation and First Use

1. Install after connecting the device:
   ```powershell
   adb install -r app/build/outputs/apk/release/app-release.apk
   ```
2. Open DroidCue and read the first-launch notes; allow notifications and grant microphone and overlay permissions as needed.
3. In "Settings → Pre-run self-check", enable the accessibility service (DroidCue screen operation), overlay, battery optimization, and exact alarms.
4. In "Models", select a provider, enter the Base URL, model name, and API key, test the connection, and save; download offline OCR/voice models as needed.
5. Enter a task on the home screen, or turn on live instructions; after configuring Live, the live session entry appears on the home screen.
6. Create/record a workflow on the Automation page, review it, test-run it, then save and enable it.

## Using MCP (Desktop)

1. On the phone, enable "Settings → Remote connections (MCP)" and copy the Bearer Token.
2. On the desktop, forward the port: `adb forward tcp:28765 tcp:28765`.
3. Have the host connect to `http://127.0.0.1:28765/mcp` with `Authorization: Bearer <token>` and `Accept: application/json, text/event-stream`.
4. Flow: `initialize` → `tools/list` → `run_task` → poll `get_task` → `stop_task` / `send_instruction`.

## Using the Web Console (Desktop)

1. On the phone, enable "Settings → Web console (desktop browser)"; if accessing from the same Wi-Fi, also enable "Allow LAN access".
2. Open `https://<phone LAN IP>:28766/` in a browser, or run `adb forward tcp:28766 tcp:28766` and then open `https://127.0.0.1:28766/`.
3. When first prompted about the self-signed certificate, choose "Advanced → Proceed", then enter the 6-digit access code shown on the phone to pair.
4. The page supports text/voice commands, live instructions, confirmation, stop, viewing the current screen, and task status.

## Updating the App

1. Open "Settings → Version Updates" and tap "Check for updates".
2. The app reads the latest GitHub Release through the GitHub API (falling back to the gh-proxy-fronted GitHub API when GitHub is unreachable or rate-limited), compares it with the installed version, and shows the release notes and APK size.
3. Tap "Download update"; the APK is downloaded into the app cache (GitHub direct URL first, switching to gh-proxy on failure or a too-slow transfer) and verified for package name, version tag, and signing certificate.
4. Tap "Install update". On first use Android asks you to allow "Install unknown apps" for DroidCue; after granting permission, returning to DroidCue opens the system installer automatically.
5. Maintainer release convention: create a GitHub Release tagged `vX.Y.Z` matching the app's `versionName` (the first release is `v0.0.1`), attach an `.apk` asset named `DroidCue-vX.Y.Z-arm64.apk` from the next release onward (upload the built `app-release.apk` under that name; earlier releases v0.0.1–v0.0.3 used `app-release.apk`, which the in-app updater still accepts), and increase `versionCode` for subsequent releases. Releases without an `.apk` asset are reported as unavailable. In-app updates no longer use Gitee: new versions rely only on GitHub / gh-proxy. During the transition, still mirror the release to Gitee with `node scripts/release-gitee.mjs --tag vX.Y.Z --apk app/build/outputs/apk/release/app-release.apk --notes-file <notes>` (needs `GITEE_TOKEN`; pushes a `HEAD` snapshot to Gitee `master` and keeps only the latest Release on Gitee), publishing a Release that keeps only the latest APK asset so apps ≤v0.0.3 (with the built-in Gitee fallback) keep updating; retire the script and Gitee mirror once old versions are covered.

## Verification

```powershell
.\gradlew.bat :app:testDebugUnitTest --console=plain
```

Current workspace unit tests cover: Agent multi-step and safety confirmation, dynamic page and sensitive scanning, screenshot consistency, OCR fallback, two-stage live-instruction recognition, Gemini Live protocol and tool bridge, MCP service and queue idempotency, web console/WebSocket voice stream, automation replay and AI Fallback, trigger picker policy, release update verification, data-clear epoch barrier, and UI state and localization (language settings/bilingual docs).

Real-device boundaries (need verification on real devices and real models): accessibility gestures/screenshots/lock-screen OEM differences, microphone and offline model recognition quality, real model decisions and network anomalies, actual page structures, and OCR quality.

## Known Limitations

- WeChat (`com.tencent.mm`) is treated as hard-protected and does not support reading, screenshots, launching, or operations.
- Passwords/verification codes, system permission dialogs, general lock screens, and protected apps are not handled automatically and must be completed by the user (the only exception is the opt-in scheduled workflow unlock below).
- Automation lock-screen unlocking supports PIN/pattern only (with a swipe-up to the credential view), is not guaranteed on all OEM models, and does not support fingerprint/face.
- MCP only provides `POST /mcp` JSON responses; GET SSE streams, stdio bridging, and mDNS are not implemented.
- The web console uses a self-signed certificate only; do not expose it to the public internet.
- Cloud streaming ASR is not integrated; voice recognition uses local offline models or system recognition.
- Models/OCR/voice models and page structures depend on the device and network environment; 100% task success is not guaranteed.

## Community & Acknowledgments

- [LINUX DO](https://linux.do) — a new kind of ideal community. Where possible begins.
- [OpenAI Skydive](https://openai.com/index/meet-skydive) — the desktop computer-use interface that inspired DroidCue's floating control bar and live interaction model. DroidCue is an independent project and is not affiliated with OpenAI.

## License

This project is licensed under the [GNU General Public License v3.0 or later (GPL-3.0-or-later)](LICENSE).

DroidCue — Copyright (C) 2026 DroidCue contributors

This program is free software: you can redistribute it and/or modify it under the terms of the
GNU General Public License as published by the Free Software Foundation, either version 3 of the
License, or (at your option) any later version.

This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
General Public License for more details.

## Star History

[![Star History Chart](https://api.star-history.com/svg?repos=x177plus/DroidCue&type=Date)](https://star-history.com/#x177plus/DroidCue&Date)
