#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [[ -z "${JAVA_HOME:-}" ]]; then
    if command -v nix-build >/dev/null; then
        JAVA_HOME=$(nix-build '<nixpkgs>' -A jdk8 --no-out-link)
    else
        JAVA_HOME=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")
    fi
fi
export JAVA_HOME
exec python3 -B tools/build.py "$@"
