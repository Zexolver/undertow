#!/bin/sh
# Cross-compile undertowd for each Android ABI and drop it into jniLibs as
# libundertowd.so (an executable; packaged uncompressed so Android extracts it).
set -eu
cd "$(dirname "$0")/daemon"
: "${ANDROID_NDK_HOME:=$HOME/Android/ndk/28.2.13676358}"
export ANDROID_NDK_HOME
for pair in arm64-v8a:aarch64-linux-android x86_64:x86_64-linux-android armeabi-v7a:armv7-linux-androideabi; do
    abi=${pair%%:*}; triple=${pair#*:}
    cargo ndk -t "$abi" -P 29 build --release
    mkdir -p "../app/src/main/jniLibs/$abi"
    cp "target/$triple/release/undertowd" "../app/src/main/jniLibs/$abi/libundertowd.so"
done
