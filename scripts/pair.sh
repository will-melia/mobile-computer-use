#!/usr/bin/env bash
# Pair this computer with the phone, once. Open Mobile Computer Use on the phone first; it shows the code to type here.
#   ./scripts/pair.sh                  find the phone on this Wi-Fi
#   ./scripts/pair.sh 192.168.1.20     use the address shown in the app
exec "$(dirname "$0")/mcp.sh" pair "$@"
