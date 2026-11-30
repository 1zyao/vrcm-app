#!/usr/bin/env bash
#
# Builds an unsigned, ad-hoc-signed device IPA on a macOS machine, in one command.
#
# This is the same sequence `.github/workflows/ios-build.yml` runs, minus the CI runner and the checkout
# steps: build the Rust core for the device, hand the archive to cinterop, let Xcode's "Compile Kotlin
# Framework" phase link the Kotlin/Native framework once, then package the Payload.
#
#   ./scripts/build-ios-ipa.sh --core ../vrcx-mobile-core
#
# The result is a SideStore / AltStore installable IPA: it is ad-hoc signed here and re-signed on the device.
# For running from Xcode instead, use `--prepare-only`: that builds the core archive and stops, which is the
# only thing Xcode cannot do by itself (the cinterop block activates when `composeApp/src/nativeInterop/
# cinterop/vrcx_core.a` exists).
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CORE_DIR=""
OUTPUT="$REPO_ROOT/artifacts/VRCM-unsigned.ipa"
CONFIGURATION="Release"
PREPARE_ONLY=0

usage() {
    cat <<'EOF'
Usage: build-ios-ipa.sh [options]

  --core <path>       Rust core checkout (the vrcx-mobile-core repository).
                      Defaults to $VRCM_CORE_DIR, then ./core next to this repo.
  --output <path>     IPA destination (default: artifacts/VRCM-unsigned.ipa)
  --configuration <c> Xcode configuration: Release (default) or Debug.
                      Debug links much faster and is fine for testing, at the cost of size and speed.
  --prepare-only      Only build the core and place it for cinterop, then stop.
  -h, --help          This text.

Requirements: macOS with Xcode, `rustup` with the aarch64-apple-ios target (added automatically), and a
JDK 17 on PATH or in JAVA_HOME.
EOF
}

die() { printf '\033[31merror:\033[0m %s\n' "$*" >&2; exit 1; }
step() { printf '\n\033[36m==> %s\033[0m\n' "$*"; }

while [ "$#" -gt 0 ]; do
    case "$1" in
        --core) CORE_DIR="${2:-}"; shift 2 ;;
        --output) OUTPUT="${2:-}"; shift 2 ;;
        --configuration) CONFIGURATION="${2:-}"; shift 2 ;;
        --prepare-only) PREPARE_ONLY=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) die "unknown argument: $1 (try --help)" ;;
    esac
done

[ "$(uname -s)" = "Darwin" ] || die "this builds iOS binaries and needs macOS"

if [ -z "$CORE_DIR" ]; then
    CORE_DIR="${VRCM_CORE_DIR:-$REPO_ROOT/core}"
fi
[ -d "$CORE_DIR" ] || die "core checkout not found: $CORE_DIR (pass --core <path>)"
CORE_DIR="$(cd "$CORE_DIR" && pwd)"

command -v cargo >/dev/null || die "cargo not found (install Rust via rustup)"
command -v xcodebuild >/dev/null || die "xcodebuild not found (install Xcode)"
if [ -z "${JAVA_HOME:-}" ] && ! command -v java >/dev/null; then
    die "no Java found: set JAVA_HOME to a JDK 17 (Xcode's run-script phase calls Gradle)"
fi

case "$CONFIGURATION" in
    Release) CARGO_PROFILE="release"; CARGO_FLAGS="--release" ;;
    Debug)   CARGO_PROFILE="debug";   CARGO_FLAGS="" ;;
    *) die "--configuration must be Release or Debug" ;;
esac

ARCHIVE_PATH="$(mktemp -d)/VRCM.xcarchive"

# The core bakes two versions in at compile time (`option_env!` in crates/mobile-host): the app version it reports
# to remote sync (`_sync_devices.app_version`) and its own core version, which 设置 → 关于 shows. Gradle stays the
# single source of truth for the app version; the core version comes from the core's own manifest. Without this the
# phone reports `mobile-core`'s crate version (0.1.0) everywhere.
APP_VERSION="$(sed -n 's/^app-version *= *"\(.*\)"/\1/p' "$REPO_ROOT/gradle/libs.versions.toml" | head -1)"
CORE_VERSION="$(sed -n 's/^version *= *"\(.*\)"/\1/p' "$CORE_DIR/src-tauri/Cargo.toml" | head -1)"
export VRCM_APP_VERSION="$APP_VERSION"
export VRCM_CORE_VERSION="$CORE_VERSION"

step "Rust core → aarch64-apple-ios ($CARGO_PROFILE)"
printf '    app version %s, core version %s\n' "${APP_VERSION:-<unknown>}" "${CORE_VERSION:-<unknown>}"
rustup target add aarch64-apple-ios >/dev/null 2>&1 || true
(
    cd "$CORE_DIR"
    cargo build $CARGO_FLAGS --target aarch64-apple-ios -p vrcx-0-mobile-core --lib
)
CORE_LIB="$CORE_DIR/target/aarch64-apple-ios/$CARGO_PROFILE/libvrcx_0_mobile_core.a"
[ -f "$CORE_LIB" ] || die "expected archive was not produced: $CORE_LIB"

# cinterop only registers itself when this file exists; it is also what makes the Kotlin side real instead of
# the stub. `staticLibraries` in vrcx_core.def names it as `vrcx_core.a`, so the name matters.
CINTEROP_DIR="$REPO_ROOT/composeApp/src/nativeInterop/cinterop"
cp "$CORE_LIB" "$CINTEROP_DIR/vrcx_core.a"
printf '    core archive: %s bytes\n' "$(stat -f%z "$CINTEROP_DIR/vrcx_core.a")"

if [ "$PREPARE_ONLY" -eq 1 ]; then
    step "Done — core is in place, open iosApp/iosApp.xcodeproj and run"
    exit 0
fi

step "xcodebuild archive ($CONFIGURATION, signing disabled)"
chmod +x "$REPO_ROOT/gradlew"
(
    cd "$REPO_ROOT"
    # The Kotlin/Native framework is linked by the target's run-script phase, which calls Gradle - so these reach
    # Gradle only through the environment. The HTTP timeouts are not cosmetic: a cold machine pulling the whole
    # Compose/Maven graph over a slow link fails the build with `SocketTimeoutException: Read timed out` (seen on
    # the Intel iMac), and the default timeouts are short.
    export GRADLE_OPTS="${GRADLE_OPTS:-} -Dorg.gradle.internal.http.socketTimeout=180000 -Dorg.gradle.internal.http.connectionTimeout=180000"
    xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp \
        -configuration "$CONFIGURATION" -sdk iphoneos -destination 'generic/platform=iOS' \
        -archivePath "$ARCHIVE_PATH" \
        CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO \
        VRCM_DISTRIBUTION_CHANNEL=GitHub archive
)

step "Package and ad-hoc sign"
bash "$REPO_ROOT/iosApp/package-ipa.sh" "$ARCHIVE_PATH" "$OUTPUT"

# Same assertion the CI runs: an IPA whose framework lacks the core installs fine and then shows an empty shell,
# which is far worse than a build that fails here.
step "Verify the core is inside the IPA"
APP="$(find "$ARCHIVE_PATH/Products/Applications" -maxdepth 1 -name '*.app' | head -n 1)"
[ -n "$APP" ] || die "no .app in the archive"
FRAMEWORK_BIN="$APP/Frameworks/ComposeApp.framework/ComposeApp"
[ -f "$FRAMEWORK_BIN" ] || die "ComposeApp.framework was not embedded"
if nm -gj "$FRAMEWORK_BIN" 2>/dev/null | grep -q vrcx_core_start \
    || strings -a "$FRAMEWORK_BIN" | grep -q vrcx_core_start; then
    printf '    vrcx_core_start present, framework: %s bytes\n' "$(stat -f%z "$FRAMEWORK_BIN")"
else
    die "vrcx_core_start is not in the framework — this IPA has no core"
fi
plutil -extract NSAppTransportSecurity.NSAllowsLocalNetworking raw "$APP/Info.plist" >/dev/null \
    || die "NSAllowsLocalNetworking missing: the app cannot reach its own loopback core"

step "IPA ready"
printf '    %s (%s)\n' "$OUTPUT" "$(du -h "$OUTPUT" | cut -f1)"
