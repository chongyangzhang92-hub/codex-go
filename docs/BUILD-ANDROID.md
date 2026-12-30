# Build the Android ARM64 release · 从源码构建 Android 正式版

[Download the Build 1122 source ZIP](https://github.com/chongyangzhang92-hub/codex-go/archive/refs/tags/android-source-1122.2.zip) · [中文说明](#中文说明) · [Source archives and licenses](../codex-mobile/upstream/README.md)

Use the source tag `android-source-1122.2` for the 1122 build kit. The original APK tag `v0.3.9-build.1122` predates these scripts. Extract the ZIP to a new directory. You can also use a checkout of the source tag. Neither method needs a GitHub account, Git LFS, local project configuration, a private server, or the publisher's signing credentials.

## Requirements

- A macOS or Linux x86-64 Android NDK host with a native development toolchain. The release build was exercised on Apple silicon. Allow room for the Android SDK, Gradle and Cargo caches, a 599 MB input APK and multiple GB of intermediate files. Gradle can use up to 8 GiB of heap.
- JDK 17 on PATH with `JAVA_HOME` set, Node.js 22.12+ (tested with Node 24), npm, Rust with Cargo and rustup, Bash, Git, curl, gzip, tar, Info-ZIP zip/unzip, bsdtar and either sha256sum or shasum. On Debian/Ubuntu, bsdtar is in `libarchive-tools`.
- Android command-line tools with `sdkmanager` on PATH. Set `ANDROID_HOME` to the installed SDK. Use the SDK manager to review the required SDK licenses. Gradle uses Build Tools 34 and the output checks use 36.

```bash
sdkmanager --sdk_root="$ANDROID_HOME" "platforms;android-36" "build-tools;34.0.0" "build-tools;36.0.0" "ndk;29.0.13846066"
rustup target add aarch64-linux-android x86_64-linux-android
```

The Rust builder prepares both targets even though the release APK contains only ARM64. Use the Gradle wrapper in the ZIP. Run the following command from its root.

```bash
bash scripts/build-public-android.sh
```

The script signs and verifies `app/build/outputs/apk/release/app-arm64-v8a-release.apk`. Check the final APK digest and signer printed after verification. Use `--test` to include the Android release and core unit tests or `--prepare-only` to validate inputs and rebuild the web layer without signing an APK. The helper does not install or publish anything.

## What goes into the APK

| Component | Source or input |
| --- | --- |
| Android app, core, Rust kernel, Termux launcher and mobile web adapters | Built locally from this tree. The APK embeds an app source bundle. |
| Fairy-Stockfish | The NDK compiles the unmodified [GPL source archive](../app/Fairy-Stockfish-4214d898896ce536a79c9d92494f7a5d22e99044.tgz) into a separate process. The APK includes this archive, build script and license. |
| Codex CLI, original web bridge and CC Switch | [Upstream source snapshots](../codex-mobile/upstream/) are regular Git files. Run `bash scripts/solnext-codex-source.sh --verify` offline. For a separate CLI build on an ARM64 Linux host see `bash scripts/solnext-codex-source.sh --help`. The standard APK build uses the verified prebuilt CLI. |
| Desktop renderer, packaged dependencies, command-line tools and OCR models | The [importer](../codex-mobile/apk-input.mjs) reads these from a verified public release. The renderer requires separately licensed compiled assets. These inputs retain their respective licenses. The original Android DEX, signing key and Rust kernel are not imported. |

## Offline builds and independent inputs

**Default build.** The helper downloads the original public APK on the first run. It tries [GitHub Releases](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.9-build.1122/Sol-Next-v0.3.9-build.1122-arm64.apk) and a [mirror](https://dl.solnext.app/v0.3.9/Sol-Next-v0.3.9-build.1122-arm64.apk). For a local copy, set `CODEX_GO_INPUT_APK` to its absolute path. An explicit file takes priority over the cache. The expected APK SHA-256 is `bc562fd5b29468e2fa89e42285e37e156a924169b641c823bf0c82f869519d3d`. A different file stops the build.

The helper extracts 100 [pinned CLI, OCR and terminal files](../scripts/android-1122-inputs.json) and the desktop resource archive. It stores them by hash in `${XDG_CACHE_HOME:-$HOME/.cache}/codex-go/android-1122`. Keep this private cache outside the source tree. Each build verifies its working copies. A damaged or missing cache can be rebuilt online. Extra files are ignored. The helper discards the downloaded APK and leaves any supplied local file untouched.

**Repeat a build without internet.** Complete an online build with `--test` to populate the Gradle, Cargo, npm and runtime caches. Keep the same toolchain and caches when extracting another ZIP. Unset any explicit input APK and run the command below. A missing dependency stops the offline build. `--prepare-only` by itself does not populate Gradle or Cargo dependencies.

```bash
unset CODEX_GO_INPUT_APK
bash scripts/build-public-android.sh --offline --test
```

**Build without an earlier Android APK or its runtime cache.** Use `--components` with your own compatible, licensed inputs. This path rebuilds the mobile renderer from the desktop application archives. It never falls back to downloading an APK. Use the default build if you do not have the exact desktop resources, plugin snapshots and tools.

```bash
bash scripts/fetch_android_components.sh "$HOME/codex-go-inputs" --arm64-only
export SOL_AGENT_RT_DIR="$HOME/codex-go-inputs/runtime"
export SOL_OCR_DIR="$HOME/codex-go-inputs/ocr"
export SOL_TERMUX_DIR="$HOME/.cache/sol-termux"
export CODEX_DESKTOP_ASAR="/Applications/ChatGPT.app/Contents/Resources/app.asar"
export CODEX_DESKTOP_WEBVIEW_ASAR="/Applications/ChatGPT.app/Contents/Resources/webview.asar"
export CODEX_4096_SKILLS="/absolute/path/to/runtime/skills"
export CODEX_4096_PLUGINS="/absolute/path/to/runtime/openai-plugins"
bash scripts/build-public-android.sh --components --test
```

- The download helper verifies the npm distribution of Codex CLI and the two PaddlePaddle models plus the RapidOCR dictionary. Set the paths above to your actual directories. The helper does not download the other inputs.
- The terminal directory must contain the 95 matching files under `jni/arm64-v8a/` and `assets/termux/python312_stdlib.tar` or its gzip version. The [manifest](../scripts/android-1122-inputs.json) pins the uncompressed tar. Rolling package repositories can change. The old Termux fetcher cannot guarantee this snapshot.
- Use the [49173 desktop pair](../codex-mobile/desktop-builds.mjs), the original [39 skills](../codex-mobile/skills.mjs) and the [plugin snapshot](../codex-mobile/marketplace.mjs). The renderer source and rights to redistribute these resources are not included. Keep these resources out of the repository.
- Both modes build the same Android release target. `--components --offline --test` combines independent local inputs with preinstalled development dependencies. The APK checker requires the 226 release assets and native libraries and verifies the SHA-256 of all 100 pinned runtime files. No official signing credentials are needed.

## Signing and updates

By default the builder creates a local PKCS12 key and a password file in `${XDG_DATA_HOME:-$HOME/.local/share}/codex-go/android-release/`. Protect and back up the directory privately. Use the same key for subsequent builds. To provide your own key, export `SOL_KEYSTORE` (absolute path outside the tree), `SOL_KEYSTORE_PASSWORD`, `SOL_KEY_ALIAS` and, if different, `SOL_KEY_PASSWORD`. Keep credentials out of source files and the packaged `gradle.properties`. Start with a clean ZIP and avoid signing overrides in your user Gradle configuration.

The signed public release uses package `ai.sol.next`. A local key produces a different signer and APK digest. Use a separate test device or emulator. Android will reject an in-place replacement of the official app with this build or an official OTA over a differently signed local build. Keep your existing data and installation safe. Online services still require an eligible account or provider configuration.

## 中文说明

下载本页顶部的源码 ZIP 并解压。原版 1122 发布标签没有这套构建脚本。准备 JDK 17、Node 24、npm、Rust、Android SDK 和上面列出的命令行工具，设置 `JAVA_HOME` 和 `ANDROID_HOME`，按上面的 `sdkmanager`、`rustup` 命令安装对应组件。在解压后的根目录运行以下命令。

```bash
bash scripts/build-public-android.sh --test
```

脚本自动校验源码、下载固定版本的公开运行时、编译、签名并检查完整的 ARM64 Release。省略 `--test` 可以跳过单元测试。产物位于 `app/build/outputs/apk/release/app-arm64-v8a-release.apk`。网络无法下载时，可将 `CODEX_GO_INPUT_APK` 指向上面指定的原版 APK。脚本会拒绝校验不符的文件。

**重复构建**　第一次在线运行 `--test` 后，保留 Gradle、Cargo、npm 和本机组件缓存。将源码解压到新目录，执行以下命令即可断网重编。离线缺少依赖时会停止。仅运行 `--prepare-only` 无法准备全部编译依赖。

```bash
unset CODEX_GO_INPUT_APK
bash scripts/build-public-android.sh --offline --test
```

**独立组件构建**　如果已持有匹配且获授权的桌面资源、技能、插件和终端工具，可按[上方示例](#offline-builds-and-independent-inputs)设置绝对路径，加 `--components` 构建。该模式无需任何旧版 APK 或其组件缓存。公开下载脚本可获取 CLI 和三份 OCR 文件。其余材料须自行持有，终端仓库的最新版本可能不匹配。默认方式无需手动收集这些文件。

仓库含 Android、Rust、移动端网页适配层以及 CLI、Web 桥接、CC Switch 和棋类引擎源码。默认构建复用经过校验的 CLI、终端工具、OCR 模型和另行授权的桌面渲染资源。原始桌面渲染器源码不在仓库中，首次构建需要联网。请保留 [NOTICE](../NOTICE) 与各第三方组件的许可文件。

首次运行会在上面列出的本机私有目录生成独立证书和密码，请妥善备份。切勿把凭据写入项目里的 `gradle.properties`，该文件会随源码打入 APK。自签版与官方版包名相同、签名不同，无法互相覆盖升级。请使用独立测试设备或模拟器，保留原机应用和数据。
