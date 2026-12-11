#!/usr/bin/env bash
# kitty-type.sh WINDOW TEXT [WAIT] [LINES]: types TEXT (with python escapes: \r RETURN, \x03
# Ctrl+C, \x04 Ctrl+D, \x7f Backspace) into kitty window WINDOW, waits WAIT seconds (default 2)
# and prints the window's last LINES lines (default 12). For the interactive tests in
# docs/hardware-test-plan.md: open the window with
#   kitty @ launch --type=tab --tab-title="m65.cmd test"
# (it prints the window id) and run m65.cmd in it.
set -euo pipefail
w=$1 text=$2
kitty @ send-text --match "id:$w" -- "$text"
sleep "${3:-2}"
kitty @ get-text --match "id:$w" | sed 's/[[:space:]]*$//' | grep -v '^$' | tail -n "${4:-12}"
