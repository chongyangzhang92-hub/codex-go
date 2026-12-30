#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Build the public ARM64 client with the builder's own release certificate.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
root="$(pwd -P)"
fail() { printf 'Build stopped: %s\n' "$*" >&2; exit 1; }
case "${1:-}" in
    --help|-h) cat <<'HELP'
bash scripts/build-public-android.sh [--prepare-only | --test]
Requires JDK 17, Android SDK 36 + NDK 29, Node 22.12+ and Rust (see docs/BUILD-ANDROID.md).
First run downloads a pinned public runtime and creates an independent local signing key.
For an existing signing identity set SOL_KEYSTORE (absolute), SOL_KEYSTORE_PASSWORD,
SOL_KEY_ALIAS and optionally SOL_KEY_PASSWORD. CODEX_GO_INPUT_APK accepts a local
copy of the pinned official release. No install, upload or official signing is performed.
HELP
        exit 0 ;;
    --prepare-only|--test|"") ;;
    *) fail "See --help" ;;
esac
[[ $# -le 1 ]] || fail "See --help"
# A developer's private environment must not silently select a vault or old native build.
unset SOL_VAULT_FILE SOL_PUBLIC_DEEPSEEK_KEY SOL_PREBUILT_KERNEL_DIR SOL_CERT_SHA256
unset CODEX_WEB_MODULES UNZIP UNZIPOPT ZIPINFO ZIPINFOOPT ZIP ZIPOPT
for program in node npm bash gzip rustc cargo java keytool curl zip unzip tar bsdtar git; do
    command -v "$program" >/dev/null || fail "Missing $program (see docs/BUILD-ANDROID.md)"
done
node -e 'const [a,b]=process.versions.node.split(".").map(Number); if(a<22 || (a===22 && b<12)) process.exit(1)' || fail "Use Node 22.12+ or 24"
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[[ -n "$ANDROID_HOME" ]] || fail "Set ANDROID_HOME to the Android SDK"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
for component in platforms/android-36/android.jar ndk/29.0.13846066/source.properties \
    build-tools/34.0.0/source.properties build-tools/36.0.0/aapt build-tools/36.0.0/apksigner build-tools/36.0.0/dexdump; do
    [[ -f "$ANDROID_HOME/$component" ]] || fail "Missing SDK component $component"
done
for target in aarch64-linux-android x86_64-linux-android; do
    [[ -d "$(rustc --print target-libdir --target "$target")" ]] || fail "Run rustup target add $target"
done
# The ZIP includes the upstream source snapshots. Verify even on cache hits.
bash scripts/solnext-codex-source.sh --verify
export SOL_BOARD_UCI_ARCHIVE="$root/app/Fairy-Stockfish-4214d898896ce536a79c9d92494f7a5d22e99044.tgz"
node -e 'const b = require("node:fs").readFileSync(process.env.SOL_BOARD_UCI_ARCHIVE);
  if (require("node:crypto").createHash("sha256").update(b).digest("hex") !== "b915b6b58946387f603d6183374fbf48aad435a206015f00f1d9ea601adcd96b") process.exit(1)' || fail "Invalid board engine source"
if grep -Eiq '^[[:space:]]*sol(Keystore|KeyPassword|KeyAlias|VaultFile|PublicDeepSeekKey)' gradle.properties; then
    fail "Keep private signing and vault settings out of the packaged gradle.properties"
fi
cache="$root/build/public-android"
mkdir -p "$cache"
pin=bc562fd5b29468e2fa89e42285e37e156a924169b641c823bf0c82f869519d3d
name=Sol-Next-v0.3.9-build.1122-arm64.apk
input="${CODEX_GO_INPUT_APK:-$cache/$name}"
check_input() {
    local sum
    if command -v sha256sum >/dev/null; then sum="$(sha256sum <"$1")"
    else sum="$(shasum -a 256 <"$1")"; fi
    [[ "${sum%% *}" == "$pin" ]]
}
if [[ -n "${CODEX_GO_INPUT_APK:-}" ]]; then
    [[ -f "$input" ]] && check_input "$input" || fail "Expected the unmodified official $name"
elif [[ ! -f "$input" ]] || ! check_input "$input"; then
    part="$(mktemp "$cache/download.XXXXXXXX")"
    trap 'rm -f -- "$part"' EXIT
    for url in "https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.9-build.1122/$name" \
               "https://dl.solnext.app/v0.3.9/$name"; do
        if curl -qfsSL --proto '=https' --proto-redir '=https' --max-filesize 599403280 \
            --connect-timeout 20 --max-time 1200 --retry 2 -o "$part" "$url" && check_input "$part"; then
            mv -f -- "$part" "$input"
            break
        fi
    done
    [[ -f "$input" ]] && check_input "$input" || fail "No verified public runtime. See CODEX_GO_INPUT_APK in --help"
    trap - EXIT
fi
# Stage in a unique directory so stale runtime files cannot enter the new APK.
stage="$(mktemp -d "$cache/stage.XXXXXXXX")"
trap 'rm -rf -- "$stage"' EXIT
export CODEX_IMPORT_DIR="$stage"
(
    unset SOL_KEYSTORE SOL_KEYSTORE_PASSWORD SOL_KEY_ALIAS SOL_KEY_PASSWORD
    npm ci --prefix codex-mobile/codex-web --ignore-scripts --include=dev --include=optional --no-audit --no-fund
    bash scripts/codex-mobile-from-apk.sh "$input" --rebuild-web --prepare-only
)
bundle="$stage/$(cat "$stage/active")"
if [[ "${1:-}" == --prepare-only ]]; then
    echo "Inputs verified and Web rebuilt. No keys created; temporary files will be removed."
    exit 0
fi
if [[ -z "${SOL_KEYSTORE:-}" ]]; then
    [[ -z "${SOL_KEYSTORE_PASSWORD:-}${SOL_KEY_ALIAS:-}${SOL_KEY_PASSWORD:-}" ]] || fail "Incomplete signing environment"
    keydir="${XDG_DATA_HOME:-$HOME/.local/share}/codex-go/android-release"
    [[ "$keydir" = /* ]] || fail "Use an absolute XDG_DATA_HOME"
    mkdir -p "$(dirname "$keydir")"
    keydir="$(cd "$(dirname "$keydir")" && pwd -P)/android-release"
    [[ "$keydir" != "$root/"* && ! -L "$keydir" ]] || fail "Keep signing keys outside the source tree"
    if mkdir -m 700 "$keydir" 2>/dev/null; then
        SOL_KEYSTORE_PASSWORD="$(node -p 'require("node:crypto").randomBytes(32).toString("hex")')"
        export SOL_KEYSTORE_PASSWORD
        keytool -genkeypair -noprompt -storetype PKCS12 -alias codexgo \
          -keystore "$keydir/release.p12" -storepass:env SOL_KEYSTORE_PASSWORD \
          -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Codex Go Independent Build"
        printf '%s\n' "$SOL_KEYSTORE_PASSWORD" > "$keydir/password"
    fi
    [[ -f "$keydir/release.p12" && -s "$keydir/password" ]] || fail "Incomplete signing directory $keydir. Restore your key before rebuilding"
    export SOL_KEYSTORE="$keydir/release.p12" SOL_KEY_ALIAS=codexgo
    SOL_KEYSTORE_PASSWORD="$(cat "$keydir/password")"
    export SOL_KEYSTORE_PASSWORD
    echo "Local signing directory: $keydir (back up privately)"
else
    [[ "$SOL_KEYSTORE" = /* && -f "$SOL_KEYSTORE" && -n "${SOL_KEYSTORE_PASSWORD:-}" && -n "${SOL_KEY_ALIAS:-}" ]] \
        || fail "Set a complete signing identity (see --help)"
fi
[[ -n "$SOL_KEYSTORE_PASSWORD" ]] || fail "Empty keystore password"
node -e 'const fs = require("node:fs"); if (fs.realpathSync(process.env.SOL_KEYSTORE).startsWith(process.cwd() + "/")) process.exit(1)' || fail "Move your keystore outside the source tree"
# Confirm the selected certificate and check the signed output against it.
keytool -exportcert -alias "$SOL_KEY_ALIAS" -keystore "$SOL_KEYSTORE" \
    -storepass:env SOL_KEYSTORE_PASSWORD -file "$stage/cert.der"
tasks=(:app:assembleRelease)
if [[ "${1:-}" == --test ]]; then tasks+=(:sol-core:test :app:testReleaseUnitTest); fi
bash gradlew --no-daemon --no-build-cache --max-workers="${CODEX_GO_WORKERS:-3}" \
    "-Dorg.gradle.jvmargs=-Xmx8192m -Dfile.encoding=UTF-8 -XX:ActiveProcessorCount=6 -XX:ReservedCodeCacheSize=512m" \
    -Pkotlin.compiler.execution.strategy=in-process \
    -PsolPublicEdition=true -PsolArm64Only=true -PsolLab=false -PsolAurora=false -PsolLite=false \
    -PsolMobileReleaseChannel=public -PsolUpdateRepo=chongyangzhang92-hub/codex-go \
    -PsolCertSha256= -PsolVaultFile= -PsolPrebuiltKernelDir= -PsolSkipSelfSourceArchive=false \
    "-PsolAgentRtDir=$bundle/rt" "-PsolTermuxDir=$bundle/termux" "-PsolOcrDir=$bundle/ocr" \
    "-PsolCodexWebAssets=$bundle/assets" "${tasks[@]}"
unset SOL_KEYSTORE_PASSWORD SOL_KEY_PASSWORD
node scripts/check-public-android.mjs "$ANDROID_HOME/build-tools/36.0.0" "$stage/cert.der" \
    app/build/outputs/apk/release/app-arm64-v8a-release.apk "$input"
