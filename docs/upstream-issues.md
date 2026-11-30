# Upstream issues: candidates

Things found while building m65fs that look like bugs or gaps in the MEGA65's own software,
not in m65fs. Each entry says where it would go, how to reproduce it (without m65fs where
possible), and what m65fs does about it meanwhile. Status: **candidate** (not reported yet),
**reported** (with a link), **fixed** (with the version).

Where reports go: the BASIC 65 ROM and its DOS at
[mega65-rom-public](https://github.com/MEGA65/mega65-rom-public/issues); the hypervisor
(Hyppo), the VIC-IV and the freezer at [mega65-core](https://github.com/MEGA65/mega65-core/issues).
Drafts of longer texts can live in `~/Labs/mega65/upstream-drafts/`.

Tested on: core mega65r6-20261126.17-develo-289f170 (development, with Hyppo PR #985), ROM
920423.

---

## 1. DOS: saving reuses the slot of a closed DEL file and leaks its block

- **Component:** ROM, internal DOS (D81 images). **Status:** candidate. **Found:** 2026-11-29.
- **What happens:** `DSAVE` into a D81 that has a closed DEL file (directory type byte $80)
  puts the new file into the DEL file's directory slot. The DEL entry disappears; its sectors
  stay allocated in the BAM with no entry pointing to them.
- **Expected (1581):** only scratched entries (type byte $00) are free slots. A closed DEL
  file is a file like any other; scene disks use them as separator lines in the directory.
- **Reproduce:** a D81 with a closed DEL file in the root directory: `m65.touch test.d81`,
  `m65.cp sep.txt test.d81:/sep_d` (VICE's `c1541` can't write DEL files; by hand: any
  directory entry with type byte $80 and a valid one-sector chain, its sector allocated in
  the BAM). On the MEGA65 `MOUNT "TEST.D81"`, `DIR` (shows `SEP` as DEL), `DSAVE "NEW"`, `DIR`:
  `NEW` is in `SEP`'s place, `SEP` is gone, blocks free went down by 1 instead of staying for
  `SEP`'s block + 1. `c1541 -attach test.d81 -validate` frees the orphan.
- **Likely cause:** the free-slot search looks at the file type bits only (DEL = 0) instead
  of the whole type byte.
- **m65fs:** writes DEL entries as `c1541` does ($80); noted in the README ("Inside disk
  images") and in `docs/cbm-disk-images.md` §3.6.

## 2. BASIC 65: MOUNT from a subdirectory, then reset → `?FILE NOT FOUND ERROR`

- **Component:** ROM (BASIC 65 `MOUNT` / start-up), possibly with Hyppo. **Status:**
  candidate, reproduced on the MEGA65 alone (no m65fs involved; 2026-11-30). **Found:**
  2026-11-29.
- **What happens:** after `MOUNT "X.D81"` with the working directory in a subdirectory, every
  later press of the reset button starts BASIC with `?FILE NOT FOUND ERROR`, until a power
  cycle or a `MOUNT` without arguments.
- **Reproduce:** `CHDIR "SUB"` (an image there), `MOUNT "X.D81"`, `DIR` (works), press reset.
  The same image mounted from the freezer (long press on RESTORE) and reset: no message.
- **Workaround:** `MOUNT` without arguments clears it; the next reset is clean.
- **Guess:** `MOUNT` remembers the image's name and tries it again at every reset, when the
  working directory is the root again; `MOUNT` without arguments forgets the name.
- **m65fs:** `m65.boot` in MEGA65 mode no longer uses BASIC's `MOUNT`; its loader attaches
  the image through the hypervisor (setname $2E, attach $40) as the freezer does
  (`BootLoaders.mega65`).

## 3. Hyppo: the Ethernet trigger resets the VIC registers

- **Component:** Hyppo (`ethernet_remote_trap` → `task_set_c64_memorymap` in `task.asm`).
  **Status:** candidate (a feature request rather than a bug). **Found:** 2026-11-29.
- **What happens:** before the remote client's code runs, the trigger sets `$D030`, `$D031`,
  `$D011`, `$D016`, `$D018`, `$DD00`, `$D05D` and parts of `$D054` to C64 values. With the hot
  registers on, the VIC-IV recomputes the screen address, row length and character set from
  them. So a remote tool can't see what the screen was (40/80 columns, 25/50 rows, the case,
  where the screen lies), and the screen visibly jumps on every trigger.
- **Wish:** save `$D000-$D07F` (or the VIC-IV's screen registers) before resetting them,
  readable afterwards, as `dos_save_cwd` / trap $4C do for the working directory (PR #985).
- **m65fs:** `m65.petsciishot` takes the layout from the ROM's variables instead (C64
  BASIC's vectors at $0300, BASIC 65's editor byte `$D7`); the case can't be read, so it is a
  `--lower` option (`docs/mega65-code.md`, "Saved screen").

## 4. C64-mode reset leaves the VIC-IV's character set bank (`$D06A`)

- **Component:** ROM (the C64-mode reset through `$FFF6`) or the VIC-IV's hot registers.
  **Status:** candidate. **Found:** 2026-11-29.
- **What happens:** the C64 KERNAL sets the character set through `$D018`; the VIC-IV then
  recomputes `$D068`/`$D069`, but not the bank byte `$D06A`. If a program had set `$D06A`
  (the MEGA65 ROM font lives in bank 2), a reset into C64 mode shows a garbage font.
- **Reproduce:** in MEGA65 mode `POKE $D06A,2` is not enough (BASIC sets it again); the
  situation arises when machine code points the VIC at `$2Dxxx` and then jumps through
  `($FFF6)`.
- **m65fs:** the transfer helper's quit and the START ethlet set `$D06A` to 0 before a
  C64-mode reset.

## 5. BASIC 65: `LIST` inside a program doesn't stop it (question)

- **Component:** ROM (BASIC 65). **Status:** candidate, maybe intended. **Found:** 2026-11-29.
- **What happens:** `10 LIST` in a program lists it and then goes on with the next statement.
  On the C64 and the C128, `LIST` ends a running program.
- **Reproduce:** `0 LIST`, `10 PRINT "A"`, `20 RETURN`, `RUN`: after the listing `A` is
  printed and `?RETURN WITHOUT GOSUB ERROR IN 20` follows.
- **m65fs:** none needed; self-test programs end with `LIST:END` (noted in the skill).

## 6. Wish: mount a disk image from C64 mode

- **Component:** ROM (GO64 mode) or a hypervisor/freezer helper. **Status:** candidate (feature
  request). **Raised:** 2026-11-30.
- **What's missing:** in C64 mode there is no command to mount a D81/D64 from the SD card;
  C64 BASIC V2 has no `MOUNT`, and a tool would need a mounted disk to be loaded from. Only
  the freezer (long press on RESTORE) can do it.
- **Wish:** a way to mount from the C64-mode prompt, e.g. a `MOUNT`-like wedge command that
  calls the hypervisor (setname $2E, attach $40) in the working directory, or a key
  combination that mounts by name without the full freezer.
- **m65fs:** `m65.mount m65:/DIR/x.d81` from the PC works in any mode; the helper takes over
  the screen, and its RUN/STOP quit resets back into C64 mode with the image attached (the
  running C64 program is lost); checked on 2026-11-30 (`LOAD"$",8` lists the image).
