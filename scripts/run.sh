#!/usr/bin/env bash
# Build debug APK, install on the running emulator/phone, launch it.
set -e
. "$(dirname "$0")/env.sh"
cd "$PROJECT_DIR"
./gradlew -q :app:installDebug
# No force-stop: installing restarts the app anyway, and a force-stop switches its accessibility service off.
adb shell am start -n $APP_ID/.MainActivity >/dev/null
echo "launched $APP_ID"
