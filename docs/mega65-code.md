# m65fs' MEGA65 code

Everything m65fs runs on the MEGA65 is its own 45GS02 assembly in `src/main/asm/`, built with
ACME 0.97 (`--cpu m65`) by `tools/build-blobs.sh` into
`src/main/resources/io/github/paw/m65fs/blobs/`:

* the **frame loop** and its requests (`hyppo/`), which serve the file tools in hypervisor
  mode while the program on the MEGA65 is paused ([below](#the-frame-loop-srcmainasmhyppo));
* the **reset** (`hyppo/start.a`): a hook into BASIC 65 and a trampoline that the host pokes
  into place at the end of a session to reset into MEGA65 or C64 mode or to jump to a program
  (`m65.run`, `m65.reset`; [below](#reset-and-jump-srcmainasmhyppostarta));
* the **network printer** and the **screen mirror** (`m65.tail`, `m65.mirror`);
* the C64 disk boot loader `c64boot.prg`.

Java side: `hyppo.Blob` (code and label files), `hyppo.Frames`, `hyppo.HyppoSession`,
`hyppo.Starter` (the reset). Nothing goes through `ETHLOAD.M65` any more: m65fs once had its
own ethlets for it (ECHO, LOAD, START); the frame loop took their place.

## Reset and jump (`src/main/asm/hyppo/start.a`)

Not a request: `hyppo.Starter` takes its pieces from the blob (label file `hyppo_start.lbl`),
pokes them into place and ends the session with the program's registers set to the
trampoline, so the CPU leaves hypervisor mode there. Before, in the same session, the launcher
(`launch.Mega65Launcher`) does with its own requests what else a start needs, each answered when
done: in MEGA65 mode it detaches the disk images (`$4A` with X = `$83`, as `MOUNT` without
arguments), attaches the image to mount (setname `$2E`, attach `$40`, in the hypervisor's
working directory: `m65.run` of a disk and `m65.run --mount` set it to the image's directory),
loads the program and the network printer. So nothing on the MEGA65 is still at work when the
session ends, and the next trigger can come at once.

1. For a reset, `Starter` resets VIC-IV registers the ROMs leave alone ($D070, $D076, $D07A)
   and sets PAL/NTSC ($D06F bit 7), all through DMA at $FFD3xxx.
2. Puts the trampoline into page 3 ($0334) and sets the registers: PC $0334, MAP cleared, SP
   $01FF with 8-bit stack, interrupts off, CPU port $3F. The trampoline clears the MAP megabytes,
   sets the C64 CPU speed and C64 I/O, then `JMP ($FFFC)` (MEGA65 mode), `JMP ($FFF6)` (C64
   mode) or `JMP` to the jump address.

Parameters (5 bytes, at `h_params` / `c_params`): flags (bit 0 RUN, bit 2 install the network
printer, see [Network printer](#network-printer-netprintprg-836-bytes)), video, pad, end address
of the BASIC program at $2001 / $0801 (LE16, 0 = none).

**C64 mode, getting control back:** a CBM80 cartridge signature in RAM at $8000 makes the C64
KERNAL's reset jump to our code in the cassette buffer (`c64_cold`). It gives $8000–$8008 back
(saved by `Starter`), does the KERNAL and BASIC cold start itself without the RAM test (which
would clear page 3 and write into RAM at $A000), restores the first line link that NEW clears,
sets the end pointer ($2D/$2E), LINKPRG, CLR, device 8, types RUN and enters READY. The ROM is
not touched. `Starter` also sets $D06A to 0 (the character set bank, which the C64 KERNAL
doesn't set).

**MEGA65 mode, getting control back:** BASIC 65's interrupt handler starts with `JMP` at
$32006 (ROM, mapped at $2006). `Starter` points it at a hook in a free ROM page ($2C700, mapped
at $C700 with $D030 bit 5), with the program's first bytes and the cartridge byte at $8004 in
it (and clears that byte); DMA in hypervisor mode writes the ROM in spite of its write
protection. The first interrupt restores all of it, sets the end pointer ($82/$83), types RUN
and continues with BASIC's handler. If the ROM still points at the hook (an attempt whose hook
never ran), the handler address saved then (at $2C7F0) is kept instead of saving the hook's own
address. Works with a disk attached, too. With flag bit 2 the hook also calls the network
printer's install routine ($1A04), after BASIC has set its KERNAL vectors. Then it leaves the
ROM as it was: it copies a short, position-independent tail into free stack space (48 bytes
below the stack pointer, which it checks is in page 1 with room) and jumps there; the tail fills
the hook's page with $FF again (one DMA job, ROM write-enabled for it through the hypervisor,
`$D641`), write-protects the ROM and continues with BASIC's handler. So `m65.rom`'s CRC32 of
the running ROM matches the file.

## The frame loop (`src/main/asm/hyppo/`)

For the file tools, `m65.peek`, `m65.poke` and `m65.petsciishot`. It needs the Ethernet
run-and-continue trap (mega65-core branch `794-etherload-run-and-continue-mode`, FPGA and Hyppo,
commit 4df24cd): the controller holds a trigger frame (the keyboard magic at frame offset 100)
until it is complete, forces it into the RX window and suspends RX until it is acknowledged
(`$02` to `$D6E4`). Hyppo's `ethernet_remote_trap` maps $FFDE000–$FFDFFFF at $6000 and, if the
byte at frame offset 112 (payload offset $30) is $A9, calls it with `JSR $6870` in hypervisor
mode. The interrupted program is not touched: its registers and memory map wait in the CPU's
shadow registers ($D640–$D652), and leaving hypervisor mode (`STA $D67F`) continues it exactly
where it was. (Without code at offset 112 Hyppo takes the classic path: `ETHLOAD.M65`.)

**Trigger payload** (`Frames.trigger`):

| Offset | Contents |
|---|---|
| $07–$15 | call.a's stub, the bytes the CPU runs when a DOS call ends ([DOS calls](#dos-calls)) |
| $24–$2F | the keyboard magic `$65 "GSKEYCODE" $00 $80` |
| $30 | the bootstrap (loop.a) |
| $BA–$BF | call.a's vectors (NMI, RESET, IRQ: all `RTI`) |
| $C0 | the "ready" reply: Ethernet, IPv6 and UDP headers and a tag (64 bytes) |
| $100 | the loop's copy (loop.a, 92 bytes), with the MAC address of the MEGA65 the trigger is for at $10D |

**Several MEGA65s on one network.** Triggers and requests go to ff02::1, so every MEGA65 on the
link sees them; each one carries the MAC address of the MEGA65 it is for. The bootstrap
compares the MAC in the loop's copy with the MAC registers ($D6E9–$D6EE); a MEGA65 the trigger
is not for acknowledges it and leaves hypervisor mode at once (`away` in the loop's copy: the
acknowledge takes the RX window, and the bootstrap with it), its program paused for
microseconds. A request carries the MAC after its first five bytes, and the loop compares it
with its own.

**Bootstrap** (at $6870): copies the loop to $BE00, the bottom of Hyppo's stack page (the CPU sets
SP to $BEFF on every hypervisor entry, so the page's low part is free while we stay in
hypervisor mode, and nothing of the program is touched); saves the border colour at $BE5F and
sets it grey; copies the "ready" reply into the TX buffer (the RX window, and with it the
trigger, is gone after the acknowledge) and jumps to the loop, whose first instructions
acknowledge the hyperrupt and send "ready". The host sends its first request only after that:
a request arriving while the trigger is still being handled crashed the machine.

**Loop** ($BE00–$BE5B): waits for a frame (`$D6E1` bit 5), pops it (a rising edge of bit 1;
the program's RX/TX interrupt enables, bits 7 and 6, are kept) and calls `JSR $6840` if the UDP
payload starts with the request magic `A9 D6 5B 80 06`, the MAC address, `A3 00` (`LDA #$D6` /
`TAB` / `BRA` over the MAC / `LDZ #0`, the loop's own first eleven bytes: every request starts
with B = $D6, so `$D6E1` is `$E1`, and only requests for this MEGA65 match). After about 4 s
without a request (256 × 65536 polls; a frame that is not a request counts 256: a trigger
reaching the running loop stays "waiting" until the loop leaves) it lets the program continue:
an SD controller reset first if a multi-block write is open (MULTI), the border back,
`STA $D67F`.

**Memory:** $BE00–$BE5F belongs to the loop ($BE5E: MULTI, $BE5F: the saved border colour);
requests use $BE60 and up (the layout is in `request.a`: wrsec.a's LAST at $BE68 and qspi.a's at $BE78 have to survive
from one request to the next), the stack is above.

**Requests.** The requests go to ff02::1 port 4510 (the MEGA65 doesn't answer neighbor
solicitations while it is paused), so it can't answer by swapping addresses: the host puts the
complete reply header into the request (with the UDP checksum when it knows the reply's data,
otherwise the sum over headers and tag), followed by a 2-byte tag of its choice that becomes
the reply's first payload bytes; the reply to a repeated request can be told from a late one.
The fields follow the code; their offsets come from ACME's label files (`Blob.offset`).

| Request | Fields | Reply |
|---|---|---|
| peek.a | address (28 bit), count − 1 | exactly those bytes: a read of an I/O register can change it. Z counts down, never across a 64 KB bank (`[ptr],Z` carries only into the pointer's low 16 bits); the checksum is summed on the way |
| poke.a | address, count, data (up to 1200 bytes, within a 64 KB bank) | the tag; the data is copied by in-line DMA from the frame |
| rdsec.a | first sector, count (1..255) | one reply per sector, tag + k: DMA from the SD buffer into the frame, the checksum with `ADCQ` over the buffer mapped at $DE00 (base page $DE, $DF); the next sector is read meanwhile, from right after the DMA. No reply if the buffer can't be mapped (colour RAM at $DC00, C64 I/O; then no read of $DE00 either, which may be a cartridge's I/O): the host falls back to sdcmd + peek |
| wrsec.a | sector, command (`$03` single; `$04`/`$05`/`$06` first, middle, last block of a multi-block write), write number, 512 bytes | the controller's status as [s, 0, ~s, $FF] (the two words add up to $FFFF whatever s is, so the host knows the checksum); a request with the number of the last write is answered again, not written again (in a multi-block write every block goes to the next sector). MULTI is set by `$04` and cleared by `$03`/`$06`: a session that finds it set resets the SD controller |
| qspi.a | byte address, command (`$62` verify, `$63` program, `$6A` erase 256K), command number, 512 bytes | `$D680` and `$D6C1` as [s, e, ~s, ~e], after a few ms at most (an erase is then still busy: the host polls `$D680`); a request with the number of the last command is answered again, not done again |
| flsd.a | flash byte address, first SD sector, count (1-255), multi | [k, e, ~k, ~e]: blocks done, error (0 none; 1/2 flash read timeout/error, 3/4 SD write timeout/error); each block read from the flash, DMAed into the SD buffer and written (one multi-block write if multi; MULTI as in wrsec.a), so a core goes onto the card without crossing the network; a repeat writes the same data again, no number needed |
| sdcmd.a | sector, two commands for `$D680` | the tag, once the controller is idle (SD reset: `$00`, `$01`) |
| regs.a | bytes for the shadow registers from $D640 | the tag |
| call.a | | leaves hypervisor mode: [DOS calls](#dos-calls), and the end of a session |
| echo.a | | the request (a test) |

**DMA list address order:** a write to `$D702` (the list's bank) clears the megabyte bits that
`$D704` set. Write `$D702` first, then `$D704`, then `$D701`, then `$D705` (starts an enhanced
job). The other order runs the job from megabyte 0, and nothing tells you.

**Card to card on the machine: tried, not faster.** A request that read sectors into attic RAM
and wrote them back with one multi-block write copied 6 MB in 12.8 s; through the PC (rdsec +
wrsec) it takes 11.6 s. The SD controller reads one sector per command (about 0.6 ms each, no
multi-block read), and rdsec overlaps the next read with sending. Only a multi-block read in
`sdcardio.vhdl` would make it faster. (flsd is fast because only the card writes there.)

### DOS calls

The host writes the shadow registers (regs.a): A = the call, X, Y, Z, PC = the stub ($6847),
MAPLO $FFDE000 at $6000 (the stub runs from the RX window), MAPHI with $FFFA on call.a's vectors in
the frame, megabytes $FF, CPU port with I/O, I set, MEGA65 I/O personality. call.a copies a
prepared "done" reply into the TX buffer and leaves hypervisor mode. The stub: `STA $D640` (the
DOS trap), `CLV` (the CPU skips the instruction after it), send "done", spin. The trigger
carries the stub's bytes at the same offsets, so the CPU keeps running the same code when the
next frame (the trigger) lands in the RX window. The host triggers only after "done" (a trigger
while the CPU is in the trap blocks RX until a reset), reads the results from the shadow
registers and writes the program's back. setname's name goes into program RAM at $5F00 (the
hypervisor reads it from the caller's memory, and the RX window shows nothing of the call frame
beyond the stub then), saved before the first setname and restored at the end.

### Status line

A session longer than 0.3 s shows a line in the program's top screen row (`StatusLine`): no MEGA65
code, only peek and poke between sector transfers (never inside a multi-block write). The row's
address, step and colours come from $D058-$D06A; only plain text modes with a ROM character set
($D011, $D016, $D031, $D054, $D068-$D06A). Red on black, though $D021 is the whole screen's: cells
with bold + reverse take text and background from the alternate palette, so $D070 gets an unused
bank as that, with colours $12 (red) and $D021's (black) changed there and restored afterwards.
Needs $D031 ATTR and $D030 PAL; else plain red on a black screen, or reversed white. $D01E/$D01F are never read (a read clears them). The
loop's watchdog exit doesn't know about it and leaves it on the screen.

### End of a session

The host restores the status line's row, the SD buffer ($FFD6E00), the sector number ($D681–$D684), the buffer mapping
($D680 bit 3; `$82` unmaps), the name buffer and the shadow registers, then sends call.a with
the program's PC: the program continues. Ctrl-C does the same (a shutdown hook; a multi-block
write is ended with the next sector as its last block first).

### Lessons (each of these froze the machine once)

1. Peek must read exactly the bytes asked for (I/O reads have side effects).
2. `[ptr],Z` adds Z only to the pointer's low 16 bits: never cross a 64 KB bank.
3. Summing with Z counting down, the end-around carry goes into the low byte first (a wrong
   checksum is dropped silently by the NIC; `Udp6InCsumErrors` stays 0).
4. At DOS call time the RX window doesn't show the call frame beyond the stub.
5. Never trigger while the CPU is in a DOS trap.
6. `CLV` after `STA $D640`: the CPU skips the instruction after it.
7. No request before "ready": not even 30 µs after the trigger.
8. Frames that are not requests must count down the watchdog, or a second trigger keeps the
   loop (and the machine) in hypervisor mode for good.
9. An answer must mean "done". The START ethlet of old answered first and then detached,
   attached and reset; a trigger right after its answer left the ROM half started about every
   other time (measured on an R6; 250 ms later never). The reset now ends a session whose
   requests are all answered.

## Network printer (`netprint.prg`, 836 bytes)

`m65.run` loads it to $1A00-$1D45 (bank 0, in $1800-$1EFF, which the user guide leaves to
machine code and which a reset doesn't clear) together with a BASIC 65 program, and sets the reset's
flag bit 2. Not with `--no-tail`. C64 mode has its own driver, see
[C64 mode](#c64-mode-netprint64prg) below.

**What it is:** a printer on device 4 (byte $1A03) that sends what is printed to the PC
instead of the serial bus, so `OPEN 4,4:CMD 4` or `PRINT#4` work as with a real printer and
`m65.tail` shows the output live, without stopping the program. It takes over four KERNAL
vectors and passes everything else on: CHKOUT ($0320) selects device 4 without LISTEN (there
is nothing on the bus: DEVICE NOT PRESENT otherwise); CHROUT ($0326) collects the characters
(and returns N and Z from the character, as the KERNAL's does: BASIC's TAB, SPC and comma
spacing loops branch on them);
RETURN or 176 bytes send a datagram, and with secondary address 1 (`OPEN 4,4,1`, noted by CHKOUT)
it also passes the character to the KERNAL's screen output (tee); CLRCHN ($0322) sends what is left (`PRINT#4,"X";`) and
selects the screen; CLOSE ($031C) sends what is left and closes the file as a screen file (no
bus traffic). OPEN needs nothing: without a file name the KERNAL doesn't touch the bus. RUN/STOP
+ RESTORE sets the vectors back (the printer is gone until the next `m65.run`).

**Screen capture (for m65.cmd):** with bit 7 of `$1E24` set, CHROUT also collects what goes to
the screen (output device 3) before passing it on, so it goes out as datagrams as well. m65.cmd
sets it while a command runs and clears it at READY; RUN's CLR closes files but leaves the
vectors alone, so a program's output is seen too. install leaves it (m65.cmd may set it before install runs); m65fs clears it when it loads the code. `"np"`, 2, 0 at `$1CFC`
(just before the frame) marks a printer that has it. Version 3 also tracks the editor's text
colour (`_color`, `$F1`): when it differs from `$1E25` at the next character, the colour code
for it is collected first, since LIST highlights keywords by setting `$F1` directly (m65.cmd
puts the current colour into `$1E25` when it starts capturing).

netprint64 (C64 mode) has the same screen capture: bit 7 of `$5052C` (its variables, behind the
window), version mark `"np"`, 2, 0 at `$503FC`; the GO64 KERNAL sends a line feed after each
RETURN, which m65.cmd leaves out.

**Frames:** the Ethernet/IPv6/UDP header at $1D00 is built by m65fs (`NetPrint.java`): the PC's
MAC and link-local address on the interface it reaches the MEGA65 through, the MEGA65's taken
from its address (EUI-64), port 4510 to 4511, hop limit 255. Nobody has to answer neighbor
solicitations that way (the MEGA65 can't while a program runs). The MEGA65 fills in the
lengths and the UDP checksum (ADCQ), copies the frame into the TX buffer and
sends it; if the controller isn't ready within about 65,000 tries the datagram is dropped.
Payload: `mprt`, a sequence number (16 bits, big-endian, 0 after each install; `m65.tail`
reports gaps) and the PETSCII bytes as printed.

**Signals (version 5, both printers):** while m65.cmd captures, the printer also sends `mprs`,
the sequence number (the same counter) and one byte: `b` (busy) when OPEN ($031A), LOAD ($0330)
or SAVE ($0332) go to a device on the serial bus (FA 4-30, not the printer itself), before the
first byte goes over the bus; `w` (waiting) when BASIN ($0324) reads a new line from the
keyboard (DFLTN 0, CRSW 0: READY or INPUT). Each only when it differs from the last one (`$1E26`,
`$50537`; m65.cmd clears it when it starts capturing). Between `b` and `w` m65.cmd doesn't trap
into the hypervisor to look for READY: a trap stops the CPU for a moment, and during an IEC
transfer the drive clocks its bits out without waiting, so bits get lost and drive and MEGA65
wait for each other forever (seen with a 1571: `DIR` hung at PC $CA4A, the drive spinning, and the
next reset hung in ACPTR until the drive was switched off and on). BASIC 65's LOAD goes past
OPEN (`nload` opens with `openi`, then TALK/ACPTR, or a burst load), so LOAD and SAVE have
hooks of their own. Code that drives the bus itself (TALK/ACPTR directly, fast loaders) goes
unnoticed: `: REM NOWAIT` for that. The install routines live in the frame's payload (they run
once after each load of the code, before the first datagram overwrites them), which leaves the
room for the hooks. Interrupts are off while a datagram is sent;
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
as the frame loop reads them; nothing else reads them while BASIC runs, the trigger and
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
started with SYS runs. `m_keys` counts down to 0. The reset doesn't type `RUN` then (its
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

In C64 mode $1A00 is BASIC program space, so `netprint64.a` lives at $50000 (bank 5: unused in
C64 mode, out of reach of C64 programs; not bank 1, where the internal DOS keeps its state, the
internal drives' unit numbers at $10113/$10114: the GO64 KERNAL calls the C65 KERNAL for disk
access, and with that state overwritten drive 8 went to the IEC bus). It shares the sender
(`netsend.a`) with the BASIC 65 driver, assembled for $4000, and runs through a MAP window
($4000-$5FFF onto $50000-$51FFF: A = $C0, X = $44). Only an 85-byte stub stays in C64 memory,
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

The reset's C64 cold start installs it right after RESTOR (which sets the vectors) and before CINT:
with flag bit 2 it maps the window, calls install ($4000: copies the stub, saves and sets the
vectors) and unmaps. That code, like the saved cartridge bytes, runs only before CINT clears
the screen, so it lies at $03F6-$041A, past the cassette buffer (which was full).

