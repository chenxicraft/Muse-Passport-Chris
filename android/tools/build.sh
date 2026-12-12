#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [ -z "${ANDROID_HOME:-}" ]; then
    for sdk in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
        if [ -d "$sdk" ]; then export ANDROID_HOME="$sdk"; break; fi
    done
fi
if [ -z "${PASSPORT_BUILD_PYTHON:-}" ] && command -v python3.13 >/dev/null; then
    export PASSPORT_BUILD_PYTHON="$(command -v python3.13)"
fi
if [ "$#" -eq 0 ]; then set -- :app:assembleDebug; fi
exec ./gradlew --no-daemon "$@"
