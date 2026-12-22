#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

shellcheck "${repo_root}"/scripts/*.sh

# The lightweight contract alert watcher ships in both JNI and prebuilt builds.
if command -v cargo >/dev/null 2>&1; then
  cargo fmt --manifest-path "${repo_root}/watcher/Cargo.toml" --check
  cargo clippy \
    --manifest-path "${repo_root}/watcher/Cargo.toml" \
    --all-targets \
    --locked \
    -- -D warnings
  cargo test --manifest-path "${repo_root}/watcher/Cargo.toml" --locked
fi

# The prebuilt release does not build or ship the full core JNI adapter.
if [[ "${PREBUILT_NODE:-false}" != "true" ]]; then
  cargo fmt --manifest-path "${repo_root}/native/Cargo.toml" --check
  cargo clippy \
    --manifest-path "${repo_root}/native/Cargo.toml" \
    --all-targets \
    --locked \
    -- -D warnings
  cargo test --manifest-path "${repo_root}/native/Cargo.toml" --locked
fi

"${repo_root}/android/gradlew" \
  -p "${repo_root}/android" \
  --no-daemon \
  :app:testDebugUnitTest \
  :app:lintDebug
