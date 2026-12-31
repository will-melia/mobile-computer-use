#!/usr/bin/env bash
# Put the OpenRouter key for talking to the phone into the app, over adb, instead of pasting it there.
# It is read from ~/.config/mobile-computer-use/openrouter-key (outside the repo, chmod 600).
set -e
. "$(dirname "$0")/env.sh"
KEY_FILE="${OPENROUTER_KEY_FILE:-$HOME/.config/mobile-computer-use/openrouter-key}"
[ -s "$KEY_FILE" ] || { echo "no key at $KEY_FILE" >&2; exit 1; }
# Through stdin, so that the key is in no process list.
adb shell "run-as $APP_ID sh -c 'mkdir -p files && umask 077 && cat > files/openrouter-key'" < "$KEY_FILE"
echo "key saved in the app"
