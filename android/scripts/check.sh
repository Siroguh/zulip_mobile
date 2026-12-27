#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew :app:assembleDebug test :app:lintDebug "$@"
java scripts/CheckRelease.java --check-legal app/build/outputs/apk/debug/app-debug.apk
