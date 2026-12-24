#!/usr/bin/env bash
set -euo pipefail

# Runs the DevOps TUI showcase (hexacloud.application.Main). The production
# headless entry point is hexacloud.cli.EdgeMain / the -edge.jar artifact.
cd "$(dirname "$0")/.."

if [ -n "${GATEBRIDGE_TUI_TOKEN:-}" ]; then
  export GATEBRIDGE_TUI_TOKEN
fi

mvn -q -DskipTests compile exec:java -Dexec.mainClass="hexacloud.application.Main"
