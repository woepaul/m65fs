# m65fs' MEGA65 code

Everything m65fs runs on the MEGA65 is its own 45GS02 assembly in `src/main/asm/`, built with
ACME 0.97 (`--cpu m65`) by `tools/build-blobs.sh` into
`src/main/resources/io/github/paw/m65fs/blobs/`:

* three **ethlets** (ECHO, LOAD, START), run by the hypervisor's `ETHLOAD.M65`;
* the **transfer helper** `helper.prg`, which serves the SD card during file commands;
* the C64 disk boot loader `c64boot.prg`.

They replace mega65-tools' five etherload ethlets and `remotesd_eth.prg`, keep their
protocols on the wire, and do only what m65fs uses. Java side: `etherload.Ethlet` (field
offsets), `etherload.Etherload`, `remotesd.RemoteSdSession` / `Request` / `Response`.

## Environment

1. The host sends the trigger frame. Hyppo's `ethernet_remote_trap`
   (`mega65-core/src/hyppo/task.asm`) closes all files, sets a C64 memory map (registers 0,
   SP = $01FF, interrupts off, CPU port $3F, C64 I/O, plain 40-column screen), saves the
   current disk and working directory (core development build 179 or later, see `trap_dos_restorecwd`), changes
   to the root directory and runs `ETHLOAD.M65` from colour RAM.
2. `ETHLOAD.M65` (`mega65-core/src/utilities/etherload.a65`) switches to the MEGA65 I/O
   personality and the fast CPU, MAPs the Ethernet buffers at $6000–$7FFF (and itself at
   $8000–$9FFF, with the MAP megabytes set to $FF), and calls every UDP payload to port 4510
   that starts with $A9 (`LDA #`) with `JSR $6840`, B = $00.
3. In $6800–$6FFF reads return the received frame (2 length bytes, then the frame), writes go to
   the frame to be sent. An ethlet cannot change its own bytes. The DMA controller sees the same
   buffer at MB $FF, bank $D with I/O ($8D), $E800.

**Freezing hypervisor** (mega65-core branch `hyppo-ethernet-freeze`,
[PR #989](https://github.com/MEGA65/mega65-core/pull/989), not in a core build yet).
Before step 1 changes anything, the trap freezes the interrupted program to freeze slot 0, as the
RESTORE freeze does, but only while no trigger session runs: a later trigger would freeze
ETHLOAD.M65 or the helper. The session (`ethernet_trap_state` in the process descriptor: $00
none, $01 running, $81 running with a frozen program) ends with two new DOS traps, a reset, or
the resume:

* `$7A` resumes the frozen program as the freeze menu does and ends the session; it does not
  return then. The disk images attached at that moment stay attached (`$D68A`–`$D693`, the
  real-drive bits of `$D6A1` and the names in the process descriptor are kept across the
  unfreeze), so a mount made during the session wins, as the working directory, which is not
  part of a freeze, does anyway. It fails when nothing is frozen.
* `$78` ends the session without resuming, so that the next trigger freezes again.

Other hypervisors answer both with an error: m65fs then resets as before.

Every client that starts a new program has to end the session (`$78`), as START does
(START, step 5). mega65-tools' etherload ethlets don't yet: after them the session stays open, the
next trigger doesn't freeze the new program, and `$7A` resumes the one frozen before
([mega65-tools PR #249](https://github.com/MEGA65/mega65-tools/pull/249) adds the `$78`).

## Protocol

* One UDP datagram per ethlet, fixed size, from any host port to port 4510.
* Every ethlet answers with one datagram that carries the **request payload unchanged**,
  addresses and ports swapped (built with DMA; swapping does not change the UDP checksum).
* The host fills a 16-bit sequence number; replies are matched byte for byte.
* ECHO and LOAD return to ETHLOAD (`RTS`); START never returns.

## ECHO (256 bytes)

| Offset | Field |
|---|---|
| $FE | sequence number |

Stops audio DMA (so a sample playing when the trigger hit does not keep sounding), answers.
The host's ping after the trigger.

## LOAD (1280 bytes)

| Offset | Field |
|---|---|
| $0E | destination address bits 20–27 (MB) |
| $11 | byte count, LE16, 1..1024 |
| $16 | destination address bits 0–15, LE16 |
| $18 | destination address bits 16–19 (bank) |
| $FE | sequence number |
| $100 | data |

One in-line DMA job list: the data copy (its fields are the ones above) followed by the
reply. The host never lets a copy cross a 1 MiB boundary. About 4 KiB in 2 ms on hardware.

## START (1088 bytes)

| Offset | Field |
|---|---|
| $3C0 | disk image name, NUL-terminated, max. 63 characters, PETSCII as setname takes it (first byte 0 = none) |
| $400 | mode: 0 = reset into MEGA65 mode, 1 = reset into C64 mode, 2 = jump |
| $401 | flags: bit 0 = RUN, bit 1 = keep the trigger's session (only for the transfer helper), bit 2 = install the network printer after a reset into MEGA65 mode (see [Network printer](#network-printer-netprintprg-836-bytes)) |
| $402 | video: 0 = unchanged, 1 = PAL, 2 = NTSC |
| $404 | end address of the BASIC program LOADed at $2001 / $0801 (LE16, 0 = none), or the jump address |
| $43E | sequence number |

1. Answers, then waits ~5 ms so that the reply has left before the machine is taken over.
2. Mode 0: detaches all disk images (`$42`).
3. With a name: copies it to $0100 (setname reads RAM, not the Ethernet buffer), setname
   (`$2E`), attach as drive 0 (`$40`), looked up in the hypervisor's working directory (the one
   the trigger saved; `m65.boot` and `m65.run --mount` set it to the image's directory first;
   always the root on hypervisors without one).
4. Returns to the saved working directory (`$4C`; older hypervisors just fail).
5. Without flag bit 1: ends the trigger's session (`$78`, see [Environment](#environment)): a
   new program, not the frozen one, which the next trigger then freezes.
6. Resets VIC-IV registers the ROMs leave alone ($D070, $D076, $D07A), sets PAL/NTSC.
7. Hands over through a trampoline in page 3 ($0334, RAM, so clearing the MAP is safe): MAP
   megabytes and MAP cleared, CPU port $3F, C64 CPU speed, C64 I/O, SP $01FF with 8-bit stack,
   interrupts off; then `JMP ($FFFC)` (MEGA65 mode), `JMP ($FFF6)` (C64 mode) or the jump
   address.

**C64 mode, getting control back:** a CBM80 cartridge signature in RAM at $8000 makes the C64
KERNAL's reset jump to our code in the cassette buffer. It gives $8000–$8008 back, does the
KERNAL and BASIC cold start itself without the RAM test (which would clear page 3 and write
into RAM at $A000), restores the first line link that NEW clears, sets the end pointer
($2D/$2E), LINKPRG, CLR, device 8, types RUN and enters READY. The ROM is not touched.

**MEGA65 mode, getting control back:** BASIC 65's interrupt handler starts with `JMP` at
$32006 (ROM, mapped at $2006). START points it at a hook in a free ROM page ($2C700, mapped at
$C700 with $D030 bit 5), saves the program's first bytes and the cartridge byte at $8004 (and
clears it), with the ROM write-enabled through the hypervisor (`$D641`, A = $02/$00). The first
interrupt restores all of it, sets the end pointer ($82/$83), types RUN and continues with
BASIC's handler. If the ROM still points at the hook (an attempt whose hook never ran), the
handler address saved then (at $2C7F0) is kept instead of saving the hook's own address.
Works with a disk attached, too. With flag bit 2 the hook also calls the network printer's
install routine ($1A04), after BASIC has set its KERNAL vectors.

## Transfer helper (`helper.prg`, 4.4 KB)

Loaded to $4000 with LOAD packets and started with START's jump mode (no ROM initialisation,
so a file command needs no reset). Memory: code $4000-, buffers $5FFE-$6E85, screen
$3000-$3FA0, the saved screen state $7000-$7FFF and $8000-$83FF, batch cache $40000-$4FFFF. $0000-$2FFF stays untouched: BASIC 65's screen and
workspace ($0800-$1FFF) have to be as BASIC left them when the machine is reset into BASIC
(RUN/STOP, quit, `m65.reset`), because the ROM reads some of it unchecked after a reset (the
default drive at $1106: with the helper at $0800 a code byte there made BASIC try to autoboot
from device 24 and print `?FILE NOT FOUND ERROR` or `74,DRIVE NOT READY`). It switches to the MEGA65 I/O personality and 40 MHz, runs
with interrupts off and uses nothing from the ROM except its lower case character set
($2D800). On start it returns to the working directory the trigger saved (`$4C`).

**Screen.** 80 x 50 text at $3000: the VIC-IV derives the geometry from the legacy registers
with its hot registers on (`$D031` = H640, FAST, V400), then the helper sets its own screen
and character set pointers with the hot registers off. Rows: title (reversed), status, the
statistics (requests, KiB read and written, each with its rate over the last second, and the
seconds running; updated once a second from the frame counter `$D7FA`), a line, and from row 10
a log of the lines the host sends (`$14`). The log fills from the top; when it is full, it
scrolls one row per line (DMA, started below the log, i.e. in the bottom border or vertical
blank, so that no frame shows it half scrolled). Each tool starts the helper again: if its
title is still in screen memory, the log rows (screen and colour RAM) and the next free row
(at $3FA0, right after the screen) are kept, and if the VIC still shows that screen it is not
set up again. (The Ethernet trigger itself switches the VIC to a 40-column C64 screen,
`task_set_c64_memorymap` in Hyppo, so the screen still jolts once when a tool starts.)

**Saved screen (`m65.petsciishot`).** Before it sets up its own screen, the helper saves what
it found: $0000-$03FF to $8000 (an inline DMA job, before its zero page variables are set),
the VIC registers to $6E00, the first 4 KB of colour RAM to $7000, then "SHOT" at $6E80. The
trigger has already reset the VIC registers to C64 values (only `$D020`/`$D021` and the palette
survive), so the layout comes from the ROM's variables: C64 BASIC's vectors at $0300-$0303
(`$E38B`, `$A483`) mean C64 mode (40 x 25, screen page from `$0288`); otherwise BASIC 65's
editor byte `$D7` (bit 7 = 40 columns, bit 6 = 50 rows; the screen at $0800, or $40800 with
50 rows). The case lived only in the VIC (`$D018`): unknown. The flag at $6E85 is `$A5` while a
helper runs; then a new helper keeps the saved state (it would save the helper's own). The
helper's quit and the START ethlet clear it. Quit first asks the hypervisor to resume the
program the trigger froze (`$7A`, see [Environment](#environment)); only when that fails (nothing
frozen, other hypervisors) it ends the trigger's session (`$78`) and resets. The mode byte ($6E84) also decides the quit: a
reset through `($FFF6)` into C64 mode (with the character set's bank byte `$D06A` back at 0;
the C64 KERNAL only sets the rest through `$D018`), otherwise through `($FFFC)`.

**Ownership.** A hello from the owner gets a session when none runs. A hello from the same
computer while a session runs is answered "busy 1", unless that session has been silent for
`IDLE_SECS` (5 s): then it ended without release (Ctrl-C) and the new one takes over. Other
computers get "busy 2" or "busy 3". Once the helper has an owner, the status row always shows
`reserved for fe80::xxxx:xxxx:xxxx:xxxx` (the last 8 bytes of the owner's link-local address)
and `, busy` or `, idle` (as the border; RUN/STOP while busy adds `(run/stop: not now)`). The busy
answer goes to the sender; the session's reply addresses in the frame template are saved and
restored around it.

**Border.** Red as soon as a request arrives, green when the helper is idle (no write batch
open, no request for 5 seconds), blinking red after a fatal error.

**Keyboard.** The right end of the title row says what RUN/STOP does right now (quit to
BASIC when idle, nothing when busy, reset after a fatal error). RUN/STOP or ESC (from the hardware queue `$D610`) quits into MEGA65 mode when
the helper is idle: no write batch open and no request for 5 seconds; otherwise the status row
says so. After a fatal error the same keys reset the machine. Before the reset the hot
registers are switched on again and `$D031` is cleared, so the ROM starts from the power-on
state of the VIC.

The protocol is remotesd_eth's (`"mreq"` / `"mrsp"`, sequence number, opcode over UDP port
4510), restricted to what `RemoteSdSession` uses:

| Opcode | Request | Answer |
|---|---|---|
| $FD hello | locks the session to the sender's address and port (a repeated hello from it is answered again); a new session also resets the batch state. The computer (IPv6 address) of the first session owns the helper until it ends (quit, RUN/STOP, a trigger) | header, helper version (`HELPER_VERSION`); or "busy": version, status (1 = a session of the same computer runs, 2 = one of another computer, 3 = another computer owns the idle helper), the owner's address (16 bytes) |
| $15 release | ends the session, the helper keeps running unlocked: the next tool says hello to it instead of triggering and loading a new helper (no trigger: the screen stays as it is) | header |
| $04 read | up to 128 sectors | one answer per sector, consecutive sequence numbers; the next sector is read from the card while the current one is sent |
| $02 write | one sector (written and read back right away), or one sector of a batch of 2..128 | acknowledged on arrival; batch sectors go into a cache at $40000 and are written in order as they arrive (multi-sector write), then read back and compared |
| $11 memory | up to 256 bytes at a 28-bit address | the bytes |
| $16 poke | count - 1 (0..127), address (LE32, 28 bit), the bytes | count - 1, address |
| $17 freeze slot | | status (0 = list copied), freeze slot 0's first sector (LE32, 0 = none: syspart trap $10), the hypervisor's freeze region list (256 bytes, syspart trap $14: address LE32, length LE16, 64 KB banks, preparation; $FF ends it); `m65.peek`/`m65.poke` read and write the frozen program there (`remotesd.FreezeSlot`) |
| $12 mount | D81 path from the root (`dir/dir/name`, max. 127 characters; changes into the directories, attaches there) | status |
| $13 cwd | get, or set from a path | status, drive, cluster |
| $14 text | colour, mode (0 = new line, 1 = replace the last one), up to 80 screen codes | header |
| $FF quit | optional byte: 1 = resume or stay | header, then the program the trigger interrupted continues (`$7A`), or a reset into MEGA65 mode; with 1, if `$7A` fails (a stock hypervisor, nothing frozen), the helper keeps serving, unlocked, as after $15 (helper version 19) |

It also answers IPv6 neighbor solicitations for its own address (without that, the computer
stops sending to the MEGA65 once its neighbor entry expires).

Frames are copied from the Ethernet buffer into RAM by DMA, checked (addresses, port, UDP
checksum with 32-bit `ADCQ` additions) and answered from a frame template set up by hello.
Sector data moves between the SD card buffer, the cache and the frames by DMA only. A protocol
violation (read during a write batch, a duplicate with different data, a failed read-back)
stops the helper with a message on its screen; the host then notices the silence.

## Network printer (`netprint.prg`, 836 bytes)

`m65.run` loads it to $1A00-$1D45 (bank 0, in $1800-$1EFF, which the user guide leaves to
machine code and which a reset doesn't clear) together with a BASIC 65 program, and sets START
flag bit 2. Not with `--no-tail`. C64 mode has its own driver, see
[C64 mode](#c64-mode-netprint64prg) below.

**What it is:** a printer on device 4 (byte $1A03) that sends what is printed to the PC
instead of the serial bus, so `OPEN 4,4:CMD 4` or `PRINT#4` work as with a real printer and
`m65.tail` shows the output live, without stopping the program. It takes over four KERNAL
vectors and passes everything else on: CHKOUT ($0320) selects device 4 without LISTEN (there
is nothing on the bus: DEVICE NOT PRESENT otherwise); CHROUT ($0326) collects the characters;
RETURN or 176 bytes send a datagram, and with secondary address 1 (`OPEN 4,4,1`, noted by CHKOUT)
it also passes the character to the KERNAL's screen output (tee); CLRCHN ($0322) sends what is left (`PRINT#4,"X";`) and
selects the screen; CLOSE ($031C) sends what is left and closes the file as a screen file (no
bus traffic). OPEN needs nothing: without a file name the KERNAL doesn't touch the bus. RUN/STOP
+ RESTORE sets the vectors back (the printer is gone until the next `m65.run`).

**Frames:** the Ethernet/IPv6/UDP header at $1D00 is built by m65fs (`NetPrint.java`): the PC's
MAC and link-local address on the interface it reaches the MEGA65 through, the MEGA65's taken
from its address (EUI-64), port 4510 to 4511, hop limit 255. Nobody has to answer neighbor
solicitations that way (the MEGA65 can't while a program runs). The MEGA65 fills in the
lengths and the UDP checksum (ADCQ, as the helper), copies the frame into the TX buffer and
sends it; if the controller isn't ready within about 65,000 tries the datagram is dropped.
Payload: `mprt`, a sequence number (16 bits, big-endian, 0 after each install; `m65.tail`
reports gaps) and the PETSCII bytes as printed. Interrupts are off while a datagram is sent;
it costs less than writing the line to the screen (the fractal benchmark: 0.858 s on device 4,
0.867 s on the screen).

### Screen mirror (`mirror0.prg` and `mirror.prg`)

Loaded with the BASIC 65 printer: `mirror0.a` to $1600-$19F9 in bank 0, `mirror.a` (1.4 KB) to
colour RAM at $FF84000 (BASIC 65's text modes use colour RAM from $FF80000 up to 4 KB; $FF81000
and up stayed untouched by BASIC 65 in all its screen and graphics modes, and Hyppo's
`ETHLOAD.M65` lies at $FF87E00). The printer's install calls the mirror's ($1619), which hooks
the interrupt ($0314) and CHROUT ($0326, in front of the printer's), and checks the ROM version
($20016: `V920423`). $1600 (`m_every`, set by `m65.run --mirror`) switches it on: a tick every
N-th interrupt. Counters follow (`mirror_defs.a`): ticks, datagrams, errors, postponed, skipped,
ROM known, ticks from CHROUT.

**A tick** maps colour RAM at $4000-$7FFF (MAPLO MB $FF, offset $80000, blocks 2-3) and runs
`mirror.a`; the loops over the screen bytes stay in bank 0 (code in colour RAM runs 2.4 times
slower). The map is put back to BASIC's from the KERNAL's table at $0110, so a tick runs only
while bit 0 of $1104 says BASIC's map is in place (the KERNAL's own test; it is clear while
machine code started with SYS runs); a hypervisor trap to read the map costs 3 ms. It reads the
geometry from the VIC-IV ($D058 step, $D060 screen, $D064 colour pointer, $D07B rows - 1); a change
sends every row. Each row gets a 32-bit hash over its characters and colours, per dword q:
h = rol9(h) + (q xor h) (rotated by 8 by reading it one byte lower, then ROLQ; ADCQ), no
collision among 19,000 test rows. Rows whose hash differs from the one last sent are sent, at
most 8 per datagram, by DMA straight from screen and colour RAM into the TX buffer; the UDP
checksum adds only the rows sent (LDQ with Z offset). If the changed rows are the old ones
shifted by n (the n that matches most rows wins), a scroll message goes first. One row is sent
again per tick, in turn. The program's DMA list address ($D700-$D704) is saved and restored.

**Rate:** first, a tick takes the frames waiting in the Ethernet controller's receive buffers
(at most 4: `$D6E1` bit 5, then `$01`/`$03` to it, the frame at $FFDE800 after 2 length bytes,
as the transfer helper reads them; nothing else reads them while BASIC runs, the trigger and
the key frames are handled by the controller itself). A UDP datagram to port 4510 with the
payload `mirc`, N, N xor $FF (m65.mirror `--ticks`, to ff02::1) sets `M_RATE` ($FF84003, also
set by `m65.run --ticks` in mirror.prg): then m_every = (fps + N/2) / N, at least 1, with fps
50 or 60 from `$D06F` bit 7, counted from now. N = 0 sets `m_force`: this tick sends every row
(m65.mirror asks for it when it starts and after a lost datagram).

**Typing (`m65.run -i`):** m65fs loads the keys (PETSCII, each line ended by RETURN) into colour
RAM at $FF84800 (up to $FF87BFF) and their count into the control block (`m_keys`, $160E-$160F).
At each interrupt, before anything else, if keys are left and BASIC 65's keyboard buffer is
empty (count $D0), the hook copies up to 10 into the buffer at $02B0, reading them through a
32-bit pointer in the base page ($1EA0). That needs no MAP, so it types even while machine code
started with SYS runs. `m_keys` counts down to 0. The START ethlet doesn't type `RUN` then (its
flag bit 0 is clear).

**Torn scrolls:** BASIC 65's editor scrolls row by row ($E3C1 per row, DMA). With ROM V920423
a tick waits for the next interrupt (at most 4 times) while the interrupted PC or one of the two
return addresses above it lies in the editor's scroll code ($E311-$E42F, $EC3F-$EC77). Since a
program prints faster than 25 ticks a second can follow (a screenful between two ticks leaves no
overlap to tell a scroll by), CHROUT counts lines (RETURNs, and every 40 other characters) and
runs a tick itself 8 lines before a screenful.

**Datagrams** (port 4510 to 4512): the printer's Ethernet/IPv6 header at $1D00, then the UDP
header and `mir1`, sequence number, step, rows, first, count, top, bottom (big-endian, at
$1640). first < rows: count rows of screen codes follow, then their colours, and top/bottom
carry m_every and fps (0 from mirrors before them); first = $FF: rows top..bottom scroll by
count (signed, > 0 up). See `Mirror.java`.

### C64 mode (`netprint64.prg`)

In C64 mode $1A00 is BASIC program space, so `netprint64.a` lives at $10000 (bank 1: unused in
C64 mode and by the transfer helper, out of reach of C64 programs). It shares the sender
(`netsend.a`) with the BASIC 65 driver, assembled for $4000, and runs through a MAP window
($4000-$5FFF onto $10000-$11FFF: A = $C0, X = $40). Only an 85-byte stub stays in C64 memory,
at $02A7-$02FB (the C64 KERNAL and BASIC don't use $02A7-$02FF); the four vectors point into it.
For each call it stores A, X, Y, Z and the routine's number, maps the window (interrupts off),
calls `dispatch` ($4003), unmaps (C64 mode has no MAP), restores the registers and leaves
through a vector the driver set: back to the caller (`CLC`/`RTS`), on to the KERNAL's old
routine, or, for tee, to the KERNAL's screen output `$E716`. So no KERNAL code runs with the
window mapped. The driver reads the C64 KERNAL's variables with 16-bit addresses (its file
table is at $0259/$0263/$026D). Both drivers reach the Ethernet controller by its 28-bit
addresses ($FFD36E0-, $FFDE800-), so they work in any I/O personality and never write `$D02F`
(it can't be read back, so a switch couldn't be undone). They don't touch the CPU speed: at
1 MHz a line costs about 9 ms.

START's C64 cold start installs it right after RESTOR (which sets the vectors) and before CINT:
with flag bit 2 it maps the window, calls install ($4000: copies the stub, saves and sets the
vectors) and unmaps. That code, like the saved cartridge bytes, runs only before CINT clears
the screen, so it lies at $03F6-$041A, past the cassette buffer (which was full).

