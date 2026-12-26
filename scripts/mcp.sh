#!/usr/bin/env bash
# Start the phone MCP server. Claude Code runs this itself; see "Claude Code MCP server" in the README.
#   mcp.sh status    is the phone paired and reachable?
DIR="$(cd "$(dirname "$0")" && pwd)"
# Without Apple's command line tools, /usr/bin/python3 only opens an install window.
if xcode-select -p >/dev/null 2>&1 && [ -x /usr/bin/python3 ]; then py=/usr/bin/python3; else py=python3; fi
# -I: ignore Python settings and modules of the project Claude Code happens to run in.
exec "$py" -I "$DIR/phone_bridge.py" "$@"
