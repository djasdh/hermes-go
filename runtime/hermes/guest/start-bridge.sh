#!/usr/bin/env bash
# Manual guest-side launcher for a packaged Hermes runtime.
# Kotlin normally execs node + bridge.cjs directly through PRoot; this script is
# for inspecting a built rootfs by hand.
set -euo pipefail

export HOME=/root
export HERMES_HOME=/root/.hermes
export PATH=/opt/hermes-go/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
export TMPDIR=/tmp
export LANG=C.UTF-8
export TERM=xterm-256color
export HERMES_BIN=/opt/hermes-go/bin/hermes

mkdir -p "$HERMES_HOME" /root/workspace
cd /root/workspace
exec /opt/hermes-go/bin/node /opt/hermes-go/bridge/bridge.cjs
