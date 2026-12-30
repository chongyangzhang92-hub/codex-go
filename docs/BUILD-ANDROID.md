# Build the Android ARM64 release · 从源码构建 Android 正式版

[Download the Build 1122 source ZIP](https://github.com/chongyangzhang92-hub/codex-go/archive/refs/tags/android-source-1122.1.zip) · [中文说明](#中文说明) · [Source archives and licenses](../codex-mobile/upstream/README.md)

Use the source tag `android-source-1122.1` for the 1122 build kit. The original APK tag `v0.3.9-build.1122` predates these scripts. Extract the ZIP to a new directory. You can also use a checkout of the source tag. Neither method needs a GitHub account, Git LFS, local project configuration, a private server, or the publisher's signing credentials.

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

The first build needs internet access for normal development dependencies and runtime inputs. The helper tries [GitHub Releases](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.9-build.1122/Sol-Next-v0.3.9-build.1122-arm64.apk) and a [mirror](https://dl.solnext.app/v0.3.9/Sol-Next-v0.3.9-build.1122-arm64.apk). It caches the APK under `build/public-android/` and checks SHA-256 on every run. If necessary, set `CODEX_GO_INPUT_APK` to an absolute path to that same downloaded file. Expected digest for Build 1122 is `bc562fd5b29468e2fa89e42285e37e156a924169b641c823bf0c82f869519d3d`. A different APK is rejected. No runtime is installed on the host from the APK.

## Signing and updates

By default the builder creates a local PKCS12 key and a password file in `${XDG_DATA_HOME:-$HOME/.local/share}/codex-go/android-release/`. Protect and back up the directory privately. Use the same key for subsequent builds. To provide your own key, export `SOL_KEYSTORE` (absolute path outside the tree), `SOL_KEYSTORE_PASSWORD`, `SOL_KEY_ALIAS` and, if different, `SOL_KEY_PASSWORD`. Keep credentials out of source files and the packaged `gradle.properties`. Start with a clean ZIP and avoid signing overrides in your user Gradle configuration.

The signed public release uses package `ai.sol.next`. A local key produces a different signer and APK digest. Use a separate test device or emulator. Android will reject an in-place replacement of the official app with this build or an official OTA over a differently signed local build. Keep your existing data and installation safe. Online services still require an eligible account or provider configuration.

## 中文说明

下载本页顶部的源码 ZIP 并解压。原版 1122 发布标签没有这套构建脚本。准备 JDK 17、Node 24、npm、Rust、Android SDK 和上面列出的命令行工具，设置 `JAVA_HOME` 和 `ANDROID_HOME`，按上面的 `sdkmanager`、`rustup` 命令安装对应组件。在解压后的根目录运行以下命令。

```bash
bash scripts/build-public-android.sh --test
```

脚本自动校验源码、下载固定版本的公开运行时、编译、签名并检查完整的 ARM64 Release。省略 `--test` 可以跳过单元测试。产物位于 `app/build/outputs/apk/release/app-arm64-v8a-release.apk`。网络无法下载时，可将 `CODEX_GO_INPUT_APK` 指向上面指定的原版 APK。脚本会拒绝校验不符的文件。

仓库含 Android、Rust、移动端网页适配层以及 CLI、Web 桥接、CC Switch 和棋类引擎源码。默认构建复用经过校验的 CLI、终端工具、OCR 模型和另行授权的桌面渲染资源。原始桌面渲染器源码不在仓库中，首次构建需要联网。请保留 [NOTICE](../NOTICE) 与各第三方组件的许可文件。

首次运行会在上面列出的本机私有目录生成独立证书和密码，请妥善备份。切勿把凭据写入项目里的 `gradle.properties`，该文件会随源码打入 APK。自签版与官方版包名相同、签名不同，无法互相覆盖升级。请使用独立测试设备或模拟器，保留原机应用和数据。
