#!/usr/bin/env bash
# The phone for Meta's Muse app: does one thing, prints the new screen and stops. See "Muse" in the README.
#   ./scripts/muse.sh setup                     what to paste into Muse, once
#   ./scripts/muse.sh help                      the tools, as Muse reads them
#   ./scripts/muse.sh open_app name=Calculator  use a tool
exec "$(dirname "$0")/mcp.sh" tool "$@"
