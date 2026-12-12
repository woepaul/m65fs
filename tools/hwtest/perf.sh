#!/bin/bash
# perf.sh [--ftp-only] [RUNS] -- the key timings of the m65 tools on a real MEGA65, next to mega65_ftp's for
# the same job (median of RUNS, default 5):
#
#                    m65fs                                  mega65_ftp (mega65-tools)
#   directory        m65.ls m65:/                           mega65_ftp -e -c dir -c exit
#   TAB completion   m65.ls __complete "m65.ls m65:/" ...   -
#   screen           m65.petsciishot                        -
#   write 800 KB     m65.cp FILE m65:/PERFTEST.BIN          mega65_ftp -e -c "put FILE PERFTEST.BIN"
#   read 800 KB      m65.cp m65:/PERFTEST.BIN FILE          mega65_ftp -e -c "get PERFTEST.BIN FILE"
#
# Each mega65_ftp run is one command line as a user types it: discovery, the helper upload
# (it replaces the running program: -F), the job, exit. Reads are compared with the original.
# MEGA65_FTP: the mega65_ftp to use (default ~/Labs/mega65/mega65-tools/bin/mega65_ftp).
# Compare with the baseline in docs/hardware-test-plan.md ("Performance"). Needs the MEGA65
# at READY, remote mode on, the m65 tools on PATH. --ftp-only: only mega65_ftp, for a core
# without the run-and-continue trap (the baseline core in slot 0), where the m65 tools don't work.

set -euo pipefail
export LC_ALL=C
FTP_ONLY=0
[[ ${1:-} == --ftp-only ]] && { FTP_ONLY=1; shift; }
RUNS=${1:-5}
WORK=$(mktemp -d)
FTP=${MEGA65_FTP:-$HOME/Labs/mega65/mega65-tools/bin/mega65_ftp}
trap 'rm -rf "$WORK"; ((FTP_ONLY)) || m65.rm m65:/PERFTEST.BIN >/dev/null 2>&1 || true' EXIT
head -c 819200 /dev/urandom > "$WORK/src.bin"

ms() {                          # ms COMMAND...: its run time in milliseconds (output dropped)
  local t0 t1
  t0=$(date +%s%N)
  if ! "$@" > /dev/null 2> "$WORK/err"; then
    echo "perf.sh: failed: $* -- $(tail -3 "$WORK/err")" >&2
    echo FAIL
    return
  fi
  t1=$(date +%s%N)
  echo $(((t1 - t0) / 1000000))
}
median() { sort -n | awk '{a[NR] = $1} END {print a[int((NR + 1) / 2)]}'; }
measure() {                     # measure COMMAND...: the median, formatted ("-" if --ftp-only skips it)
  local i m
  if ((FTP_ONLY)) && [[ $1 != ftp* ]]; then printf -- '-'; return; fi
  local times
  times=$(for ((i = 0; i < RUNS; i++)); do ms "$@"; done)
  [[ $times == *FAIL* ]] && { printf 'FAILED'; return; }
  m=$(median <<< "$times")
  if ((m >= 1000)); then printf '%.1f s' "$(echo "$m / 1000" | bc -l)"; else printf '%d ms' "$m"; fi
}
row() { printf '%-16s %12s %14s\n' "$1" "$2" "$3"; }
ftp() { "$FTP" -F -y -e "${@/#/-c}" -c exit; }
write() { m65.cp "$WORK/src.bin" m65:/PERFTEST.BIN; }
read_back() { m65.cp m65:/PERFTEST.BIN "$WORK/back.bin"; cmp -s "$WORK/src.bin" "$WORK/back.bin"; }
ftp_write() { ftp "put $WORK/src.bin PERFTEST.BIN"; }
ftp_read() { rm -f "$WORK/back.bin"; ftp "get PERFTEST.BIN $WORK/back.bin"; cmp -s "$WORK/src.bin" "$WORK/back.bin"; }

echo "$(m65 --version 2>/dev/null | head -1)$( ((FTP_ONLY)) && echo ', mega65_ftp only'), median of $RUNS runs, $(date '+%Y-%m-%d %H:%M')"
row "" "m65fs" "mega65_ftp"
row "directory" "$(measure m65.ls m65:/)" "$(measure ftp dir)"
row "TAB completion" "$(measure m65.ls __complete "m65.ls m65:/" $' \t\n"'"'"'><=;|&(:' off)" "-"
row "screen" "$(measure m65.petsciishot)" "-"
row "write 800 KB" "$(measure write)" "$(measure ftp_write)"
row "read 800 KB" "$(measure read_back)" "$(measure ftp_read)"
((FTP_ONLY)) && ftp "del PERFTEST.BIN" > /dev/null 2>&1 || true
