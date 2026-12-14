#!/usr/bin/env bash
# Builds libwe_scene.so (Rust, apolline-scene) for the ABIs the app ships into app/src/main/jniLibs.
#
# Needs: rustup (or the Android Rust targets installed), cargo-ndk, and an Android NDK.
# Works on Linux, macOS and Windows (Git Bash / MSYS2).
#
# Environment (all optional):
#   ANDROID_NDK_HOME  NDK folder. Otherwise found under the SDK (ANDROID_HOME, ANDROID_SDK_ROOT,
#                     sdk.dir in local.properties, or the default SDK folder for this OS).
#   NDK_VERSION       NDK version to pick from <sdk>/ndk (default below; falls back to the newest).
#   LIBCLANG_PATH     Folder containing libclang (.so/.dylib/.dll), used by bindgen for rquickjs.
#                     Usually found automatically on Linux/macOS; on Windows `pip install libclang`.
#   ANDROID_PLATFORM  API level to build against (default 29, the app's minSdk).
set -euo pipefail

NDK_VERSION="${NDK_VERSION:-27.2.12479018}"
ANDROID_PLATFORM="${ANDROID_PLATFORM:-29}"
ABIS=(arm64-v8a x86_64)
RUST_TARGETS=(aarch64-linux-android x86_64-linux-android)

die() { echo "build-native: $*" >&2; exit 1; }

case "$(uname -s)" in
    Linux*)               HOST_OS=linux;   HOST_TAG=linux-x86_64 ;;
    Darwin*)              HOST_OS=macos;   HOST_TAG=darwin-x86_64 ;;  # NDK uses this tag on Apple silicon too
    MINGW*|MSYS*|CYGWIN*) HOST_OS=windows; HOST_TAG=windows-x86_64 ;;
    *) die "unsupported host OS: $(uname -s)" ;;
esac

# On Windows, hand native tools (cargo, clang) C:/... paths instead of /c/... ones.
native_path() {
    if [ "$HOST_OS" = windows ] && command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s\n' "$1"; fi
}
# ...and turn a C:\... path from the environment or local.properties into one bash can test.
bash_path() {
    if [ "$HOST_OS" = windows ] && command -v cygpath >/dev/null 2>&1; then cygpath -u "$1"; else printf '%s\n' "$1"; fi
}

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
[ -d "$HOME/.cargo/bin" ] && export PATH="$HOME/.cargo/bin:$PATH"

# --- Android NDK -----------------------------------------------------------------------------
find_sdk() {
    local c
    for c in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
        [ -n "$c" ] && [ -d "$(bash_path "$c")" ] && { bash_path "$c"; return; }
    done
    if [ -f "$ROOT/local.properties" ]; then
        # sdk.dir=C\:\\Android\\Sdk  ->  C:\Android\Sdk
        c="$(sed -n 's/^sdk\.dir=//p' "$ROOT/local.properties" | tail -n1 | sed -e 's/\\:/:/g' -e 's/\\\\/\\/g' | tr -d '\r')"
        [ -n "$c" ] && [ -d "$(bash_path "$c")" ] && { bash_path "$c"; return; }
    fi
    case "$HOST_OS" in
        linux)   c="$HOME/Android/Sdk" ;;
        macos)   c="$HOME/Library/Android/sdk" ;;
        windows) c="$(bash_path "${LOCALAPPDATA:-$HOME/AppData/Local}")/Android/Sdk" ;;
    esac
    [ -d "$c" ] && printf '%s\n' "$c"
}

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -n "$NDK" ]; then
    NDK="$(bash_path "$NDK")"
else
    SDK="$(find_sdk || true)"
    [ -n "$SDK" ] || die "Android SDK not found; set ANDROID_HOME or ANDROID_NDK_HOME"
    if [ -d "$SDK/ndk/$NDK_VERSION" ]; then
        NDK="$SDK/ndk/$NDK_VERSION"
    else
        NDK="$(ls -d "$SDK"/ndk/*/ 2>/dev/null | sort -V | tail -n1 || true)"
        NDK="${NDK%/}"
        [ -n "$NDK" ] || die "no NDK in $SDK/ndk; install one with: sdkmanager \"ndk;$NDK_VERSION\""
        echo "build-native: NDK $NDK_VERSION not found, using $(basename "$NDK")" >&2
    fi
fi
[ -d "$NDK/toolchains/llvm/prebuilt" ] || die "not an NDK folder: $NDK"
LLVM="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
[ -d "$LLVM" ] || LLVM="$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/ | head -n1)"
LLVM="${LLVM%/}"
ANDROID_NDK_HOME="$(native_path "$NDK")"
export ANDROID_NDK_HOME

# bindgen (rquickjs-sys) needs the compiler builtin headers such as stdbool.h; use the NDK clang's.
if [ -z "${CPATH:-}" ]; then
    CLANG_INCLUDE="$(ls -d "$LLVM"/lib/clang/*/include "$LLVM"/lib64/clang/*/include 2>/dev/null | sort -V | tail -n1 || true)"
    if [ -n "$CLANG_INCLUDE" ]; then CPATH="$(native_path "$CLANG_INCLUDE")"; export CPATH; fi
fi

# bindgen needs libclang. Linux and macOS usually have it where clang-sys looks; Windows does not.
if [ -z "${LIBCLANG_PATH:-}" ] && [ "$HOST_OS" = windows ]; then
    die "set LIBCLANG_PATH to a folder with libclang.dll (e.g. pip install libclang)"
fi

# --- Rust toolchain --------------------------------------------------------------------------
command -v cargo >/dev/null || die "cargo not found; install Rust from https://rustup.rs"
cargo ndk --version >/dev/null 2>&1 || die "cargo-ndk not found; install it with: cargo install cargo-ndk"
if command -v rustup >/dev/null 2>&1; then
    installed="$(rustup target list --installed)"
    for t in "${RUST_TARGETS[@]}"; do
        grep -qx "$t" <<<"$installed" || rustup target add "$t"
    done
fi

# --- Build -----------------------------------------------------------------------------------
OUT="$ROOT/app/src/main/jniLibs"
abi_args=()
for a in "${ABIS[@]}"; do abi_args+=(-t "$a"); done

echo "build-native: NDK $ANDROID_NDK_HOME, API $ANDROID_PLATFORM, ABIs ${ABIS[*]}" >&2
cd "$ROOT/native/scene"
cargo ndk --platform "$ANDROID_PLATFORM" "${abi_args[@]}" -o "$(native_path "$OUT")" build --release

for a in "${ABIS[@]}"; do
    [ -f "$OUT/$a/libwe_scene.so" ] || die "missing $OUT/$a/libwe_scene.so after build"
done
ls -l "$OUT"/*/libwe_scene.so
