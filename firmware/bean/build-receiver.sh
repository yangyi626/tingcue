#!/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
# Build only. Launch the app separately to authorize Bluetooth and run a check.
set -eu
cd "$(dirname "$0")"
umask 077
app="$HOME/.cache/tingcue-xiao/ble-tools/TingCue Tone Check.app"
mkdir -p "$app/Contents/MacOS"
cp ToneCheck.plist "$app/Contents/Info.plist"
swiftc -O ToneCheck.swift -o "$app/Contents/MacOS/ToneCheck"
codesign -s - -f "$app"
