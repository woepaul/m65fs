#!/bin/bash
# record.sh [OUT.cast] -- records the m65fs demo as an asciinema cast, live on a MEGA65.
#
# Opens a kitty window of its own (remote control on: allow_remote_control, listen_on), runs
# `asciinema rec` in it with a neutral prompt ("$ ") and an m65.cmd history of its own, and types
# the scenes below at human speed, waiting for each prompt (never a fixed time for the machine).
# Needs: kitty, asciinema 3, the m65 tools on PATH, a MEGA65 that answers (m65.listen), with an
# IEC drive as unit 8 that has a disk in (the C64 scene renumbers the internal drives away).
# The MEGA65 is reset at the start. Ctrl+C here stops typing; the window stays for a look.

set -euo pipefail
OUT=${1:-m65fs-demo.cast}
OUT=$(realpath -m "$OUT")
COLS=${DEMO_COLS:-100}
ROWS=${DEMO_ROWS:-30}
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

# ---------------------------------------------------------------- the window
cat > "$WORK/rc" <<'EOF'
PS1='$ '
unset PROMPT_COMMAND
clear
EOF
W=$(kitty @ launch --type=os-window --os-window-title "m65fs demo" --cwd "$HOME" \
    --env M65_CMD_HISTORY="$WORK/history" \
    asciinema rec --overwrite --quiet --idle-time-limit 2 --window-size "${COLS}x${ROWS}" \
      --capture-env TERM --title "m65fs: the MEGA65 from the shell" \
      --command "bash --rcfile $WORK/rc -i" "$OUT")
kitty @ resize-os-window --match "id:$W" --unit cells --width "$COLS" --height "$ROWS" || true

# ---------------------------------------------------------------- typing and waiting
screen_last() {                 # the last line with something on it
  kitty @ get-text --match "id:$W" --extent screen | sed 's/[[:space:]]*$//' | grep -v '^$' | tail -n 1
}
wait_for() {                    # wait_for REGEX [SECONDS]: until the last line matches
  local re=$1 until=$((SECONDS + ${2:-60}))
  until [[ "$(screen_last)" =~ $re ]]; do
    if ((SECONDS > until)); then
      echo "record.sh: waited in vain for /$re/; last line: $(screen_last)" >&2
      exit 1
    fi
    sleep 0.2
  done
}
key() {                         # key TEXT: as one keystroke (kitty send-text escapes: \t \r \x04)
  kitty @ send-text --match "id:$W" -- "$1"
}
type_slow() {                   # type_slow TEXT: one character at a time, as a person types
  local s=$1 i c
  for ((i = 0; i < ${#s}; i++)); do
    c=${s:i:1}
    [[ $c == '\' ]] && c='\\'
    key "$c"
    sleep "0.0$((RANDOM % 7 + 5))"
  done
}
pause() { sleep "${1:-1.5}"; }

SHELL_PROMPT='^\$$'
P65='^65>$'
P64='^64>$'
run() {                         # run PROMPT_RE COMMAND [SECONDS]: type it, Enter, wait for the prompt
  type_slow "$2"
  pause 0.4
  key $'\r'
  wait_for "$1" "${3:-60}"
  pause
}

# ---------------------------------------------------------------- the scenes
wait_for "$SHELL_PROMPT" 20
pause 3                                                   # (the shell settles: keys too early get lost)

# The machine
run "$SHELL_PROMPT" "m65.reset" 30
run "$SHELL_PROMPT" "m65.rom"
run "$SHELL_PROMPT" "m65.flash --list"

# m65.cmd: BASIC 65 from the shell
type_slow "m65.cmd"; key $'\r'; wait_for "$P65" 30; pause
run "$P65" 'print "hello from the shell!"'

# Tab: keywords; after a command only what its forms allow there; twice after a keyword: its help
tab() { pause 0.5; key $'\t'; pause "${1:-1.2}"; }
clr() { key $'\x15'; pause 0.6; }                        # Ctrl+U: the line away
type_slow "sc"; tab 0.5; tab 2.5; clr                     # SC: SCNCLR SCRATCH SCREEN
type_slow "set "; tab 0.5; tab 2.5                        # SET: DEF DISK FAST VERIFY
type_slow "f"; tab                                        # SET FAST
type_slow " "; tab                                        # SET FAST MOUSE (the only word there)
type_slow " o"; tab 0.5; tab 2.5; clr                     # ON OFF
type_slow "set disk 8 t"; tab 2; clr                      # SET DISK 8 TO
type_slow "sleep"; tab 0.5; tab 4; clr                    # SLEEP's help
type_slow "cursor"; tab 0.5; tab 5                        # CURSOR's help: the forms
type_slow " o"; tab 0.5; tab 2.5; clr                     # CURSOR O: ON OFF first

# A program: typed with highlighting, listed in colour, run with a question
run "$P65" "new"
run "$P65" '10 input "your name";n$'
run "$P65" '20 print "hello, ";n$;"!"'
run "$P65" '30 for i=1 to 5:print i;:next:print'
run "$P65" "list"
type_slow "run"; key $'\r'; wait_for '\?$' 30; pause 1
type_slow "mega65"; pause 0.4; key $'\r'; wait_for "$P65" 30; pause
key $'\x1b[A'; pause 0.6; key $'\x1b[A'; pause 0.6; key $'\r'; wait_for "$P65" 30; pause   # Up Up: list again

# The disk, the card, the screen
run "$P65" "dir" 60
run "$P65" ".ls m65:/"
run "$P65" ".petsciishot"

# C64 mode, and the IEC drive as unit 8
type_slow "go64"; key $'\r'; wait_for 'SURE\?$' 30; pause 0.8
type_slow "y"; key $'\r'; wait_for "$P64" 30; pause
run "$P64" ".iec --renumber 8 10" 90
run "$P64" ".iec --renumber 9 11" 90
run "$P64" 'load"$",8' 90
run "$P64" "list"

key $'\x04'; wait_for "$SHELL_PROMPT" 20; pause 2         # Ctrl+D: m65.cmd ends
type_slow "exit"; key $'\r'                               # the recording ends
sleep 2
echo "record.sh: $OUT"
