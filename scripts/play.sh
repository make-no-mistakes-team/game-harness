#!/bin/sh
set -eu
if [ "$(uname -s)" = Darwin ]; then
  exec bun src/agent/run.ts "$@"
fi
exec xvfb-run -a -s '-screen 0 1280x720x24 -nolisten tcp' bun src/agent/run.ts "$@"
