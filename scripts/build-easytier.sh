#!/bin/sh
# SPDX-FileCopyrightText: 2026 ybblab
# SPDX-License-Identifier: Apache-2.0
#
# Builds the userspace EasyTier helper (easytier-helper) for Android ABIs (arm64-v8a, x86_64)
# and optionally for the host desktop OS (`desktop`).
# Usage:
#   scripts/build-easytier.sh            # builds Android arm64-v8a + x86_64 + current desktop binary
#   scripts/build-easytier.sh android    # builds Android arm64-v8a + x86_64 only
#   scripts/build-easytier.sh desktop    # builds current desktop binary only
set -eu

here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/.." && pwd)
mode=${1:-all}
if [ -z "${PROTOC:-}" ] && [ -x "$HOME/.local/protoc/bin/protoc" ]; then
  export PROTOC="$HOME/.local/protoc/bin/protoc"
fi

find_ndk() {
  if [ -n "${ANDROID_NDK_HOME:-}" ] && [ -d "$ANDROID_NDK_HOME" ]; then
    printf '%s' "$ANDROID_NDK_HOME"
    return
  fi
  sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}
  if [ ! -d "$sdk" ] && [ -d "$HOME/Library/Android/sdk" ]; then
    sdk="$HOME/Library/Android/sdk"
  fi
  if [ -d "$sdk/ndk/28.2.13676358" ]; then
    printf '%s' "$sdk/ndk/28.2.13676358"
    return
  fi
  if [ -d "$sdk/ndk" ]; then
    latest=$(ls -1 "$sdk/ndk" | sort -V | tail -n 1 || true)
    if [ -n "$latest" ] && [ -d "$sdk/ndk/$latest" ]; then
      printf '%s' "$sdk/ndk/$latest"
      return
    fi
  fi
  echo "Android NDK not found; set ANDROID_NDK_HOME or ANDROID_HOME" >&2
  exit 2
}

build_android() {
  ndk=$(find_ndk)
  case "$(uname -s)" in
    Darwin)
      if [ -d "$ndk/toolchains/llvm/prebuilt/darwin-arm64" ]; then
        host=darwin-arm64
      else
        host=darwin-x86_64
      fi
      ;;
    Linux) host=linux-x86_64 ;;
    *) echo "unsupported build host: $(uname -s)" >&2; exit 2 ;;
  esac
  bin="$ndk/toolchains/llvm/prebuilt/$host/bin"

  build_abi() { # abi target cc_prefix
    abi=$1
    target=$2
    cc_prefix=$3
    target_env=$(printf '%s' "$target" | tr '[:lower:]-' '[:upper:]_')
    target_lower=$(printf '%s' "$target" | tr '-' '_')
    cc="$bin/${cc_prefix}-clang"
    cxx="$bin/${cc_prefix}-clang++"
    ar="$bin/llvm-ar"
    ranlib="$bin/llvm-ranlib"
    sysroot="$ndk/toolchains/llvm/prebuilt/$host/sysroot"
    bindgen_args="--sysroot=$sysroot"

    env \
      "CC_${target_lower}=$cc" \
      "CXX_${target_lower}=$cxx" \
      "AR_${target_lower}=$ar" \
      "RANLIB_${target_lower}=$ranlib" \
      "BINDGEN_EXTRA_CLANG_ARGS_${target_lower}=$bindgen_args" \
      "CARGO_TARGET_${target_env}_LINKER=$cc" \
      cargo build --manifest-path "$root/easytier-helper/Cargo.toml" --release --target "$target"

    out_bin="$root/easytier-helper/target/$target/release/easytier-helper"
    for dest in \
      "$root/host/android/app/src/main/jniLibs/$abi" \
      "$root/controller/android/app/src/main/jniLibs/$abi"
    do
      mkdir -p "$dest"
      rm -f "$dest/libeasytier.so"
      cp "$out_bin" "$dest/libeasytier.so"
      chmod 0755 "$dest/libeasytier.so"
    done
    echo "built EasyTier helper for $abi ($target)"
  }

  build_abi arm64-v8a aarch64-linux-android aarch64-linux-android26
  build_abi x86_64 x86_64-linux-android x86_64-linux-android26
}

build_desktop() {
  cargo build --manifest-path "$root/easytier-helper/Cargo.toml" --release
  case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) ext=".exe" ;;
    *) ext="" ;;
  esac
  mkdir -p "$root/build/easytier"
  rm -f "$root/build/easytier/ddremote-easytier${ext}"
  cp "$root/easytier-helper/target/release/easytier-helper${ext}" "$root/build/easytier/ddremote-easytier${ext}"
  chmod 0755 "$root/build/easytier/ddremote-easytier${ext}"
  echo "built desktop EasyTier helper: $root/build/easytier/ddremote-easytier${ext}"
}

case "$mode" in
  android) build_android ;;
  desktop) build_desktop ;;
  all)
    build_desktop
    build_android
    ;;
  *)
    echo "usage: $0 [all|android|desktop]" >&2
    exit 2
    ;;
esac
