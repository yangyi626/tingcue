#!/bin/sh
# Install the pinned upstream service independently of the TingCue application.
set -eu
cd "$(dirname "$0")"
tag=v0.9.1
revision=71c32af9273482e0dad013d0e3bea2f4d719516c
if [ ! -d WeKnora ]; then
  git clone --branch "$tag" --depth 1 https://github.com/Tencent/WeKnora.git WeKnora
fi
test "$(git -C WeKnora rev-parse HEAD)" = "$revision" || { echo "Expected WeKnora $tag"; exit 1; }
if [ -x .runtime/tools/go/bin/go ]; then PATH="$PWD/.runtime/tools/go/bin:$PATH"; export PATH; fi
cd WeKnora
if [ "$(uname -sm)" = 'Darwin arm64' ]; then
  # Older go-m1cpu releases crash while probing some Apple Silicon chips.
  cp go.mod lite.mac.mod
  cp go.sum lite.mac.sum
  go mod edit -modfile=lite.mac.mod -require=github.com/shoenig/go-m1cpu@v0.2.4
  go mod download -modfile=lite.mac.mod github.com/shoenig/go-m1cpu@v0.2.4
  export GOFLAGS=-modfile=lite.mac.mod
fi
SKIP_FRONTEND=1 make build-lite
