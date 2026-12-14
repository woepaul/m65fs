---
name: m65fs
description: Work with a MEGA65 computer over Ethernet using the m65 tools (m65.ls, m65.cp, m65.run, ...) and the m65fs library. Use them to list, copy (single files or whole directory trees, in either direction), move, delete and inspect files on the MEGA65's SD card; to change the working directory it shares with BASIC (m65.cd, m65.pwd); to push a D81 disk image and boot its first program in MEGA65 or C64 (GO64) mode; to load and run a PRG file; to reset the machine or mount a disk; to read memory; and to find and fix fragmented files. Also works on SD card image files. Use it whenever a request involves a MEGA65, its SD card, D81/PRG files for it, mega65_ftp or etherload.
---

# m65fs: MEGA65 over Ethernet

m65fs talks to the MEGA65 over Ethernet from pure Java, with its own small 45GS02 programs on
the MEGA65 side (nothing to install there). All FAT32 handling runs on this computer, and
**files are always written to the card contiguously** (some MEGA65 cores and the hypervisor
cannot use fragmented files).

## The tools

The m65 tools follow the Unix core utilities: `m65.ls`, `m65.tree`, `m65.cd`, `m65.pwd`,
`m65.cp`, `m65.mv`, `m65.rm`, `m65.mkdir`, `m65.touch`, `m65.cat`, `m65.stat`, `m65.df`, plus `m65.boot`, `m65.flash`,
`m65.run`, `m65.reset`, `m65.mount`, `m65.peek`, `m65.poke`, `m65.resume`, `m65.petsciishot`, `m65.cmd`, `m65.tail`, `m65.mirror`, `m65.discover`, `m65.defrag` and `m65.dsplit`. Each takes `--help`; `m65 help`
lists all of them.

**Finding them:** use `m65.ls` etc. if they are on the PATH (`command -v m65.ls`). Otherwise
use the copies in the project's `bin/` directory, `PROJECT/bin/m65.ls` etc., where `PROJECT`
is the directory three levels above this file. They run the native binary when it is built
(`tools/build-native.sh`, GraalVM) and otherwise the jar on Java 25+, building it on first
use. `tools/install.sh` installs native tools into `~/.local/bin`; prebuilt binaries for Linux,
macOS and Windows are on the project's GitHub releases page: unpack, then `./m65 install`
(Windows: `.\m65.exe install`) copies the binary to `~/.local/bin` (Windows:
`%LOCALAPPDATA%\Programs\m65`), creates the `m65.*` commands there (on Windows `m65.ls.exe`
etc.) and bash tab completion, and prints the line that puts the directory on the PATH if
needed; `m65 uninstall` removes it all again. `m65 --version` prints the version.

**Card paths:** a path on the MEGA65's card **always starts with `m65:`**: `m65:/PATH`, or
`m65:PATH` relative to the working directory (like scp's `host:path`). **A plain path is local,
in every tool** (`m65.ls ./x.d64:/` lists a local disk image, `m65.rm file` deletes a local
file!). Alone, `m65.ls` and `m65.tree` show the card's working directory; `m65.cd` reads plain paths
as card paths (`m65.cd /GAMES`); `m65.defrag` only takes card paths; `m65.mount`, `m65.run IMAGE`
and `m65.run --mount` copy a local image to `/M65MOUNT.D81` (`.D64`, ...) first, a temporary copy
the next one overwrites. `m65.mount -u` detaches both drives' images (as MOUNT without arguments), removes those copies and clears BASIC 65's sticky mount (ROM 920423; a missing remembered image gives `?FILE NOT FOUND ERROR` after each reset). Paths compare case-insensitively like
FAT (`m65:/GAMES/x.d81` = `m65:/games/X.D81`); long names are supported.

**Inside PC hard disk and floppy images:** `IMAGE.img:/PATH` / `IMAGE.hdd:/PATH` (FAT32/16/12, e.g. the
z486 core's `m65:/z486/hdd.img:/`) work with ls, cat, cp, mkdir, rm, mv; read and written in place
(gigabyte images are fine, nothing is copied); they nest (`hdd.img:/GAMES/X.D81:/FILE`, a floppy or hard disk image inside a hard disk image).

**Inside disk images:** `IMAGE.d81:/PATH` (also `.d64`, `.d71`, PET `.d80`, `.d82`) is a path inside a disk image,
on the card (`m65:/GAMES/x.d81:/intro`) or local
(`./x.d64:/readme` with `m65.cp`). Works with `ls` (`-l`: size, blocks, type), `cat` (`-p`, `-b`),
`stat`, `cp` (in, out, between images), `mv` (rename inside an image), `rm`, `touch`, and
`m65.run m65:/x.d81:/PROGRAM` (start that program instead of the first). Names are PETSCII
shown in lower case like VICE's c1541 (`GAME` on the disk is `game`); case matters. A name
ending in `_s`, `_p`, `_u`, `_d` sets the type of a new file (SEQ, PRG, USR, DEL; default PRG):
`m65.cp notes.txt m65:/x.d81:/notes_s` creates SEQ `notes`. Any other `_` in a name is refused.
Copied into an image's *directory*, PC names become CBM names automatically (`.prg`/`.seq`/`.usr`
extension as type, lower case, `_` as `←`, cut to 16 characters, `#2` on a collision within the
copy); a name given explicitly must already fit (1-16 characters, else an error).
`IMAGE:/__HEADER__` (not listed) is the disk's name, ID and DOS type, one per line:
`m65.cat m65:/x.d81:/__HEADER__` shows them, `m65.cp header.txt m65:/x.d81:/__HEADER__` changes
them (name cut to 16 characters, ID and DOS type 2 characters each).
Colours: on a terminal `m65.ls`, `m65.stat`, `m65.df` and `m65.cat -p/-P` show PETSCII colour codes as ANSI colours
and reverse as reverse (`--color` / `--no-color`; off when piped or with `NO_COLOR`). Piped (as in your tool
calls) names keep control codes as U+E000 + byte, which work as arguments again; pass `--color` only to show the
user coloured output.
`DIR/__ENTRY_SEQUENCE__` (not listed, every folder of an image) is the directory order: the names, one per
line; `m65.cp` it back with the same names in another order to reorder the directory (files, chain and BAM
stay; a name missing, extra or unknown is an error).
In a D81, `m65.mkdir m65:/x.d81:/tools` makes a subdirectory (a 1581 partition with a fixed
size: 400 blocks, or `-s BLOCKS`, rounded up to whole tracks of 40); files go in and out of it like elsewhere, `m65.rm -r` removes it.
D64 and D71 have no subdirectories.

**Wildcards in card paths:** `*`, `?` and `[…]` work in card paths in `ls`, `cp`, `mv`, `rm`,
`cat` and `stat`; the tools expand them themselves (case-sensitive, sorted), since bash only
expands local paths (`m65.cp 'm65:/c128/roms/*' ./roms/`, `m65.rm 'm65:/GAMES/*.bak'`). A
pattern that matches nothing is reported as missing. Check what a pattern matches with
`m65.ls -d 'PATTERN'` before `m65.rm` or `m65.mv`.

**Working directory:** relative card paths (`m65:GAMES`, `m65:` alone) start from the
working directory, which `m65.cd m65:DIR` changes and `m65.pwd` prints. The MEGA65 itself keeps it,
so it lasts from one tool to the next and is the same one as `CHDIR "DIR",U12` in BASIC: what
the user chose in BASIC is where relative paths start. This needs MEGA65 core development
build 179 or later (https://builder.mega65.org/job/mega65-core/job/development/179/); with an older core, and for `M65_IMAGE`, the working directory is
always `/` and `m65.cd` fails. **Use absolute paths in scripts** unless the user works with a working
directory on purpose; run `m65.pwd` first when a relative path matters.

**Environment:**

| Variable | Meaning |
|---|---|
| `M65_TARGET=fe80::…%eth0` | Address of the MEGA65 (default: remembered in `~/.cache/m65fs/target` from the last discovery, which prefers wired interfaces) |
| `M65_IMAGE=card.img` | Work on an SD card image file instead of a MEGA65 (file tools only) |
| `M65_PROGRESS=0` / `1` | Progress of large transfers (`m65.cp -v`, `m65.run` of a disk, `m65.defrag --fix`), `[ 12%] (8 min)` with the estimated time left after the first 5 s: by default shown only on a terminal; `0` never, `1` always |
| `M65_RESUME=1` (old name `M65_RESET`) | Quit after each file tool: the MEGA65 continues the program the trigger interrupted (hypervisor that freezes on the trigger) or resets. By default it keeps showing the transfer screen until `m65.resume`, `m65.reset`, `m65.run` or RUN/STOP. `m65.peek`, `m65.poke` and `m65.petsciishot` continue a frozen program by default, or keep the transfer screen if nothing frozen can continue (stock hypervisor); `M65_RESUME=0` keeps the transfer screen after peek/poke for a fast series (`m65.resume` ends it) |
| `M65_FORCE=1` | Take the MEGA65 over even if it is busy with another command or reserved for another computer. Only when the user asks for it |

Exit status: 0 = ok, 1 = error, with the message on stderr in coreutils style
(`m65.cp: cannot stat 'm65:/x': No such file or directory`). For `m65.defrag`: 0 = clean,
1 = fragmented files remain, 2 = error.

## Before the first command

The MEGA65 must be in **remote mode**: DIP switch 2 on **and** SHIFT+£ after every power-up or
reset (the DIP switch alone only allows it; the power LED blinks green and yellow once it is on). Check with `m65.discover`. If nothing is found, ask the user
to enable remote mode. Don't retry in a loop: SHIFT+£ is lost on every power cycle or reset
button press. The core needs the run-and-continue trap (README, "Requirements on the MEGA65"),
and the computer needs IPv6 on the same network segment.

## Files

| Tool | Does | Changes the card |
|---|---|---|
| `m65.ls [-lRd] [--dir-like] [PATH…]` | Names (alone: the card's working directory; plain paths: local); `-l` adds type, size, time and `[fragmented]`; `-R` recursive with `DIR:` headers; `--dir-like` in a disk image: as `DIR`, its header on top, directory order, blocks free below | no |
| `m65.tree [-d] [-L LEVEL] [DIR]` | Tree view like tree(1): sizes and dates of files, total size and file count of each directory, `[fragmented]` marks, and a summary line (with free space for `/`). `-d` directories only, `-L` depth: reads only the levels shown (fast), so directories cut off by it show no totals and the summary says `(to level N)`. A whole card takes about 5 s | no |
| `m65.cd [DIR]` | Change the working directory (the root without DIR; `m65:` optional); the same as `CHDIR "DIR",U12` in BASIC | no |
| `m65.pwd` | Print the working directory as a card path (`m65:/DIR`), ready to paste into other tools' arguments | no |
| `m65.cat [-pPb] FILE…` | Print files; PETSCII text (e.g. `TYPEME`) as readable text: `-p` lower/upper case set (text files), `-P` upper case/graphics set; `-b` lists a BASIC program as `LIST` shows it (dialect from the load address: C64, PET, C16/Plus/4, C128, MEGA65; `--basic=2|4|35|7|65` forces one) | no |
| `m65.stat PATH…` | Card files: size, times, 8.3 name, attributes, contiguous, start sector; in disk images: type, size, blocks, start; local files: type, size, time | no |
| `m65.df [--contiguous]` / `m65.df IMAGE…` / `m65.df DIR…` | The card: size, used and free; `--contiguous` adds the largest free run (reads the whole FAT, ~30 s). With disk images (card `m65:` or local, wildcards): a line each, `my games          \| mg \| 3d     3160 blocks free   PATH` (name padded to 16, lined up; reads header and BAM only, ~11 ms per image on the card). A PC disk image (`m65.df m65:/z486/hdd.img`, also a floppy `.img`) or a folder (on the card, `m65:/z486/`, or inside an image, `hdd.img:/GAMES`): its volume, `Volume  Type  Size  Used  Avail  PATH` (fat32/fat16/fat12; K below 10 MB) | no |
| `m65.cp [-rRnfpv] SOURCE… DEST` | Copy with **GNU cp semantics**, computer→card, card→computer or card→card. `-r` is needed for directories (whole trees); several sources need a directory DEST; **existing files are overwritten** unless `-n`; `-p` keeps modification times; SOURCE `-` = standard input (`zcat x.img.gz \| m65.cp - m65:/X.IMG`, DEST must name the file) | yes, if DEST is `m65:` |
| `m65.mv [-nfv] SOURCE… DEST` | Move or rename (on the card, in an image, or between computer and card: copy, then delete); overwrites unless `-n` | yes |
| `m65.rm [-rRfv] PATH…` | Delete; `-r` directories with contents, `-f` ignore missing; refuses `/`. **A plain path deletes a local file** | yes |
| `m65.mkdir [-pv] DIR…` | Create directories | yes |
| `m65.touch [-n NAME] [-i ID] FILE…` | Like touch: a new file is created empty, an existing one gets the current time. A **new** `*.d64`, `*.d71`, `*.d81`, `*.d80` or `*.d82` becomes an empty, formatted disk image (disk name "new disk", ID 00 unless `-n`/`-i`); an existing image is never reformatted. Card paths `m65:/PATH`, plain paths are local | yes, if `m65:` |
| `m65.defrag [--fix] [m65:DIR]` | List fragmented files on the card; `--fix` defragments them | only with `--fix` |
| `m65.dsplit [-rv] [-m MAX] [--dry-run] DIR…` | Moves the files of a directory with more than MAX (250) files into subdirectories by name (`0-C`, `D-G`, `Sa-Sd`, …; as few and as even as possible), for cores whose file browser loads only so many entries (C64 core: about 300 to 600). `-r`: every directory below DIR; `--dry-run`: only the plan. Card (`m65:/DIR`, `/DIR`) or a local directory that exists. Only directory entries change: quick | yes (not with `--dry-run`; local: no MEGA65) |

Files written to the card are always contiguous. An overwrite goes to free clusters first and
only then replaces the old file, so it needs free space of the file's size; if that doesn't fit
contiguously, `m65.cp` fails and the old file stays as it was. Ctrl-C during a copy or
`m65.defrag --fix` is safe: the old content stays, and the output says `interrupted` (the `-v`
line, or a message on stderr; defrag tells how many files it finished).

## Machine

| Tool | Does |
|---|---|
| `m65.flash CORE.cor SLOT` | Write a local core file into a flash slot, replacing what is there, and verify it; any slot but 0 (the factory core). Ask the user which slot, unless they said |
| `m65.boot SLOT` | Start the **core** in a flash slot (reloads the FPGA, ends what is running; a power cycle starts the default core). Disks are started with `m65.run` |
| `m65.listen` | Switch remote mode on (as SHIFT+£ at the machine; needs DIP switch 2 on; reaches every MEGA65 on the network), e.g. after a power cycle; `m65.boot` does it itself |
| `m65.iec --renumber OLD NEW` | Give the drive at unit OLD the number NEW (internal drive 0/1 or an IEC drive, whichever answers at OLD; also in C64 mode; `.iec` inside m65.cmd). Sends a command to the user's drive: only when asked |
| `m65.flash --copy FROM TO` | Copy the core in slot FROM into slot TO (replacing what is there; TO not 0) and verify it. Overwrites a core: only when asked, suggest `--save` of TO first |
| `m65.flash --erase SLOT` | Empty a slot (its header block erased; not 0). Only when asked; suggest `--save` first |
| `m65.flash --save SLOT FILE.cor` | The core in a slot (0 too) into a core file: local (CRC-checked; read-only on the machine) or `m65:PATH` on the card (copied on the MEGA65 itself, ~5 s for 6 MB; a directory: named after the core) |
| `m65.flash --list` | The cores in the flash slots (name, version, what each is booted for); read-only |
| `m65.discover` | Print the MEGA65's address and MAC address |
| `m65.rom [FILE...]` | Without FILE: the ROM the MEGA65 runs (kind, version, CRC32, read from RAM). With FILEs (local or `m65:`): what each ROM file is, from its content, not its name; read-only |
| `m65.reset --rom[=ROMFILE]` | Reset with another ROM (a 128 KiB file, local or `m65:`); it stays until power-on or the reset button. `--rom` alone: the card's `MEGA65.ROM` again. Ask before swapping the user's ROM |
| `m65.run [--reset] [--mode c64\|mega65] IMAGE.d81` | A **local** `.d81` is first copied to the card as `/M65MOUNT.D81` (a temporary copy the next local image overwrites; writes by the MEGA65 stay there); `m65:/DIR/IMAGE.D81` boots an image already on the card, from any directory. Mounts it and runs its first program in the BASIC waiting at READY (`--reset`: resets first, also needed when a program still runs). The mode follows the program's load address ($2001 = MEGA65, otherwise C64 mode as with `GO64`) unless `--mode` is given |
| `m65.run [--reset] [--mount IMAGE.D81] [--pal\|--ntsc] [--no-run] [--jump HEX] FILE.prg` | Load a local PRG straight into memory (nothing is written to the card) and start it: $0801 programs in C64 mode, $2001 programs in MEGA65 mode. **No reset unless `--reset`:** BASIC must wait at READY in the program's mode, which then LOADs and RUNs it (mounts, working directory and a loaded ROM stay); if a program runs or the mode differs, m65.run changes nothing and says `… doesn't wait at READY …` / `… waits at READY in C64 mode …`: run it again with `--reset`. `--reset` is needed only for `--pal`/`--ntsc` and `--jump` with `--mode`; the network printer on device 4 and `--mirror` are installed without a reset too (a printer loaded before is kept). `-i LINES` (MEGA65 mode) types into the waiting BASIC without a reset, any length, and returns when all keys are in BASIC's buffer (it gives up if BASIC reads no key for 30 s). Machine code at other addresses needs `--jump`. `--mount` attaches a disk image (D81, D71, D64) as drive 8 for the program's data: from the card (any directory, `m65:/DIR/IMAGE`) or from this computer (copied to `/M65MOUNT.D81`/`.D64`/... first, as by `m65.mount`). The program itself is always a local file (a program inside a D81: `m65.run m65:/DIR/IMAGE.D81:/PROGRAM`). BASIC programs of other machines are moved as `LOAD` does: C128 ($1C01) and C16/Plus/4 ($1001) to $2001 in MEGA65 mode (C128-only commands such as `GRAPHIC 5` fail there), PET ($0401) to $0801 in C64 mode. `--mode c64|mega65` overrides the load address (BASIC moved as `LOAD` does); with `--jump` it resets into the mode first and starts the code by a `SYS` line (`0 SYS addr` / `0 BANK0:SYS addr`; in MEGA65 mode the code must be below $C000), without `--mode` `--jump` starts it with no reset. Checking results with `m65.peek` afterwards: the transfer helper itself uses memory around $4000-$7FFF, so put markers elsewhere (e.g. $C000 in C64 mode, $2180 in MEGA65 mode). A `.bas` file (BASIC text, as `m65.cat -b` lists it) is tokenized first: BASIC 65 in MEGA65 mode, `--basic=2` C64 BASIC in C64 mode, `--lower` for text in the lower case set. Handy for checks on the machine: a program that prints or POKEs results, then `m65.petsciishot` / `m65.peek`, or prints them on device 4 for `m65.tail` (MEGA65 and C64 mode) (`--no-tail`: device 4 left alone). Note: in BASIC 65 `LIST` inside a program doesn't stop it (end with `:END`). To write a program *file* from text: `m65.cp --basic=2|4|35|7|65 [--lower] my.txt TARGET` (also `-` for stdin; in an image a target ending in `.prg` loses it; a syntax error writes nothing) |
| `m65.reset [--mode mega65\|c64] [--pal\|--ntsc]` | Reset. A MEGA65-mode reset (the default) also **detaches drive 0** and leaves the transfer screen; while an `m65.mirror` runs on this computer it loads the screen mirror again (as `m65.run --mirror`), so the mirror keeps showing the screen. Screen mirror rate: `m65.run --ticks=N` (1-60 a second, default 25, implies `--mirror`), `m65.mirror --ticks=N` changes it live |
| `m65.mount m65:/DIR/IMAGE.D81` | Attach a D81 from the card as drive 0, from any directory (only card paths) |
| `m65.peek ADDRESS_HEX [COUNT]` | Hex dump of the interrupted program's memory (COUNT bytes, default 16: decimal, or hex as `$100`/`0x100`; 28-bit address, e.g. `m65.peek ffd3629 1` = model ID): with a hypervisor that freezes on the trigger from freeze slot 0 wherever it holds the address (RAM, colour RAM, VIC-IV and palette registers), otherwise live; then the program continues (stock hypervisor: the transfer screen stays) |
| `m65.poke ADDRESS_HEX BYTE_HEX...` | Write bytes into the interrupted program's memory (28-bit address like `m65.peek`: `ffd3021` is the VIC's background register, `d021` would be RAM): with a hypervisor that freezes on the trigger into freeze slot 0, so the program continues with them; addresses the slot doesn't hold (most I/O) live, where the helper may overwrite them |
| `m65.resume` | Quit the transfer screen: the program the trigger froze continues (or a reset without one) |
| `m65.petsciishot [--color\|--no-color] [--upper\|--lower]` | The text screen as Unicode (C64 40x25, BASIC 65 80x25/40x25/80x50), ANSI colours on a terminal. Upper case unless `--lower` (the case can't be read). Afterwards, with a hypervisor that freezes on the trigger, the MEGA65 continues where it was (also mid-program); otherwise the transfer screen stays. "no screen saved" = a helper was already running (RUN/STOP on the MEGA65 first) |
| `m65.cmd [--color\|--no-color] [--upper\|--lower] [COMMAND...]` | A BASIC 65 command (or several) typed into the BASIC waiting at READY, no reset (in C64 mode/GO64: BASIC 2, 80 characters; detected per command); prints its output as it is printed and returns when BASIC is at READY again (about 0.5 s for a short one). The best way to ask the machine something: `m65.cmd 'print peek(53280)'`, `m65.cmd 'dir'`; also `m65.cmd run` for the program in memory (its output live, in colour with `--color`). The command is typed as is (up to 160 characters); the network printer's screen capture sends what BASIC prints to the screen; BASIC errors (`?SYNTAX ERROR`) on stderr with exit 1. Without COMMAND: one per line of stdin (on a terminal a line editor: history kept across sessions in ~/.local/state/m65fs/cmd_history (PgUp/PgDn search by prefix), `.history [N]` lists it, `.history -c` deletes it, a command ending in `: REM NOWAIT` is typed without waiting for READY (to start a program), `.ls m65:/` etc. runs any m65 tool but cmd/tail/mirror (dot commands are m65.cmd's own, never typed into BASIC; Tab completes them and the tools' arguments), `m65.cmd -f FILE` runs a script (stops at the first error, `#` comments, shebang `#!/usr/bin/env -S m65.cmd -f`), Tab completes keywords, in a string the previous output's strings such as DIR's names, Tab twice after a keyword shows its help). Case: the MEGA65's current case set (read each time; `--upper`/`--lower` override). Not seen: screen POKEs/DMA. An older printer is refused (`m65.reset` loads the current one). Ctrl+C (SIGINT) presses RUN/STOP on the MEGA65 too, so a stuck command stops (`timeout -s INT 10 m65.cmd ...` in scripts). Not while `m65.tail` runs (same UDP port) |
| `m65.tail [--color\|--no-color] [--upper\|--lower]` | Live output of a program started by `m65.run` (BASIC 65 or, `--basic=2`/$0801, C64 BASIC): whatever it prints on device 4 (`OPEN 4,4:CMD 4` for all output, instead of the screen; `OPEN 4,4,1:CMD 4` for the screen as well; or `PRINT#4,...`), a UDP datagram per line, while the program keeps running (no freeze, no scrolled-away lines, faster than the screen). Runs until killed: in a script `timeout 30 m65.tail > out.txt &` before `m65.run`, then read the file. Lost datagrams are reported on stderr. Not for screen POKEs/DMA (use `m65.petsciishot`). In C64 mode an 85-byte stub sits at $02A7 (the driver itself at $50000). Every program run and `m65.cmd` loads the printer (with or without `--reset`; disk runs and a plain `m65.reset` don't); `--no-tail` if a program uses $02A7-$02FF |

## How the tools affect the MEGA65

- **Every tool takes over the machine.** It starts the transfer helper, which replaces whatever
  was running. Afterwards the MEGA65 shows the transfer screen (or continues, with `M65_RESUME=1`):
  statistics and a log of the commands and copied files; RUN/STOP there quits when nothing is
  being transferred: back to the interrupted program, exactly where it was, with a hypervisor
  that freezes on the trigger (README, "Requirements on the MEGA65"), otherwise into BASIC 65.
  After mega65-tools' `etherload` that resume can bring back the program from *before* etherload
  (its ethlets don't end the trigger's session yet, mega65-tools PR #249): `m65.reset` first.
  `m65.run` and `m65.reset` leave it running the new program or BASIC. If the user
  might be in the middle of something on the MEGA65, ask first. When done with file work, run
  `m65.reset` (or boot or run something) so the user gets the machine back.
- `m65.peek`/`m65.poke` see the interrupted program as it was frozen (freeze slot 0), with a
  hypervisor that freezes on the trigger; otherwise memory *after* the helper started.
- All tools keep the MEGA65's working directory, including `m65.run` and
  `m65.reset` (BASIC starts in it).
- Disk images used with `m65.run`, `m65.mount` or `m65.run --mount` can be in any directory of
  the card; they must be contiguous, with a printable ASCII name of at most 63 characters.
  `m65.run` of a card image and `m65.run --mount` change the working directory to the image's
  directory (BASIC starts there).
- A mount survives the end of a tool. Don't delete an image that may be mounted: `m65.reset`
  first (detaches drive 0), then `m65.rm`.
- Each call costs about 0.1 s for the session setup (the first one, or the first after the
  network changed, up to about 1 s more to find the MEGA65). Copy directories with one
  `m65.cp -r` instead of many single-file calls anyway. Writing runs at about 450 KiB/s,
  reading at about 950 KiB/s.

## Safety rules for agents

1. **Card paths always start with `m65:`.** A plain path is on this computer in every tool, so
   `m65.rm old.prg` deletes a **local** file. Write `m65:/...` whenever the card is meant.
2. **`m65.cp` and `m65.mv` overwrite like cp/mv.** When the target might exist and the user
   didn't ask to replace it, check first (`m65.ls`/`m65.stat`) or use `-n`. Ask before
   overwriting, `m65.rm`, `m65.defrag --fix` or `m65.dsplit` (show its `--dry-run` plan first). `m65.ls`, `m65.cat`, `m65.stat`, `m65.df`,
   `m65.defrag` (report) and copying *from* the card are read-only for the card.
3. **Stay within what was asked.** Write only the files and directories the request names. For
   experiments or tests, use a dedicated top-level test directory agreed with the user.
4. **Report fragmentation in two steps:** `m65.defrag` first, show the result, and run
   `m65.defrag --fix` only after the user agrees.
5. If a tool fails with a timeout in the middle of a write, the card is consistent (data is
   written before the FAT and the directory entry), but there may be lost clusters. Tell the
   user and suggest checking the card (`fsck.fat` on a card reader). Don't loop retries.

## Common requests

| Request | Commands |
|---|---|
| "What's on my MEGA65?" | `m65.ls -l m65:/`, or `m65.tree -L 2` for an overview |
| "Give me a tree view of the card (in a file)" | `m65.tree > sdcard-tree.txt` |
| "Copy my game folder to the MEGA65" | `m65.mkdir -p m65:/GAMES && m65.cp -r ./mygame m65:/GAMES/` |
| "Back up the card / a folder" | `m65.cp -rp m65:/ ./backup` or `m65.cp -rp m65:/GAMES ./backup` |
| "Push this disk and run it" | `m65.run game.d81` (`--mode c64` to force GO64) |
| "Run this program" | `m65.run demo.prg` |
| "Run this program, it needs its data disk" | `m65.cp data.d81 m65:/` then `m65.run --mount m65:/DATA.D81 game.prg` |
| "Go into my games folder" / "where am I?" | `m65.cd m65:/GAMES` (BASIC's `DIR U12` then lists it too) / `m65.pwd` |
| "Is anything fragmented?" | `m65.defrag`; after confirmation `m65.defrag --fix` |
| "The core says a directory has too many files" | `m65.dsplit -r --dry-run m65:/DIR`, show the plan; after confirmation the same without `--dry-run` |
| "Free space?" | `m65.df` |
| "Disk names / blocks free of my images" | `m65.df 'm65:/GAMES/*.d81'` (one line each, lined up) |
| "Put the files of this disk in another order" | `m65.cat m65:/x.d81:/__ENTRY_SEQUENCE__ > order.txt`, edit, `m65.cp order.txt m65:/x.d81:/__ENTRY_SEQUENCE__` |
| "Eject the disk / give me my machine back" | `m65.reset` |
| Work on an image file from a card reader | `M65_IMAGE=sdcard.img m65.ls m65:/` etc. (`m65:` then means the image) (the image must not be mounted by the OS at the same time) |

## Troubleshooting

| Message | Meaning / what to do |
|---|---|
| `no MEGA65 found` | Remote mode off, or machine off or on another network. Ask the user; then retry `m65.discover` |
| `… does not answer the trigger` | The frame loop didn't answer. Ask the user to check remote mode (SHIFT+£) and that the core has the run-and-continue trap, or to press reset |
| `… File exists` | `m65.mkdir` target exists (`-p` ignores that) |
| `no contiguous free space` | No free run large enough. Free up space, or check with `m65.defrag`. The old file is unchanged |
| `this hypervisor boots only images in the root directory` | A hypervisor without a working directory (older core): copy the image to `m65:/` first |
| `the MEGA65's hypervisor does not keep a working directory` | `m65.cd` needs MEGA65 core development build 179 or later (https://builder.mega65.org/job/mega65-core/job/development/179/); use absolute paths instead |
| `an image file has no working directory` | With `M65_IMAGE`, use absolute paths |
| `The MEGA65 doesn't wait at READY (…)` / `… waits at READY in C64 mode, not in MEGA65 mode` | m65.run without a reset needs BASIC at READY in the program's mode. Nothing was changed. If what runs may be thrown away (ask when the user might be in the middle of something), repeat with `--reset` |
| `… needs a reset: m65.run --reset ...` | The option works only with a reset: add `--reset` |
| `program loads at $XXXX: only $0801 … and $2001 …` | A machine-code PRG: ask for the start address and use `m65.run --jump HEX` |
| `session … failed earlier` / timeouts | Network trouble. The tool can be run again; for writes, see safety rule 4 |
| `the MEGA65 is busy with another m65 command on this computer` | Another m65 tool is still running (e.g. a long copy): run tools one after the other. After a Ctrl-C it works again after 5 s |
| `the MEGA65 is busy with a command from another computer` / `reserved for another computer (fe80::…)` | Someone else uses the MEGA65. Don't force it; ask the user. It is free after `m65.reset` on that computer or RUN/STOP on the MEGA65; `M65_FORCE=1` takes it over (ends their session) |
| `MEGA65 did not acknowledge quit` (warning) | The machine may still show the transfer helper; `m65.reset` or the reset button |

## Using the Java API directly

The tools cover most requests. For anything else, write a small Java program against the library
and run it as a source file (Java 25):

```sh
java -cp PROJECT/target/m65fs-*.jar MyTask.java     # bin/m65 help builds the jar if missing
```

```java
import io.github.paw.m65fs.nio.*;
import io.github.paw.m65fs.launch.*;
import java.net.URI;
import java.nio.file.*;
import java.util.Map;

public class MyTask {
  public static void main(String[] args) throws Exception {
    // "mega65://auto/" discovers the machine; "mega65://[fe80::…%eth0]/" for a fixed address
    try (var fs = (Mega65FileSystem) FileSystems.newFileSystem(URI.create("mega65://auto/"), Map.of())) {
      try (var s = Files.list(fs.getPath("/"))) { s.forEach(System.out::println); }
      Files.copy(Path.of("game.d81"), fs.getPath("/GAME.D81"), StandardCopyOption.REPLACE_EXISTING);
      fs.closeAndBoot(fs.getPath("/GAME.D81"));   // ends the session and boots the disk
    }
  }
}
```

Useful entry points:
- `java.nio.file.Files` works on paths from the file system.
- `Mega65FileSystem`: `mountD81`, `peek`, `commit()` (every operation is already on the card
  when it returns; `commit` also flushes still-open write channels), `workingDirectory()` /
  `setWorkingDirectory(path)` (shared with BASIC when the hypervisor supports it), and
  `closeAndBoot`, `closeAndRun`, `closeAndReset`.
- `Mega65Launcher`: `runPrg`, `boot`, `reset` without a file system.
- `D81Image` reads a D81 directory.
- `Defragmenter`: `scan`, `defragment`.
- Attribute view `"mega65"` (`Mega65FileAttributes`): `shortName`, `startSector`, `contiguous`.
- `Mega65FileSystem.openImage(Path.of("card.img"), Map.of())` opens an SD card image
  (`FileSystems.newFileSystem(path, env)` only picks m65fs with `env` entry `"mega65": true`).

The project README has the full documentation.
