#!/bin/bash
set -eu
cd "$(dirname "$0")"
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
swiftc Sources/WeChatCheck/{ReadFrame,Chat,Timeline}.swift Tests/main.swift -o "$out/checks"
"$out/checks"
