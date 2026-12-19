<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/logo-dark.png">
    <img src="docs/readme/logo.png" width="252" alt="Droid">
  </picture>
</p>

<h3 align="center">Put your own OpenAI-compatible provider, ChatGPT or Claude plan to work on your phone.</h3>

<p align="center">Droid is an AI that uses your Android apps for you, on a screen of its own, while you keep using your phone.<br>
This is the <a href="https://github.com/deutche042-ctrl/droid-android11">deutche042-ctrl/droid-android11</a> fork of
<a href="https://github.com/AlexanderDetkov/droid">Droid</a>, with Pi as the default lightweight engine.</p>

<p align="center">
  <a href="https://github.com/deutche042-ctrl/droid-android11/actions/workflows/build.yml"><img src="https://github.com/deutche042-ctrl/droid-android11/actions/workflows/build.yml/badge.svg" alt="Build &amp; Release"></a>
  <a href="https://github.com/deutche042-ctrl/droid-android11/releases/latest"><img src="https://img.shields.io/github/v/release/deutche042-ctrl/droid-android11?label=latest%20release" alt="Latest release"></a>
</p>

<p align="center">
  <a href="https://github.com/deutche042-ctrl/droid-android11/releases/latest"><img src="docs/readme/download.png" width="285" alt="Download for Android"></a>
</p>

<p align="center">
  <strong>Android 12+ (API 31) only</strong> · Free and open source (GPL-3.0) ·
  <a href="docs/how-it-works.md">How it works</a>
</p>

> **Android 12+ (API 31) only.** This fork sets `minSdk = 31`; Android 11 (API 30) is not supported. The application
> id is `com.deutche042.droid` (namespace stays `com.adetkov.droid`), so this fork installs beside upstream Droid.
> Releases are signed with a stable keystore stored in the repository's GitHub Actions secrets (`KEYSTORE_BASE64`,
> `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`), so each release installs over the previous one.

> **This fork** makes Pi (earendil-works/pi-coding-agent) the default lightweight engine and skips Claude Code on Pi's
> first "light" install, adds a custom OpenAI-compatible provider shared by Pi and Codex (Base URL, API key, Fetch
> models, context window, max tokens), full thinking levels for Pi (Off through Max) and reasoning levels for Codex,
> fixes Wireless debugging discovery with a manual port fallback, and publishes signed releases automatically while
> syncing with upstream.

<br>

## Screenshots

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/screens-dark.png">
    <img src="docs/readme/screens.png" width="800" alt="Just ask: Droid's home screen. It uses your apps: Dash reading the Tahoe group chat on his own screen. Answers you can use: the app he made, Sam owes you $206.62, with Ask Sam to pay">
  </picture>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/demo-dark.webp">
    <img src="docs/readme/demo.webp" width="560" alt="Asked to fill out a dentist's new patient form, Droid works on its own screen while you keep using your phone: it finds the insurance card in Photos and the X-ray in Drive, fills in the form, and asks before it sends">
  </picture>
</p>

<br>

## What it does

- **Uses your apps.** It taps and types the way you do, on a screen of its own, so it works with almost any app.
- **Does the whole job.** It finds what it needs across your apps and acts in them.
- **Answers you can use.** Not a wall of text, but a small app made for the task, with the next step a tap away.
- **Several tasks at once,** while you keep using your phone or put it away.
- **Ask in a second.** Hold the power button and talk.
- **Pi by default.** New chats start on the lightweight Pi engine, installed on Node.js via npm; Claude Code, Codex
  and OpenCode remain available in Settings. Picking Pi on first run does a **light install** that skips Claude Code.
- **Your own OpenAI-compatible provider, shared by Pi and Codex.** Enter a Base URL, fetch the model list, choose the
  model, context window and max tokens, and pick thinking levels: full levels for Pi (Default, Off, Minimal, Low,
  Medium, High, Extra high, Max) and reasoning levels for Codex (Default, Minimal, Low, Medium, High, Extra high).
- **Speaks your language.** English, Spanish, French, German, Portuguese, Italian, Russian, Ukrainian, Polish, Dutch,
  Chinese, Japanese, Korean, Hindi and Indonesian: the screens, Dash and voice input.
- **No Droid servers.** Your logins stay on your phone, and the code is open. The app only checks this repository's
  GitHub releases for updates once a day.

## Install

1. **Download the [latest release](https://github.com/deutche042-ctrl/droid-android11/releases/latest) on your phone**
   and open it. Most phones need `droid-arm64.apk`; x86_64 emulators and Chromebooks need `droid-x86_64.apk`. Allow
   installing apps from your browser when Android asks, then tap Install.
2. **Open Droid and follow Dash.** Without root, he walks you through turning on Wireless debugging and pairing once.
   If discovery can't find the phone, enter the Wireless debugging port manually (Settings → Wireless debugging →
   "IP address & port"). When Android asks, tick **Always allow on this network**, so Droid starts by itself after a
   restart.
3. **Pick Pi (the default) and connect your model.** Setup takes about five minutes.

**You need** Android 12 or later (API 31) and storage for Droid's Linux (the Pi light install skips Claude Code, so it
needs less), plus about 600 MB for voice, which downloads on Wi-Fi (170 MB in Chinese, Japanese and Korean; 890 MB in
Hindi and Indonesian). Without root, Developer options and USB debugging stay on.

**To remove it,** tap Settings → Setup and updates → Remove Droid's Linux, then uninstall the app.

### Setup with Pi and a custom OpenAI-compatible provider

On Setup's first screen choose **Pi**, then fill in **Connect your model**:

- **Base URL:** your provider's OpenAI-compatible API root, e.g. `https://api.openai.com/v1` (https anywhere; plain
  http only for localhost or a private-network address).
- **API key:** optional for local or keyless endpoints. Settings and the key are saved together as one immutable
  snapshot under `/root/.droid/providers/<id>/` (mode 600; the key is only in `provider.key`, never in
  `provider.json`), and `/root/.droid/provider.current` atomically points at the active snapshot, so a chat never sees
  a new URL with an old key. When editing a saved provider at the same address, leave the key blank to keep the saved
  key (or use **Remove saved key** to delete it); changing the address requires a new key, since a saved key is never
  sent to a different origin.
- **Fetch models / model:** **Fetch models** lists the model ids the endpoint serves (from `/models`); pick one or type
  it. The chosen model is saved as the default model for Pi and can be changed later in Settings.
- **Context window and max tokens:** set how large a context the model has and how much output it may request;
  `droid-engine` writes them into Pi's `models.json` on each turn (defaults: 128,000 context, 16,384 max tokens; Pi's
  max tokens are capped to the context window).
- **Thinking levels:** Settings → Account → "How hard it thinks" sets Pi's thinking level (Default, Off, Minimal, Low,
  Medium, High, Extra high, Max, passed to Pi as `--thinking` when the picked provider model supports it) or Codex's
  reasoning level (Default, Minimal, Low, Medium, High, Extra high). Pi sends Off as `none` (not `off`) and Extra high
  and Max as they are; whether a custom endpoint accepts them depends on the model.
- **API type:** the provider form's selector picks **Chat Completions** (`openai-completions`, the default) or the
  **Responses API** (`openai-responses`) for Pi; the same `wire_api` (`chat` or `responses`) is passed to Codex. Current
  Codex CLIs only accept a custom provider over the Responses API: with **Chat Completions** selected, Codex stays on
  its own sign-in path and only Pi uses the custom provider; choose **Responses API** if you want both.

<details>
<summary>About release signing</summary>
<br>

Every release from this fork is signed with the same keystore, stored in this repository's GitHub Actions secrets
(`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`; alias `droid`). Because the fork has its own
package id (`com.deutche042.droid`) and signing key, it installs beside upstream Droid and updates only from this
repository's releases.

</details>

## Privacy and safety

- **Your AI sees what Droid works on.** Your requests, pictures of its screen and whatever it opens go to the AI you
  picked. Droid itself only downloads what setup needs and checks this fork's GitHub releases for updates once a day.
- **It has real power on your phone.** With root it can read every app's data. A web page or a message could try to
  steer it, so give it jobs you'd trust it with.
- **Without root, USB debugging stays on,** and some banking apps refuse to run while it is.
- **Voice match is weaker than your fingerprint:** a recording of your voice can pass it.

## Build

Needs JDK 17 and the Android SDK (`ANDROID_HOME`, or `sdk.dir` in `local.properties`).

```sh
./gradlew assembleDebug
./gradlew testDebugUnitTest lintDebug
./gradlew -PdroidVersionName="0.12.0.1" -PdroidVersionCode=101 assembleRelease
```

Local builds use the fallback version in `app/build.gradle.kts` (`versionName "0.12.0"`, `versionCode 8`) unless
overridden with `-PdroidVersionName` / `-PdroidVersionCode`. A local signed release also needs `keystore.properties` at
the repository root (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`; never commit it).

On an emulator, the debug build plays a recorded agent, so you can work on the app without an AI account. How Droid works
inside, from its hidden screen to its voice models: [docs/how-it-works.md](docs/how-it-works.md).

## Automation

[`.github/workflows/build.yml`](.github/workflows/build.yml) (**Build & Release**) does all CI and releases:

- **Every pull request:** an unsigned, read-only `pr-check` job runs `testDebugUnitTest`, `lintDebug` and `assembleDebug`
  without any signing secrets.
- **Every push to `main`:** runs `testDebugUnitTest` and `lintDebug` first with no signing credentials present, then
  decodes the keystore and runs `assembulateRelease` (fix: `assembleRelease`) with
  `VNAME="<base>.<run number>"` and `VCODE=100+<run number>`, collects `droid-arm64.apk`, `droid-x86_64.apk` and
  `proot-source.tar.gz` (the exact proot and talloc sources), uploads them as the `droid-release-apk` artifact, and
  publishes GitHub Release `v<base>.<run number>` (e.g. `v0.12.0.42`) with all of them attached. The signing files are
  removed from the workspace before the proot packaging step.
- **Daily upstream sync and manual runs (`schedule` at 02:15 UTC, `workflow_dispatch`):** a `sync` job fetches
  `AlexanderDetkov/droid` `main` as `upstream`. If upstream has new commits it merges them; a clean merge is pushed to
  `main` and built and released in the same run. On conflicts it aborts the merge, and it also refuses to auto-merge
  upstream changes to build/packaging files that CI runs with the signing keystore present (`.github/workflows/`,
  Gradle files and wrapper, `app/src/main/cpp`, `app/src/main/jniLibs`, `tools/proot`); either way it opens (or reuses)
  an open issue titled **Upstream sync needs manual resolution** listing the files and upstream commit.
- **Stable signing:** the APKs are signed with `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`;
  if any secret is missing the workflow fails instead of publishing unsigned APKs. Every release uses the same key so
  updates install over each other.
- The old tag-triggered `release.yml` workflow is removed; `build.yml` alone builds and publishes releases.

Found a problem? [Open an issue](https://github.com/deutche042-ctrl/droid-android11/issues/new) and paste in Setup's
"Copy diagnostics".

## Credits and license

This fork is maintained by [deutche042-ctrl](https://github.com/deutche042-ctrl) and is based on
[Droid](https://github.com/AlexanderDetkov/droid) by AlexanderDetkov.

Droid is free software under the [GNU GPL 3.0](LICENSE): you can use, change and share it, and if you share a changed
version, you share its source under the same license. GPL-3.0 is preserved in this fork. It's an independent project,
not affiliated with Anthropic, OpenAI or earendil-works. It installs Claude Code, Codex, OpenCode or Pi from their
makers, and you sign in (or connect your own OpenAI-compatible provider) with your own account. Everything else it
uses, and their licenses, is listed in the app under Settings → About.
