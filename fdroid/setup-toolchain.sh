#!/usr/bin/env bash
# Install pinned, public build tools. Does not sign or build the application.
set -euo pipefail
root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
sdk="${1:-${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}}"
ndk="${2:-${ANDROID_NDK_HOME:-}}"
[[ -n "$sdk" && -d "$sdk" ]] || { echo "Android SDK required" >&2; exit 1; }
sdkmanager="$sdk/cmdline-tools/latest/bin/sdkmanager"
if [[ ! -x "$sdkmanager" ]]; then sdkmanager="$(command -v sdkmanager)"; fi
# Do not accept SDK licenses on the user's behalf or downgrade the SDK.
"$sdkmanager" --sdk_root="$sdk" --install "platforms;android-37.2" "build-tools;37.0.0"
ndk_version="$(sed -n 's/.*ndkVersion = "\([^"]*\)".*/\1/p' "$root/app/build.gradle.kts")"
if [[ -z "$ndk" ]]; then
  "$sdkmanager" --sdk_root="$sdk" --install "ndk;$ndk_version"
  ndk="$sdk/ndk/$ndk_version"
fi
[[ -r "$ndk/source.properties" ]] || { echo "NDK $ndk_version required" >&2; exit 1; }
[[ "$(sed -n 's/^Pkg\.Revision[[:space:]]*=[[:space:]]*//p' "$ndk/source.properties" | tr -d '\r')" == "$ndk_version" ]] ||
  { echo "Wrong NDK revision (expected $ndk_version)" >&2; exit 1; }
export CARGO_HOME="${CARGO_HOME:-$HOME/.cargo}"
export PATH="$CARGO_HOME/bin:$PATH"
toolchain="$(sed -n 's/^channel[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "$root/rust/rust-toolchain.toml")"
cargo_ndk_version="$(tr -d '\r\n' < "$root/gradle/cargo-ndk.version")"
[[ "$toolchain" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ && "$cargo_ndk_version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
rustup toolchain install "$toolchain" --profile minimal \
  --component rustfmt --component clippy \
  --target aarch64-linux-android --target x86_64-linux-android
cargo "+$toolchain" install cargo-ndk --version "=$cargo_ndk_version" --locked
