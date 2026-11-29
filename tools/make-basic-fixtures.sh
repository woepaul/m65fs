#!/usr/bin/env bash
# Makes the tokenized BASIC programs for the BasicLister tests with VICE's petcat
# (src/test/resources/io/github/paw/m65fs/cbm/basic*.prg); the tests don't need VICE.
set -euo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
OUT="$HERE/src/test/resources/io/github/paw/m65fs/cbm"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
cat > "$TMP/basic2.txt" <<'BAS'
10 print "{clr}{wht}hello{rvon} world{rvof}":rem a remark
20 for i=1 to 10 step 2:poke 53280,i:next
30 if a$="x" then goto 10
40 print chr$(147);tab(5);"{CBM-K}"
50 data 1,2,"three"
60 end
BAS
cat > "$TMP/basic4.txt" <<'BAS'
10 dopen#1,"data",d0
20 catalog d0
30 print "{clr}pet"
BAS
cat > "$TMP/basic35.txt" <<'BAS'
10 graphic 1,1:color 1,rlum(1)
20 print "{flon}{dblu}ted{flof}{pink}"
30 do:loop while joy(1)=0
BAS
cat > "$TMP/basic7.txt" <<'BAS'
10 graphic 1:scnclr
20 do:loop until joy(1)
30 print pen(0):sprite 1,1
40 dload "game"
BAS
cat > "$TMP/basic65.txt" <<'BAS'
10 fast:print log10(100)
20 mount "game.d81":dir
30 rgraphic 1:rcolor 0:merge "x"
40 print ~;mod(7,3)
50 rem shifted text
BAS
petcat -w2 -o "$OUT/basic2.prg" -- "$TMP/basic2.txt"
petcat -w40 -o "$OUT/basic4.prg" -- "$TMP/basic4.txt"
petcat -w3 -o "$OUT/basic35.prg" -- "$TMP/basic35.txt"
petcat -w70 -o "$OUT/basic7.prg" -- "$TMP/basic7.txt"
petcat -w65 -o "$OUT/basic65.prg" -- "$TMP/basic65.txt"
ls -l "$OUT"/basic*.prg
