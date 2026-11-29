#!/usr/bin/env bash
# Makes the reference disk images for the cbm tests with VICE's c1541 (src/test/resources/
# io/github/paw/m65fs/cbm/*.gz). The tests compare against them, so they don't need VICE.
# Payloads are computed (CbmFixtures.payload in the tests computes the same bytes):
#   byte i of file "name" = (i * 7 + length(name) * 13 + i / 256) & 0xff
# Run again only when the set of fixtures changes; commit the result.
set -euo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
OUT="$HERE/src/test/resources/io/github/paw/m65fs/cbm"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
cd "$TMP"

payload() {  # payload NAME LENGTH > file
  python3 -c "import sys; n, l = sys.argv[1], int(sys.argv[2]); sys.stdout.buffer.write(bytes((i * 7 + len(n) * 13 + i // 256) & 0xff for i in range(l)))" "$1" "$2"
}

payload data 3000 > data
payload two 600 > two
payload one 1 > one
payload exact 254 > exact
payload gone 1000 > gone
: > empty
payload big 200000 > big

# D64: a PRG, a SEQ, 1 byte, exactly one sector, an empty file, a scratched file, a locked file
c1541 -format "fixture d64,64" d64 fixture.d64 \
  -write data "data" -write two "two,s" -write one "one" -write exact "exact" -write empty "empty" \
  -write gone "gone" -write data "locked" -delete "gone" > /dev/null
# D71: a file that needs the second side (tracks 36-70)
c1541 -format "fixture d71,71" d71 fixture.d71 -write data "data" -write big "big" > /dev/null
# D81: a PRG and a SEQ
c1541 -format "fixture d81,81" d81 fixture.d81 -write data "data" -write two "two,s" > /dev/null
# D80, D82 (PET 8050, 8250): a PRG and a SEQ
c1541 -format "fixture d80,80" d80 fixture.d80 -write data "data" -write two "two,s" > /dev/null
c1541 -format "fixture d82,82" d82 fixture.d82 -write data "data" -write two "two,s" > /dev/null

# empty images as m65fs creates them (EmptyImage: "new disk", ID 00)
for f in d64 d71 d81 d80 d82; do c1541 -format "new disk,00" $f empty.$f > /dev/null; done

# c1541 can't lock: set bit 6 of "locked"'s type byte (D64 directory 18/1)
python3 - fixture.d64 <<'PY'
import sys
img = bytearray(open(sys.argv[1], 'rb').read())
d = (21 * 17 + 1) * 256  # 18/1
for slot in range(8):
    o = d + slot * 32
    if img[o + 5:o + 11] == b'LOCKED':
        img[o + 2] |= 0x40
open(sys.argv[1], 'wb').write(img)
PY

for f in fixture.d64 fixture.d71 fixture.d81 fixture.d80 fixture.d82 empty.d64 empty.d71 empty.d81 empty.d80 empty.d82; do
  c1541 -attach "$f" -list | sed "s/^/$f: /"
  gzip -9 -n -c "$f" > "$OUT/$f.gz"
done
ls -l "$OUT"
