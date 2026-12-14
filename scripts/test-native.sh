#!/usr/bin/env bash
# Runs the unit tests of the vendored scene renderer (apolline-scene) on the host.
# Needs only a host Rust toolchain: no NDK, no Android target, no GPU.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export PATH="$HOME/.cargo/bin:$PATH"
cd "$ROOT/native/scene"
# --lib: the crate's tests live in its modules; this skips doc tests and GL examples.
cargo test -p apolline-scene --lib "$@"
