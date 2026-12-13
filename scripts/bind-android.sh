#!/usr/bin/env bash
set -euo pipefail

output="$1"
export ANDROID_HOME="$2"
export ANDROID_NDK_HOME="$3"
targets="$4"
tools_dir="$(mktemp -d)"
trap 'rm -rf "$tools_dir"' EXIT

mkdir -p "$output"
go build -o "$tools_dir/" golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind
export PATH="$tools_dir:$PATH"
gomobile bind -trimpath -target="$targets" -androidapi=24 -tags=with_gvisor \
    -javapkg=dev.tunnelfusion.core -ldflags='-s -w' -o "$tools_dir/core.aar" ./mobile

rm -rf "$output/jni" "$output/classes.jar"
unzip -q "$tools_dir/core.aar" 'jni/*' classes.jar -d "$output"
find "$output/jni" -type f -exec touch {} +
touch "$output/classes.jar"
