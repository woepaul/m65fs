# Hardware test plan

Manual tests on a real MEGA65 (R6, core with the run-and-continue trap, ROM 920423), for what
the unit tests (`./mvnw package`) can't check: timing, the ROM, the KERNAL, the keyboard and
the screen. Run it before a release and after changes to the frame loop, the reset
(`hyppo/start.a`, `hyppo.Starter`), the network printer (`netprint*.a`) or `m65.cmd`.

Each test says what to do and what must come out. Note failures with the step's number.

## Setup

1. Build and install the version under test:
   `./mvnw package && M65_USER_GUIDE=~/Labs/mega65/mega65-user-guide tools/install.sh`.
2. MEGA65 on, remote mode on (DIP switch 2 on, and SHIFT+£ or `m65.listen` after every reset).
   No IEC drive switched off on the bus (it hangs resets with a disk mounted).
3. `m65.reset`; `m65.discover` finds the machine.
4. For the interactive tests: a terminal tab of its own, driven by hand or with
   `tools/hwtest/kitty-type.sh` (kitty remote control):
   ```
   kitty @ launch --type=tab --tab-title="m65.cmd test"     # prints the window id W
   tools/hwtest/kitty-type.sh W 'm65.cmd\r' 4
   tools/hwtest/kitty-type.sh W 'print 1\r' 3
   ```
   `\r` is RETURN, `\x03` Ctrl+C, `\x04` Ctrl+D, `\x7f` Backspace.
5. Test files (in a scratch directory):
   ```
   printf '10 print "hello from run 65"\n20 print fre(0)\n' > h65.bas
   printf '10 print "hello from run 64"\n' > h64.bas
   printf '\x00\xc0\xee\x20\xd0\x4c\x00\xc0' > loop.prg       # $C000: INC $D020, JMP $C000
   ```
   A D81 with a MEGA65 program (e.g. `SOLITAIR.D81`), one with C64 programs (`C64.D81`), and a
   D64 on the card.

Looking at the machine: `m65.petsciishot` (the screen), `m65.peek ADDR N`. The CPU's registers:
`HyppoSession.programRegisters()` (e.g. from jshell with the jar on the class path); PC at
bytes 8-9, P at 7.

## 1. Reset and start (`m65.reset`, `m65.run`)

| # | Do | Expect |
|---|---|---|
| 1.1 | `m65.reset`, wait 3 s | screen: BASIC 65 banner, `READY.`; `m65.peek 314 4` = `7a fa 26 ce` |
| 1.2 | `m65.peek 2c700 8`; `m65.peek 32006 4` | `ff` × 8 (the hook gave its ROM page back); `4c bf 82 …` (BASIC's handler) |
| 1.3 | `m65.reset --mode c64`, wait 3 s | C64 banner, `READY.`; `m65.peek 314 4` = `31 ea 66 fe` |
| 1.4 | `jshell --class-path target/m65fs-*-SNAPSHOT.jar tools/hwtest/reset-then-read.jsh` | `all starts clean` (5 resets, each read at once; a spoiled start shows `CINV 03fc`) |
| 1.5 | `m65.run --reset h65.bas`, then the screen | `HELLO FROM RUN 65`, the free bytes, `READY.` |
| 1.6 | `m65.run --reset --mode c64 --mount m65:/SOME.D64 h64.bas`, then `m65.cmd 'load"$",8'` and `m65.cmd list` | `HELLO FROM RUN 64`; the D64's directory (`$D68B` stays 00 for a D64: no proof) |
| 1.7 | `m65.run --jump c000 loop.prg`; read the registers | border flickers; PC $C000-$C005 |
| 1.8 | `m65.run --reset SOLITAIR.D81` (local) | `'…' -> 'm65:/M65MOUNT.D81'`, `booting …: "SOLITAIRE" in MEGA65 mode`; the game starts |
| 1.9 | `m65.run --reset C64.D81` | `booting …: "…" in C64 mode`; C64 `RUN`, `SEARCHING FOR …`, `LOADING` |
| 1.10 | `m65.reset` with a C65 ROM loaded (`m65.reset --rom=C65ROM`), then `m65.reset --mode c64` | refused ("needs a MEGA65 ROM"), the machine unchanged; `m65.reset --rom` brings MEGA65.ROM back |

## 2. Mounting (`m65.mount`)

| # | Do | Expect |
|---|---|---|
| 2.1 | `m65.mount LOCAL.d81` | copied to `m65:/M65MOUNT.D81`, mounted as drive 0 |
| 2.2 | `m65.mount m65:/DIR/IMAGE.D81`, `DIR` in BASIC | the image's directory |
| 2.3 | `m65.mount -u` | "detached the disk images (drives 0 and 1)"; `m65.peek ffd368b 1` = 00 (the register: `d68b` alone is RAM); `M65MOUNT.*` gone from the root |
| 2.4 | In BASIC 65: `MOUNT "X.D81"` (sticky), then `m65.mount -u`, `m65.reset` | "BASIC won't mount X.D81 again at a reset (unit 8)"; no `?FILE NOT FOUND ERROR` after the reset |

## 3. `m65.cmd`, one command at a time

| # | Do | Expect |
|---|---|---|
| 3.1 | `m65.cmd 'print 2+2'` | ` 4`, exit status 0 |
| 3.2 | `m65.cmd 'prnt'` | `?SYNTAX ERROR` on stderr, exit status 1 (also when BASIC prints it in colour) |
| 3.3 | a line of 161 characters (MEGA65 mode), 81 (C64 mode) | refused before typing; the line isn't repeated in the error |
| 3.4 | `m65.cmd 'run "game" : rem nowait'` | returns at once, the program runs |
| 3.5 | a script `t.m65` with `#!/usr/bin/env -S m65.cmd -f`, comments, a failing line in the middle | runs until the failing line, exit 1; `#` lines are skipped |

## 4. `m65.cmd` interactive (in the test tab)

| # | Do | Expect |
|---|---|---|
| 4.1 | start `m65.cmd` | prompt `65>` (MEGA65 mode) |
| 4.2 | `print chr$(14)`, then `print "abc"`; `print chr$(142)` | the lower-case set, then upper case; what you type is shown in the set in use |
| 4.3 | `.reset` | `reset to MEGA65 mode (drive 0 detached)`, prompt `65>`; then `go64` shows as `GO64` (case set read after the reset) |
| 4.4 | `go64` | `ARE YOU SURE?` at once, no prompt yet |
| 4.5 | `n` | `ARE YOU SURE? N`, prompt `65>` |
| 4.6 | `go64`, `y` | `ARE YOU SURE? Y`, prompt `64>` |
| 4.7 | `print "c64 ok"` | `C64 OK`, `64>` |
| 4.8 | `load"$",8`, `list` (disk mounted) | `SEARCHING FOR $`, `LOADING`, the directory |
| 4.9 | `.reset` in C64 mode | reset into MEGA65 mode, prompt `65>` at once |
| 4.10 | (C64 mode) `sys 58552` | back in MEGA65 mode, prompt `65>`; `print "back in 65"` works |
| 4.11 | `new`, `10 input "name";a$:print "hi ";a$`, `run` | `NAME?` at once |
| 4.12 | type `pauX`, Backspace, `l`, RETURN | the answer shows as typed (`PAU♣`, then `PAUL`: Shift+X is a graphic in the upper-case set), then `HI PAUL`, `65>` |
| 4.13 | `10 goto 10`, `run`, Ctrl+C | `[m65.cmd: RUN/STOP pressed on the MEGA65]`, `?BREAK ERROR`, `65>` |
| 4.14 | `run` a program that takes a while, type a command meanwhile | the keys go to the program, not into BASIC afterwards; no stray `?SYNTAX ERROR` |
| 4.15 | `.history`, `.history 3`, `.history -c` | the numbered list, the last 3, an empty list (also after restarting m65.cmd) |
| 4.16 | restart m65.cmd, Up; type `pr`, PgUp/PgDn | the earlier session's commands; only the ones starting with `pr` |
| 4.17 | `.his` Tab; `.mount m65:/DIR\ WITH\ SP` Tab; `.ls -l` | completes to `.history`; completes the card path with escaped spaces; runs the tool |
| 4.18 | `.ls | grep x` | refused (no pipes) |
| 4.18a | `set d` Tab Tab; `set di` Tab; `set ` Tab Tab; `set disk 8 t` Tab; `boot s` Tab Tab | `DEF DISK`; `SET DISK`; `DEF DISK FAST VERIFY`; `SET DISK 8 TO`; `SYS` first, then the keywords with S |
| 4.18b | with an IEC drive as unit 8 (`set disk 8 to 10` first): `dir` three times, `load "$",8`, a program with `open 15,8,15:input#15,...` and `dopen#2`/`get#2` | each completes; nothing hangs (before printer version 5: `dir` hung drive and MEGA65) |
| 4.18c | `10 goto 10`, `run`, Ctrl+D | `[m65.cmd: quit; the command goes on on the MEGA65]`, the program still runs |
| 4.19 | `.mount LOCAL.d81`, `.mount -u` | as 2.1 and 2.3 |
| 4.20 | `.petsciishot` | the screen |
| 4.21 | Ctrl+D | m65.cmd ends; the machine continues |

## 5. Network printer and mirror

| # | Do | Expect |
|---|---|---|
| 5.1 | `m65.run h65.bas` with `OPEN 4,4:CMD 4` in it; `m65.tail` in another terminal | the output arrives live |
| 5.2 | `m65.run --mirror h65.bas`; `m65.mirror` | the screen, kept up to date; scrollback above it |
| 5.3 | `m65.mirror -i`: type, Ctrl+C, Ctrl+D | keys reach the MEGA65; Ctrl+C = RUN/STOP; Ctrl+D quits |
| 5.4 | after a reset done by an older m65fs (old printer in memory), `m65.cmd` | one note that the printer is older (questions show only with the next line); after a reset with the current version, none |

## 5a. Drive numbers (`m65.iec`; an IEC drive as unit 8, C64 mode after GO64)

| # | Do | Expect |
|---|---|---|
| 5a.1 | in m65.cmd: `.iec --renumber 8 10`, `.iec --renumber 9 11` | `(internal drive 0)`, `(internal drive 1)`; `$10113` = `0a 0b` |
| 5a.2 | `.iec --renumber 8 13`, `.iec --renumber 13 8` | `(a drive on the IEC bus)` both times (13: M-W, else U0>) |
| 5a.3 | `.iec --renumber 20 21`; `.iec --renumber 12 8` | `no drive answers at unit 20`; `unit 8 is taken` |
| 5a.4 | `load"$",8` | the IEC drive's directory |
| 5a.5 | `m65.iec ...` in a shell while m65.cmd runs | the port is in use: refers to `.iec` |

## 6. A new core: regressions for the classic ETHLOAD tools

For a core that changes the Ethernet controller or HYPPO's trap (e.g. a Jenkins build of a
mega65-core PR). The run-and-continue trap must leave the classic path alone: a trigger frame
whose payload doesn't start with `$A9` still loads `ETHLOAD.M65`, and `etherload` and
`mega65_ftp` (mega65-tools) must work as with an official core. Flash the core with
`m65.flash CORE.cor SLOT` and boot it (`m65.boot SLOT`); keep the core it replaces, to go back.
`etherload` and `mega65_ftp` from `~/Labs/mega65/mega65-tools/bin`.

If a test fails, run it again with the baseline core in **slot 0**: a `development` core from
before the run-and-continue trap. Only a failure that core doesn't have is a regression. Start it
with `m65.boot 0 --no-listen` (the m65fs tools need the trap and don't work there; remote mode
with DIP switch 2 on and SHIFT+£ on the machine); a power cycle goes back to the default slot.
`tools/hwtest/perf.sh --ftp-only` measures `mega65_ftp` on it, for the baseline column.

| # | Do | Expect |
|---|---|---|
| 6.1 | at READY: `etherload -r h65.prg` (a PRG of `h65.bas`) | loads and runs: HELLO FROM RUN 65 |
| 6.2 | `loop.prg` running (border flickers), then `etherload -r h65.prg` | the loop is replaced, the program runs |
| 6.3 | after `GO64`: `etherload -4 -r` a C64 PRG | C64 mode, the program runs |
| 6.4 | `etherload -m SOLITAIR.D81 -r` with a loader PRG; then `DIR` | the disk is mounted, `DIR` shows it |
| 6.5 | `etherload --halt x.prg`, then `etherload -r h65.prg` | the second transfer is accepted, runs |
| 6.6 | `mega65_ftp -e -c "dir" -c "exit"` | the card's directory |
| 6.7 | `mega65_ftp -e`: `put` a 5 MB file, `get` it back under another name, `del` it; compare on the PC (`cmp`) | identical; no hang, no timeout |
| 6.8 | `mega65_ftp -e`: `put` many small files (a directory of 50) | all arrive |
| 6.9 | MEGA65 left idle at READY for 10 minutes on the normal LAN (the RX ring fills), then 6.1 | works: the full ring makes room for the trigger |
| 6.10 | a program that reads frames itself, loading enabled: `10 POKE $D6E1,1:POKE $D6E1,3:N=N+1:PRINT N:GOTO 10`, for 5 minutes, then RUN/STOP | counts steadily, never stops; afterwards 6.1 works |
| 6.11 | remote keyboard: `m65.listen` after a power cycle; `m65.mirror -i` typing `PRINT "ABC123"` | remote mode on; the keys arrive exactly as typed (no lost or wrong keys) |
| 6.12 | mixed: 6.6, then `m65.ls`, `m65.cmd 'print 1'`, then 6.6 again | each tool works after the other (mega65_ftp's `exit` resets the MEGA65: `m65.cmd` right after it finds no READY yet, 3 s later it works) |
| 6.13 | the m65fs sections 1-5a of this plan | as there |
| 6.14 | the frame-loop stress test, a BASIC program counting (`m65.run --reset count.bas`, `10 n=n+1:print n:goto 10`): `for i in $(seq 1000); do tools/hyppo-loop-test.py echo 3 \|\| break; tools/hyppo-loop-test.py resume; done` (then longer, overnight); through the m65 tools: `for i in $(seq 1000); do m65.peek ffd3640 1 >/dev/null \|\| break; done` | all pass, no hang; the program counts on, its border colour back |
| 6.15 | power cycle with the new core as the default slot | boots to READY; remote mode off until SHIFT+£ (or `m65.listen`) |

### Performance

At every test round: `tools/hwtest/perf.sh` on the core under test, and `tools/hwtest/perf.sh
--ftp-only` on the baseline core (slot 0). Compare with the last round's numbers below; a time
clearly worse than before (more than about 20 %) is a regression to look into. Add the round's
numbers here.

| Date, core | directory (m65fs / mega65_ftp) | TAB | screen | write 800 KB | read 800 KB |
|---|---|---|---|---|---|
| 2026-12-12, slot 0 (development #179 289f170), baseline | – / 997 ms | – | – | – / 3.0 s | – / 2.0 s |
| 2026-12-12, slot 1 (Jenkins PR-997 #1 e8bda5e) | 14 ms / 997 ms | 14 ms | 17 ms | 841 ms / 3.0 s | 809 ms / 2.0 s |

## 7. Afterwards

`m65.reset`; leave the card without `M65MOUNT.*` (`m65.mount -u`). Note in the CHANGELOG's
`### Tested` what was run on which hardware.
