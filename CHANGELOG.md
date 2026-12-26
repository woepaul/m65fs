# Changelog

Changes to m65fs, newest first, since 2026-11-24. A release turns "Unreleased" into
"VERSION (date)"; the release on GitHub takes its notes from that section
(`tools/release-notes.sh`), so since 0.4.0 a release's section is written as its release notes:
a line on what m65fs is, a short summary of the release, then `### What's new` (grouped by
area, each point opening with a bold sentence that says it), `### Tested` (what was checked on
which hardware), `### Getting started` (install, upgrade notes) and `### Known limits`. While
unreleased, a plain list of changes under "Unreleased" is fine.

## Unreleased

- **`m65.reset` out of the freeze menu leaves RESTORE working, and restores the CRT emulation:** HYPPO
  went on thinking that the freeze menu was running and ignored a long press of RESTORE until the
  reset button was pressed. And the CRT emulation and the horizontal filter are as configured after a
  reset, not as the last program left them. The same for `m65.run` with a reset.
- **The MEGA65 no longer ends in the freeze menu, rarely, after an access while it loads a file:** the
  core signals m65fs's trigger again every 84 ms until it is acknowledged. When HYPPO was busy and
  such a repeat came just before the acknowledge, a second trap stayed pending and started
  `ETHLOAD.M65` in place of the running program. After a late answer m65fs now sends another
  trigger, which takes that trap's place.
- **An access while HYPPO is busy no longer costs 4.5 s:** m65fs waits for the late answer instead of
  giving up after 0.1 s, while the MEGA65 stood still until the watchdog let it go.
- **`CLOSE` of a drive's channel 15 works again with the network printer:** the printer (loaded by
  `m65.cmd` and others, until a reset) changed the processor's carry flag on the way to the KERNAL's
  CLOSE, which then only forgot the file and didn't tell the drive. So `CLOSE 15` no longer closed
  the drive's other files, as it does without the printer. C64 mode wasn't affected.
- **The network printer stays when a BASIC add-on hooks in after it:** `m65.cmd` (and the other
  tools that install the printer at READY) took the printer for missing whenever the KERNAL's
  CHROUT vector pointed elsewhere, and loaded it again. After a driver installed later (such as a
  disk driver for another unit), the new printer and that driver then called each other until the
  stack overflowed, and the MEGA65 hung at the next command. Now a printer whose code is still in
  place below such a driver is kept; after a reset (the vectors point into the ROM again) it is
  installed as before.
- **A reset loads the ROM again if a program has overwritten it:** a program may use the ROM's
  memory for itself (after making it writable); the reset button loads the ROM again, but
  `m65.reset` and `m65.run` with a reset jumped into what the program had left there, and the
  machine hung or ran wild (it damaged the files on an SD card once). Now a reset looks whether
  the ROM is writable, compares it with the card's `MEGA65.ROM` then, and loads that one if they
  differ, with a note. Without such a program nothing changes and it takes no extra time.
- **`.sleep SECONDS` in `m65.cmd`:** waits on this computer (fractions too: `.sleep 0.5`) while the
  MEGA65 runs on, for example in a script after `RUN "GAME" : REM NOWAIT`. Ctrl+C ends it.
- **Remote mode needs DIP switch 2 and SHIFT+£:** docs, help and messages said "DIP switch 2 or
  SHIFT+£". The core's DIP switch 2 only allows remote control; every reset switches remote mode
  off, and SHIFT+£ (or `m65.listen`) switches it on. `m65.listen`'s help says it reaches every
  MEGA65 on the network.
- **Error messages start with a capital letter again** (the rule from 5e3254f): the
  "not found" hint is its own sentence ("… on the local network. Is remote mode on? …"), and six
  newer texts (session lock, core file, trigger) are fixed. A test now checks every library error
  text, so it can't slip again.

- **Several MEGA65s on one network no longer all obey:** the trigger and every request go to
  all machines on the network (ff02::1); until now every MEGA65 there ran them, so with two of
  them one session paused both and wrote to both cards. Now each trigger and request carries
  the MAC address of the MEGA65 it is for, and the frame loop compares it with the machine's
  own: another MEGA65 acknowledges the trigger and continues at once (its program paused for
  microseconds), and ignores the requests. Checked on the R6: a wrong MAC address gets no
  answer, the right one works as before. The loop's copy in the trigger moved behind the ready
  reply (payload offset $100) to make room.
- **Several MEGA65s on one network:** in the library, `Mega65Finder.findMachine(mac)` finds the
  MEGA65 with a given MAC address (its `fe80::` address follows from the MAC; only the network
  interface is looked for), and `Mega65Locator.discover(timeout, accept)` takes only beacons
  from the addresses it accepts. Switching remote mode on (`m65.listen`, the automatic SHIFT+£)
  now only counts the beacon of the MEGA65 it typed on, not another one's. `m65.discover` now prints the MAC address after the address
  (`fe80::e07a:2ff:feff:86e4%enp14s0  e2-7a-02-ff-86-e4`), for m65kio's `m65://MAC/`. Otherwise
  the m65 tools stay as they were: `M65_TARGET` picks a MEGA65.
- **Disk images on the card are written in place:** a D64, D71 or D81 on the card (or inside a PC
  disk image there) is now read and written straight through the card sectors where it lies,
  only the blocks a change touches (changed sectors kept and written at the end, neighbours in
  one transfer). Before, any write loaded the whole image and wrote it back. On the R6: copying
  2 KB into a D81 0.02 s (was 1.60 s), 100 KB 0.26 s (was 1.60 s), deleting a file 0.02 s (was
  1.60 s); a few sectors written instead of 800 KB, less card wear. The old way stays:
  `M65_IN_PLACE=0`. A dropped connection can now leave an image half changed, as switching a
  drive off during a write would. In the library: `Mega65FileSystem.openInPlace(path, readOnly)`,
  a channel for any existing file at its fixed size (for later images such as CMD's `.dhd` too).
- **`m65.df` on PC disk images and folders:** `m65.df m65:/z486/hdd.img` (or a floppy `.img`, or a
  folder: `m65:/z486/`, `m65:/z486/hdd.img:/GAMES`) shows that volume's label, type (fat32, fat16,
  fat12), size, used and free space, a line each; before, a folder was "Is a directory" and a PC
  image "Not a D64, D71 or D81 image". The volume's name is the one DOS shows (`MS-DOS_6`,
  `DISK      1`), from the root directory's label entry; the boot sector's copy (often "NO NAME")
  only if there is none. The card is now `MEGA65FDISK` there too (was `M.E.G.A. 65`).
- **PC floppy images (FAT12)** work like hard disk images: `m65.ls m65:/z486/dos-622-disk1.img:/`,
  copy in and out, folders, delete, also inside a hard disk image (`hdd.img:/disk1.img:/FILE`).
  Floppies have no partition table; old DOS floppies without the "FAT12" text in the boot sector
  are recognized by their BPB. Images in images in images work, each level in place.
- **PC hard disk images, read and written in place:** `IMAGE.img:/PATH` and `IMAGE.hdd:/PATH` go
  into a disk image with a FAT16 or FAT32 file system, such as the z486 core's 2 GB `hdd.img`
  (`m65.ls m65:/z486/hdd.img:/GAMES`, `m65.cp`, `m65.mkdir`, `m65.rm`, `m65.mv`; images nest:
  `hdd.img:/X.D81:/FILE`). Nothing is copied: the image's sectors are read and written where the
  file lies on the card (`Fat32Volume.fileDevice`, `Mega65FileSystem.openImage(Path, boolean)`).
  The FAT code now handles FAT16 (2-byte FAT entries, the fixed root directory; partition types
  `$04`, `$06`, `$0E`). Fixed on the way: a directory that couldn't get an
  entry (a full FAT16 root) no longer leaves its cluster allocated. Tab completes inside these
  images too (`m65.ls m65:/z486/hdd.img:/GAMES/d<Tab>`, and in images nested in them). The image's
  cluster chain on the card is walked only as far as the sectors used need it: opening the 2 GB
  image takes 50 ms instead of 2 s (it read 2 MB of the card's FAT first). A plain read of a
  file's start (`Files.newByteChannel`) likewise walks only that far.
- **`m65.flash --copy FROM TO`** copies a core from one flash slot to another (reading it over
  Ethernet, checking its CRC, then flashing and verifying it as from a file). **`m65.flash --erase
  SLOT`** empties a slot (its header block erased), so moving a core is a copy and an erase.
  **`m65.flash --save SLOT FILE.cor`**
  saves the core in a slot as a core file, e.g. as a backup before a slot is replaced: on this
  computer (checked by its CRC), or with `m65:PATH` on the card, where the MEGA65 copies it from
  the flash itself (new request `flsd.a`; the core never crosses the network: 6 MB in about 5 s,
  against about 24 s through the computer). Slot 0,
  the factory core, can be read and saved but is never written or emptied.

- **BASIC 65 tokens as in ROM 920423**: `IMPORT` ($DD), the functions `DECBIN`, `STRBIN$`,
  `HASBIT`, `RPT$`, `RDISK`, `LOG2` and `RSPRSYS` ($CE $11-$17), `TURBO` ($FE $38, GENLOCK in
  older ROMs) and `XXXRUNFILE` ($FE $55). Before, `.bas` files with them were tokenized wrong
  (the letters stored, not the token) and `m65.cat -b` listed them wrong.
- **m65.cmd: Tab completes, and shows the help for, every word the help knows**: `SETBIT`,
  `CLRBIT`, `GETKEY`, `CHARDEF`, `GO64` (two tokens to BASIC) and the reserved variables (`TI$`,
  `DS$`, ...) were missing; words with digits (`LOG2`) get their help too.

- **m65.iec --renumber OLD NEW** (`.iec` in m65.cmd): the drive at unit OLD answers at NEW,
  internal or on the IEC bus, also in C64 mode, where `SET DISK` doesn't exist and GO64 puts the
  internal drives back to 8 and 9. With `"U0>"+CHR$(NEW)`, falling back to the 1541's `M-W` 119;
  checks that NEW is free and says which drive moved.

- **m65.cmd no longer hangs IEC drives**: `DIR` on a 1571 hung drive and MEGA65 (the drive kept
  spinning, RUN/STOP didn't help, the next reset hung too), because m65.cmd's looks for READY
  stop the CPU for a moment, mid-transfer. The network printer (version 5, both modes) now
  signals when OPEN, LOAD or SAVE go to the serial bus and when BASIC reads the keyboard again;
  m65.cmd doesn't look in between. Its install code moved into the frame's payload to make room.
- **Ctrl+D ends m65.cmd while a command runs** (the command goes on on the MEGA65); before, it
  went to the MEGA65 as a key and m65.cmd could only be closed with the terminal.

- **m65.cmd's Tab knows what may follow a command**: after `SET`, `SET D` offers `DEF` and
  `DISK` instead of all 18 keywords with D, `SET DISK 8 T` completes `TO`, `SET ` Tab Tab lists
  `DEF DISK FAST VERIFY`. The words come from the Format lines of the BASIC 65 help (`<ON | OFF>`
  and the like); where a form takes a value there, those words come first and then all keywords.
  Without the help, as before.

- **Starting software goes through the frame loop too; `ETHLOAD.M65` and m65fs' ethlets are
  gone.** `m65.run`, `m65.reset` and disk boots load the program, attach images and reset in
  one session, each step answered when done; the session ends in the reset. Before, the START
  ethlet answered first and then worked on: a tool that asked the MEGA65 something right after
  (m65.cmd after `.reset`) left the ROM half started about every other time. Now a read right
  after a reset is safe. An image the hypervisor can't attach stops the start with an error
  (the ethlet went on without it).
- **m65.cmd shows BASIC's questions at once**: INPUT's `NAME?`, GO64's `ARE YOU SURE?` came only
  with the next line before. The network printer (both modes) sends what it has collected when
  BASIC reads a key or a line. Keys typed while a command runs go to the MEGA65 (INPUT, GET),
  and the answer to a question is shown as typed. While a question waits, m65.cmd doesn't take
  it for READY. The prompt says `65>` or `64>`, read again after a dot tool (`.reset`). An
  over-long line is no longer repeated in its error.

- **`m65.mount -u`** detaches the disk images of both drives, as `MOUNT` without arguments does
  (the real drives come back), and removes the temporary copies of local images
  (`M65MOUNT.*`). It also clears BASIC 65's sticky mounts as `MOUNT` does (ROM 920423, MEGA65
  mode): a remembered image that is gone gave `?FILE NOT FOUND ERROR` after every reset.
- **`m65.cmd -f FILE`**: the commands in FILE (BASIC and dot commands), stopping at the first
  error; `#` lines are comments, so `#!/usr/bin/env -S m65.cmd -f` makes a script.
  A command ending in **`: REM NOWAIT`** is typed, and m65.cmd returns once its keys are in
  BASIC's buffer, without waiting for READY (`RUN "GAME" : REM NOWAIT` at a script's end).
- **Fix: m65.cmd missed BASIC error messages printed in colour** (`?SYNTAX ERROR` came on stdout
  with exit status 0): control codes no longer count when an error line is recognized.

- **`m65.mount` takes a local image**, as `m65.run` does. A local image is now always copied to the
  same temporary file in the card root, `M65MOUNT` with its extension (`M65MOUNT.D81`, `.D64`),
  instead of under its own name: the root keeps one copy at most and no file of the user's is
  overwritten. `m65.run`'s `-n` (keep a same-named image on the card) is gone with it. Tab
  completes local files for `m65.mount`.

- **`m65.cmd` keeps its history** across sessions, as bash does: `~/.local/state/m65fs/cmd_history`
  (`$XDG_STATE_HOME`; macOS Application Support, Windows `%LOCALAPPDATA%`), each command appended
  as it is entered, the last 3000 kept; `M65_CMD_HISTORY` names another file, empty: none.
  PgUp/PgDn find the earlier/later command that starts with what is before the cursor (bash's
  history-search-backward/-forward).
- **`m65.cmd` dot commands**: a line starting with `.` (which no BASIC command does) is m65.cmd's
  own and isn't typed into BASIC. The first: `.history [N]` lists the commands entered (numbered,
  as bash's `history`), `.history -c` deletes them (also from the file); also as
  `m65.cmd .history`, without the MEGA65. `.TOOL ARGS` runs an m65 tool from the prompt (all but
  cmd, tail, mirror) as its own process on the terminal (Ctrl+C ends the tool only; words as in
  bash, no pipes); Tab completes the names and, as bash does, the tools' arguments. Dot lines are
  shown as typed (no case set).

- **`m65.cmd` in C64 mode (GO64)**: types BASIC 2 (80 characters a line) into the C64 BASIC that
  waits at READY and prints its output; the C64-mode printer (netprint64) got the screen capture
  as well (flag `$5052C`, version mark at `$503FC`). m65.cmd looks for the mode before each command,
  so a REPL session goes on across `GO64` (prompt `64>`) and a reset. C64 BASIC's line feeds after
  RETURN are left out. Keys typed at READY (`Mega65Launcher.runAtReady` without a program) go into
  the C64 KERNAL's keyboard buffer in C64 mode (`AtReady.feed(mode, ...)`).

- **`m65.mirror -i`: Ctrl+C presses RUN/STOP, Ctrl+D quits** (as in m65.cmd's prompt; before,
  Ctrl+C quit and Ctrl+D was CTRL+D). (`Keyboard.Decoder`.)

- **`m65.run` without a reset:** a program, a disk (`m65.run IMAGE.d81`) and `--mount` go straight
  into the BASIC that waits at READY, as if LOADed and RUN there (the paused MEGA65 gets the
  program, BASIC's end pointer and RUN in its keyboard buffer), in MEGA65 and C64 mode. Mounts, the
  working directory, a ROM loaded with `m65.reset --rom=FILE` and the screen stay; an image switched
  with `--mount` is seen by BASIC's DOS. When BASIC doesn't wait at READY in the program's mode
  (a program runs, keys are pending, the other mode) m65.run changes nothing and says so.
  **`--reset`** resets first, as before; `--pal`/`--ntsc` and `--jump` with `--mode` need it. The
  network printer (device 4) and **`--mirror`** are installed into the paused MEGA65 as well (a
  printer loaded before is kept). **`-i`** types into the waiting BASIC 65:
  m65.run puts 10 keys at a time into the keyboard buffer whenever BASIC has read it empty (about
  400 keys a second, no limit on their number) and returns when the last ones are in; it gives up
  when BASIC reads no key for 30 s (`Mega65Launcher.typeRest`, `KeysNotTypedException`). READY is told from BASIC 65's line
  number and editor state, and in C64 mode from the stack (INLIN called from BASIC's main loop).
  Library: `launch.AtReady`, `Mega65Launcher.runAtReady`, `Mega65FileSystem.closeAndRunAtReady` /
  `closeAndBootAtReady`, `HyppoSession.programRegisters`.
- **`m65.cmd`:** BASIC 65 commands from the shell, their output on standard output:
  `m65.cmd 'print fre(0)'`, several as arguments, or one per line of standard input (a prompt on a
  terminal). Each is typed into the BASIC that waits at READY (no reset), as it is (up to 160
  characters); while it runs, the network printer's new screen capture sends what BASIC prints
  to the screen, so the output comes as it is printed, also a program's after `RUN`, with
  colours; BASIC's error messages go to standard error (exit status 1). Ctrl+C presses RUN/STOP
  on the MEGA65 (`Keyboard.pressRunStop`), so the command stops as well. Letters are typed and
  shown in the case set the MEGA65 shows (bit 3 of `$D069`, read before each command), so copied
  output types back as it is. The prompt has a line editor (`tools.LineEditor`, raw terminal via
  `stty`): typed letters shown as the MEGA65 will show them, history on ↑/↓, Tab completion of
  BASIC 65 keywords and, in a string, the quoted strings of the previous command's output (DIR's
  file names), and a second Tab after a whole keyword shows its help from the MEGA65
  User's Guide; Ctrl+C while a command runs there presses RUN/STOP and the prompt comes back.
  (`tools.BasicCmd`, `tools.BasicHelp`, `M65fs.cmd`.)
- **BASIC 65 help file** `basic65-help.txt.gz` in the release archives (`tools/build-help.py`:
  the User's Guide's BASIC Command Reference as plain text, GFDL like the guide), not in m65's
  image: `m65 install` copies it to the user's data directory, `m65 uninstall` removes it. The
  archives carry the GFDL text next to it (`basic65-help-FDL-1.3.txt`, from
  `docs/licenses/fdl-1.3.txt`).
- **Typing `REM` in upper case in the lower case set** (`m65.run -i --lower`): its letters were
  typed shifted, so BASIC didn't see a REM; a keyword's own letters now always take the set's
  case (`BasicTokenizer.keys`).
- **Network printer: screen capture (BASIC 65):** with bit 7 of `$1E24` (`NetPrint.CAPTURE`) set,
  its CHROUT hook also sends what goes to the screen (device 3). A version mark at `$1CFC`
  (`"np"`, 2) tells m65fs a printer that has it. m65fs clears the flag when it loads the driver
  (install leaves it, so that m65.cmd can set it before install runs).
- **Network printer: PRINT with commas, TAB and SPC printed memory garbage (BASIC 65):** its CHROUT
  returned with Z set, and BASIC's spacing loop (`outspc`, then `BNE`) relies on the flags of the
  character, as the KERNAL's CHROUT leaves them; BASIC then ran into STROUT with a stray pointer.
  netprint.a now returns them so (netprint64.a already did).
- **`m65.run` without a reset: fewer refusals at READY:** an interrupt that moves the base page
  (the screen mirror's tick) no longer counts as a running program, and m65.run looks again for up
  to a second when BASIC is still busy with a line typed just before.
- **C64 mode: drive 8 stays the internal drive with the network printer:** the printer's driver lay
  at $10000, where the internal DOS keeps its state (the GO64 KERNAL calls the C65 KERNAL for disk
  access); after a C64-mode run with the printer, drive 8 went to the IEC bus (an external drive 8
  answered, or `?DEVICE NOT PRESENT`) and `OPEN` to other devices could hang. It is at $50000 now.

- **`m65.reset` and `m65.run` leave the ROM as it was:** the reset's interrupt hook used to stay
  in a free ROM page ($2C700); it now fills that page with $FF again when it is done (a short tail
  in free stack space does it), so the running ROM is byte-identical to its file. The START ethlet
  grew to 1216 bytes for it (its fields moved up by $80).
- **No reset through m65fs' own code on another ROM:** `m65.reset`, `m65.run` and `m65.mirror -i`'s
  reset first check that the MEGA65 runs a MEGA65 ROM (one trigger, 32 bytes read) and refuse
  otherwise, e.g. after `m65.reset --rom=911001.bin` (a C65 ROM has code where the hook goes).
  `m65.reset --rom` brings the card's `MEGA65.ROM` back. Not checked on a core without the
  run-and-continue trap. Library: `Mega65Launcher.NotMega65RomException`, `HyppoSession.romHeader`,
  `RomInfo.ofHeader`.
- **`m65.rom`** tells which ROM the MEGA65 runs (read from RAM at $20000, so also one loaded with
  `m65.reset --rom=FILE`), and with files what each ROM file is, local or on the card: MEGA65, C65 or
  OpenROMs, its version and a CRC32, from the content, not the name (`920163.BIN` may hold 920157).
  Library: `launch.RomInfo`, `HyppoSession.rom`.
- **`m65.reset --rom=ROMFILE`** resets with another ROM, as the freeze menu's "load ROM" and reset do:
  the 128 KiB file (on this computer, or `m65:PATH` on the card; TAB completes both) replaces the ROM in
  RAM at $20000, its character set goes into the character WOM, and the MEGA65 resets through the
  ROM's reset vector; it prints the version it loaded. The ROM stays (also for later resets) until
  power-on or the reset button loads `MEGA65.ROM` again; `m65.reset --rom` loads the card's
  `MEGA65.ROM` right away. Library:
  `HyppoSession.resetIntoRom`.
- **A core without the run-and-continue trap no longer crashes:** m65fs sends code only once its
  loop on the MEGA65 has answered (before, `ETHLOAD.M65` got it and ran it). The trigger itself
  still replaces the running program there.
- **`m65.run` starts disks, `m65.boot` starts cores** (incompatible): `m65.run game.d81` and
  `m65.run m65:/X.D81:/PROGRAM` do what `m65.boot` did; `m65.boot SLOT` starts the core in a flash
  slot without a power cycle, and `m65.flash --boot` does so after flashing. Library:
  `HyppoSession.bootCore`.
- **`m65.listen`** switches remote mode on from this computer, as SHIFT+£ on the MEGA65 does (DIP switch
  2 must be on); `m65.boot` and `m65.flash --boot` do it when the core has started (`--no-listen`: not).
  Library: `launch.RemoteMode`.
- **`m65.flash CORE.cor SLOT`** writes a core file into a flash slot over Ethernet and verifies it
  (R6: 6.2 MB in 23 s); blocks already right are left alone, and an interrupted flash leaves the slot
  empty. Any slot but 0, the factory core. Library: `HyppoSession.flashCore`.
- **`m65.flash --list`** shows the cores in the MEGA65's flash slots: name, version and what each
  is booted for. It only reads. Needs a core with the 2026 flash controller. Library:
  `HyppoSession.coreSlots`.
- **Reading is 20 % faster** (R6: 6.2 MB in 6.55 s instead of 7.94 s, about 965 KiB/s): the card
  reads the next sector while the MEGA65 sums the last one's checksum.
- **A busy MEGA65 is reported after 10 s, not 20 or more:** if another session on this computer
  doesn't end, the tools no longer search for the MEGA65 and wait again. Library:
  `Mega65BusyException`.
- **`m65.cd` on a core without a working directory** says which core it needs (a development build
  alone is not enough).
- **The MEGA65 shows what a longer command does:** after 0.3 s the top row of a text screen shows
  the command or the file being copied and the percentage (red on black), twice a second; the program's row is
  restored at the end. Library: `Mega65FileSystem.showStatus`.
- **An interrupted copy no longer leaves a 0-byte file:** a new file's directory entry is written
  after its content (Ctrl-C, a kill or a lost connection leaves no file, at worst lost
  clusters). Library: a file opened with `CREATE`/`CREATE_NEW` appears on the card when its
  channel is closed or committed, not when it is opened.
- **The file tools pause the running program instead of replacing it:** with the Ethernet
  run-and-continue trap (mega65-core branch `794-etherload-run-and-continue-mode`) a trigger
  frame runs a 76-byte loop in the hypervisor, which serves memory, SD card sectors and DOS
  calls (mount, working directory) while the program waits, then lets it continue exactly where
  it was. The border is grey meanwhile. No transfer helper, no `ETHLOAD.M65` for file tools,
  nothing of the program overwritten. Native, on an R6: `m65.ls` 135 ms → 11 ms, a TAB on a
  card path ~215 ms → 21 ms, 800 KB read 2.8 s → 1.0 s, written 2.7 s → 0.9 s,
  `m65.petsciishot` 68 ms → 13 ms. Multi-sector reads (up to 32 per request, the next one read
  while one goes out) and multi-block writes; Ctrl-C and a lost PC leave the program running
  (watchdog ~4 s, SD controller reset if a multi-block write was open, repaired on the next
  session).
- **Gone with the helper:** `m65.resume`, `M65_RESUME`/`M65_RESET`, `M65_FORCE`, the options
  `timeout`, `writeWindow`, `quitOnClose`, `runningOnly`, `runningTimeout` and `force`, the
  package `remotesd` (`Mega65Finder` is in `transport` now) and freeze-slot peek/poke (peek and
  poke are live). `m65.boot`, `m65.run`, `m65.reset`, `m65.tail` and `m65.mirror` still start
  programs through `ETHLOAD.M65`. New: `M65_STATS=1` prints per-request counts and times.
- `HICKUP.M65` withdrawn from the 0.5.5 release and no longer built by the release workflow:
  its freeze on every trigger breaks tools that change a running program. The freeze in
  [PR #989](https://github.com/MEGA65/mega65-core/pull/989) becomes opt-in (a byte in the
  trigger frame), and the MEGA65's hypervisor will ask before it loads a `HICKUP.M65`.
- `m65.peek`'s count can be hex too (`$100`, `0x100`; plain numbers stay decimal), and a wrong
  address or count gets a clear message instead of `For input string: "c"`.
- Hardware test `-Dm65.freeze=true`: reads the frozen program's CPU registers from freeze
  slot 0 ($FFD3640), pokes X there and checks it after the resume.

## 0.5.5 (2026-12-04)

[m65fs](https://github.com/woepaul/m65fs): the MEGA65's SD card, disk images and the machine
itself from a PC over Ethernet, as `m65.*` command-line tools and a Java library.

0.5.5 watches and drives a running program from the PC: its printer output (`m65.tail`), its
screen live (`m65.mirror`), typing on it (`m65.mirror -i`, `m65.run -i`), and its memory as it
was frozen (`m65.peek`, `m65.poke`). With a hypervisor that freezes on the Ethernet trigger
(see "Getting started"), the MEGA65 continues where it was after a tool instead of resetting.

### What's new

**Back to where the MEGA65 was**

- **Resume instead of reset:** with a hypervisor whose Ethernet trigger freezes the interrupted
  program first (mega65-core branch `hyppo-ethernet-freeze`,
  [PR #989](https://github.com/MEGA65/mega65-core/pull/989)), quitting the transfer helper
  (RUN/STOP on the MEGA65, `m65.resume`, `M65_RESUME=1`) continues that program exactly where
  the trigger stopped it, even mid-run. The working directory and a disk image mounted during
  the session stay. On other hypervisors a quit resets, as before.
- **`m65.peek` and `m65.poke` work on the frozen program:** they read and write freeze slot 0
  (RAM, colour RAM, VIC-IV and palette registers; as the freeze menu's monitor does), so a poke
  is still there when the program continues. Both now continue the frozen program afterwards
  by default; `M65_RESUME=0` keeps the transfer screen for a fast series (about 25 ms a call
  instead of a second), which the new **`m65.resume`** ends. `M65_RESUME` replaces
  `M65_RESET` (still accepted).
- **`m65.petsciishot` gives the machine back:** it continues the frozen program after the shot
  (about 0.8 s in all).
- **Resume or stay:** peek, poke and petsciishot quit with a new kind of quit (argument 1 to
  quit $FF): the helper asks the hypervisor to continue the frozen program (trap $7A) and, if
  it can't (a stock hypervisor, nothing frozen), keeps the transfer screen instead of
  resetting. No version check: the trap's failure is the answer. Transfer helper version 19.

**A running program, live**

- **`m65.tail`:** a program started by `m65.run` finds a printer on device 4 whose output goes
  to the PC: `OPEN 4,4:CMD 4` or `PRINT#4`, and `m65.tail` shows each line as it is printed
  (`OPEN 4,4,1`: on the screen as well). BASIC 65 and C64 mode; `--no-tail` leaves device 4
  alone.
- **`m65.mirror`: the screen, live.** `m65.run --mirror` (also without a program: BASIC at
  READY) sends what changes on the text screen; `m65.mirror` shows it in place, with the rows
  scrolled off the top in the terminal's scrollback. 40×25, 80×25 and 80×50 with colours, also
  switching between them. The status line shows rate, datagrams, losses, scrolls and the mode.
- **`--ticks=N`:** the mirror's rate, 1-60 a second (default 25): `m65.run --ticks=N` at the
  start, `m65.mirror --ticks=N` live, kept while m65.mirror runs. m65.mirror asks for the whole
  screen when it starts and after a lost datagram. `m65.reset` reloads the mirror while an
  `m65.mirror` listens.
- **Typing on the MEGA65:** `m65.mirror -i` sends what you type in the terminal as Ethernet key
  frames (any program, any mode, nothing stopped; Esc is RUN/STOP). `m65.run -i LINES` types
  BASIC lines in immediate mode after the reset or load, instead of `RUN`.

**Paths**

- **`m65:` paths in all output:** `m65.pwd`, the `-v` lines, `m65.ls` (headers and file operands), `m65.tree`,
  `m65.stat`, `m65.boot`, `m65.mount`, `m65.defrag` write card paths as `m65:/DIR/FILE` and
  files in images on the card as `m65:/DIR/X.D81:/FILE`, ready to paste into another tool or
  into Dolphin with m65kio.

### Tested

- On a MEGA65 (R6) with the freezing hypervisor: resume after quit, RUN/STOP, petsciishot; peek
  from and poke into the frozen program in C64 (GO64) mode, poke surviving the resume, a fast
  series with `M65_RESUME=0`.
- The mirror in 40×25, 80×25 and 80×50, compared line for line with `m65.petsciishot`; rates 1,
  5, 10, 25, 50 a second, changed live and after `m65.reset`; a fresh m65.mirror complete after
  one tick at 1 a second; typing and RUN/STOP through `m65.mirror -i`; `m65.tail` in both modes.
- m65kio built against this release, on a card image and on the MEGA65.

### Getting started

Unpack the archive for your system and run `./m65 install` (INSTALL.txt has the details). The
agent skill: `m65fs-skill-0.5.5.zip`.

**Hypervisor:** resuming needs a hypervisor that freezes on the Ethernet trigger, not yet in a
core build ([PR #989](https://github.com/MEGA65/mega65-core/pull/989)). The freeze is being
reworked to be opt-in (a byte in the trigger frame), so that tools that change a running
program keep working; until then this release ships no `HICKUP.M65` (the one first attached
froze on every trigger and was withdrawn). Everything else works with the stock hypervisor:
there peek, poke and petsciishot leave the transfer screen up, as before.

### Known limits

- With the stock hypervisor, `m65.peek` and `m65.poke` read and write freeze slot 0 if it
  holds a freeze from RESTORE (the freeze menu), not the live memory of the program the trigger
  interrupted.
- After mega65-tools' `etherload`, a quit can bring back the program from before it, until its
  ethlets end the trigger's session ([mega65-tools PR #249](https://github.com/MEGA65/mega65-tools/pull/249)).
- The mirror is for BASIC 65's text screens (MEGA65 mode); `m65.mirror --ticks` and the
  whole-screen request need a mirror loaded by this release.
- Otherwise as for [0.5.0](https://github.com/woepaul/m65fs/releases/tag/v0.5.0).

## 0.5.4 (2026-12-01)

[m65fs](https://github.com/woepaul/m65fs): the MEGA65's SD card, disk images and the machine
itself from a PC over Ethernet, as `m65.*` command-line tools and a Java library.

0.5.4 makes PETSCII text converted from ASCII editable as text.

### What's new

- **Capitals at $61-$7A read as capitals:** text from a case-swapping ASCII converter (such as
  the card's `TYPEME`) has its capitals at $61-$7A, which look the same as $C1-$DA on the MEGA65.
  `PetsciiText.decode` now writes the form a text uses more as the plain character, per
  character (the same for the doubled graphics), and `PetsciiText.encode(text, charset,
  original)` writes the same forms back: unchanged text saves byte for byte. Before, such text
  came out as `{$71}uick {$74}ips`.

### Tested

- `TYPEME` from the card edited in Kate through m65kio; tests for converted, usual and mixed
  texts.

### Getting started

Unpack the archive for your system and run `./m65 install` (INSTALL.txt has the details). The
agent skill: `m65fs-skill-0.5.4.zip`.

### Known limits

As for [0.5.0](https://github.com/woepaul/m65fs/releases/tag/v0.5.0).

## 0.5.3 (2026-12-01)

[m65fs](https://github.com/woepaul/m65fs): the MEGA65's SD card, disk images and the machine
itself from a PC over Ethernet, as `m65.*` command-line tools and a Java library.

0.5.3 lets `m65.ls` show a disk image as `DIR` does.

### What's new

- **`m65.ls --dir-like`** in a disk image: the disk's header on top
  (`my games          | mg | 3d`), the entries in directory order instead of alphabetically,
  and the blocks free below, with colours on a terminal. On card folders it changes nothing.

### Tested

- On a scene D64 (the order as left by a reorder) and in the CLI tests, which also check that
  card folders are unchanged.

### Getting started

Unpack the archive for your system and run `./m65 install` (INSTALL.txt has the details); a new
terminal picks up the completion for `--dir-like`. The agent skill: `m65fs-skill-0.5.3.zip`.

### Known limits

As for [0.5.0](https://github.com/woepaul/m65fs/releases/tag/v0.5.0).

## 0.5.2 (2026-12-01)

[m65fs](https://github.com/woepaul/m65fs): the MEGA65's SD card, disk images and the machine
itself from a PC over Ethernet, as `m65.*` command-line tools and a Java library.

0.5.2 fixes tab completion for paths with spaces.

### What's new

- **Tab completes quoted paths** inside disk images and on the card: `m65.cp "~/C64
  Archive/wucky's soft/side b.d64:/gi<TAB>`. Bash's own file completion leaves paths with spaces
  in quotes, so before, the image's files didn't complete after it. A single folder completes to
  what is in it, as bash would end the quote after "folder/".
- **`~/` works in image paths** (`m65.cp ~/Games/x.d64:/<TAB>`), and right after an image's colon
  the names come with the root's `/`.

### Tested

- In an interactive bash (a pseudo-terminal) with the completion script: quoted and
  backslash-escaped paths into a local D64 in a folder with a space and an apostrophe, `~/`,
  the first Tab after the colon. Unit tests for both quote kinds, D81 subfolders and quoted card
  paths.

### Getting started

Unpack the archive for your system and run `./m65 install` (INSTALL.txt has the details); a new
terminal picks up the new completion. The agent skill: `m65fs-skill-0.5.2.zip`.

### Known limits

As for [0.5.0](https://github.com/woepaul/m65fs/releases/tag/v0.5.0). A `~` inside quotes isn't
completed: bash doesn't expand it there when it runs the command either (write `~/"…"` or
`"$HOME/…"`).

## 0.5.1 (2026-12-01)

[m65fs](https://github.com/woepaul/m65fs): the MEGA65's SD card, disk images and the machine
itself from a PC over Ethernet, as `m65.*` command-line tools and a Java library.

0.5.1 is about `m65.run`: program and data disk can both come from the PC, BASIC programs of
other Commodore machines start as the MEGA65's `LOAD` would start them, and the mode can be
chosen.

### What's new

**`m65.run`**
- **Program and data disk both from the PC:** `m65.run --mount ./data.d71 game.prg`. A local
  image is copied to the card root first (the MEGA65 attaches files on its card only), as
  `m65.boot` does; `-n` keeps one of that name there. Images on the card can be in any folder
  now (`--mount m65:/c128/d71/x.d71`); before, an image in a subfolder reported "started" and
  attached nothing. D64 and D71 images work as well as D81.
- **BASIC programs of other machines are moved as `LOAD` does:** C128 ($1C01) and C16/Plus/4
  ($1001) programs to $2001, run in MEGA65 mode (BASIC 65 runs much of BASIC 7 and 3.5); PET
  programs ($0401) to $0801 in C64 mode. Before: "only $0801 (C64) and $2001 (MEGA65) programs
  can be RUN". `BasicLister.relocate` for the library.
- **`--mode c64|mega65` chooses the mode** instead of the load address: BASIC is moved to that
  mode's BASIC start; with `--jump`, machine code runs after a reset into the mode, started by
  a BASIC line (`0 SYS 49152` / `0 BANK0:SYS 49152`), so the KERNAL is set up. In MEGA65 mode
  the code must be below $C000; it says so. `Mega65Launcher.Options.withMode` for the library.
- **The help says what it takes:** the program is a file on this computer, `--mount` gives it a
  disk image as drive 8 for its data, and a program inside a D81 is `m65.boot
  m65:/DIR/IMAGE.D81:/PROGRAM`. Mistakes are reported before anything is reset.

### Tested

- On a MEGA65 R6: images mounted from subfolders (a D64 in C64 mode, a D71 in MEGA65 mode,
  listed by `DIR`); a local D71 copied, mounted and read by the program; a C128 BASIC program
  moved to $2001 and run; machine code started after a C64 reset ($C100) and a MEGA65 reset
  ($2100, $7000, $A000), and refused at $C100 in MEGA65 mode.
- On the PC: the start sequences against the simulated hypervisor; relocation of the C128 test
  program to $2001 and back, byte for byte.

### Getting started

Unpack the archive for your system and run `./m65 install` (INSTALL.txt has the details); it
replaces 0.5.0. The agent skill: `m65fs-skill-0.5.1.zip`.

### Known limits

As for [0.5.0](https://github.com/woepaul/m65fs/releases/tag/v0.5.0).

## 0.5.0 (2026-12-01)

[m65fs](https://github.com/woepaul/m65fs): the MEGA65's SD card, disk images and the machine
itself from a PC over Ethernet, as `m65.*` command-line tools and a Java library.

0.5.0 makes disk images easier to look at and to arrange: `m65.df` shows the header and blocks
free of many images at once, PETSCII colour codes in names and texts show as colours on a
terminal, and a directory can be put in any order. It also brings what
[m65kio](https://github.com/woepaul/m65kio) (the card in Dolphin) needs from the library.

### What's new

**Disk images**
- **`m65.df IMAGE...` shows each image's header and blocks free on a line,** on the card or local,
  with wildcards, lined up (a disk name has at most 16 characters):
  `community disk 1  | 20 | 2a       28 blocks free   m65:/c64/a.d64`. It reads only the header
  and the BAM. `m65.df` alone shows the card as before.
- **A directory can be put in another order:** `__ENTRY_SEQUENCE__` in every folder of an image
  (not listed, like `__HEADER__`) holds the names in directory order. Write them back in another
  order and the directory is in that order, as a directory editor does: `m65.cat
  m65:/x.d81:/__ENTRY_SEQUENCE__ > order.txt`, edit, `m65.cp order.txt
  m65:/x.d81:/__ENTRY_SEQUENCE__`. Files, chain and BAM stay; scratched entries are kept after the
  others, for unscratch tools. `CbmVolume.reorder` for the library.
- **CP/M and other non-DOS disks get a clear error:** "Not a regular CBM DOS disk (CP/M, another
  format, or damaged): its directory leaves track 18 and leads to the invalid sector 194/251"
  instead of a bare broken chain. Demo disks whose directory leaves track 18 and comes back
  intact still list.

**Colours**
- **PETSCII colour codes show as colours** in `m65.ls`, `m65.stat`, `m65.df` and `m65.cat -p`/`-P`:
  ANSI 24-bit colours in the C64 palette, reverse on/off as reverse; other control codes are left
  out, and columns line up. On by default on a terminal (unless `NO_COLOR` is set); `--color` /
  `--no-color` to choose, as for `m65.petsciishot`.
- **Piped, names stay as they were** (control codes as U+E000 + byte), so a name copied from the
  output still works as an argument. `Petscii.toAnsi`, `copyAnsi` and `displayWidth` for the
  library.

**Messages**
- **Error messages start with a capital letter** ("No MEGA65 found on the local network …",
  "Disk full: …", "Locked"), as GUIs show them on their own; the two "No MEGA65 found" texts
  now read the same. The tools' own usage messages keep coreutils style (`invalid option`).

### Tested

- On a MEGA65 R6 over the LAN: `m65.df` on card folders with 68 D64s and 21 D81s (about 11 ms
  per image), with `--color` on scene disks whose names have colour codes and reverse: lined up.
  Reordering a D81 on the card through m65kio, the order read back.
- On the PC: blocks free on all five formats and on real disks (the release card's MEGA65.D81
  and GEOS65.D81, scene D64s) equal to an independent count (m65kio's C++ reader); the CP/M
  error on the C128 CP/M PLUS boot disk; byte-level tests for reordering (also across directory
  sectors, scratched entries kept).

### Getting started

Unpack the archive for your system and run `./m65 install` (INSTALL.txt has the details); a new
terminal picks up the tab completion for `m65.df` images and `--color`. The agent skill:
`m65fs-skill-0.5.0.zip`.

### Known limits

As for [0.4.0](https://github.com/woepaul/m65fs/releases/tag/v0.4.0). `m65.cat -p` leaves out
cursor moves and CLR (PETSCII art that moves the cursor needs a screen to replay it on).

## 0.4.1 (2026-11-30)

[m65fs](https://github.com/woepaul/m65fs): the MEGA65's SD card, disk images and the machine
itself from a PC over Ethernet, as `m65.*` command-line tools and a Java library.

0.4.1 adds what was left out of 0.4.0: `m65.cp` can now write BASIC text as a program file,
for any Commodore BASIC from the PET to the MEGA65.

### What's new

**Programs from text**
- **`m65.cp --basic=N` tokenizes while copying:** `m65.cp --basic=65 hello.txt m65:/x.d81:/hello`
  writes a BASIC 65 program. Works to the card, into disk images, locally and from standard
  input (`-`).
- **The dialect is always given** (`2` C64, `4` PET, `35` C16/Plus/4, `7` C128, `65` MEGA65): a
  text doesn't say which BASIC it's for. It also sets the load address; `--lower` reads text in
  the lower case set.
- **Inside a disk image `my.prg` becomes the PRG file `my`;** on the card and locally the name
  stays as given. A syntax error names the line and writes nothing.

### Tested

- On a MEGA65 R6 (core 289f170, ROM 920423): a program written this way into a disk image
  lists back unchanged; the tokenizer's output lists correctly with the MEGA65's own `LIST`, in
  BASIC 65 and C64 BASIC 2.
- Byte-identical to VICE's `petcat` for the test programs of all five dialects.

### Getting started

Unpack the archive for your system and run `./m65 install` (INSTALL.txt has the details); a new
terminal picks up the tab completion for `--basic=`. The agent skill: `m65fs-skill-0.4.1.zip`.

### Known limits

As for [0.4.0](https://github.com/woepaul/m65fs/releases/tag/v0.4.0).

## 0.4.0 "disc jockey" (2026-11-30)

[m65fs](https://github.com/woepaul/m65fs): the MEGA65's SD card, disk images and the machine
itself from a PC over Ethernet, as `m65.*` command-line tools and a Java library.

0.4.0 opens the Commodore disk images: the tools look into D64, D71, D81 and the PET's D80/D82,
on the card or on the PC, and write into them exactly as a real drive does. BASIC programs list
as text and text becomes programs again, for every Commodore BASIC from the PET to the MEGA65.
And the machine itself got two new tools: `m65.petsciishot` reads its screen, `m65.poke` writes
into its memory.

### What's new

**Breaking: card paths start with `m65:`**
- **A plain path is now always on the PC, in every tool;** the card needs `m65:`
  (`m65.ls m65:/GAMES`, `m65.rm m65:/old.prg`). Before, the card-only tools read plain paths as
  card paths, a trap now that they also work on local disk images (`m65.ls "game.d64:/"` looked
  for the image on the card).
- `m65.ls` and `m65.tree` alone still show the card's working directory; `m65.cd` takes plain
  paths as card paths (there is no local working directory to change); `m65.mount`, `m65.defrag`
  and `run --mount` take only card paths and say so. Work on the PC never touches the MEGA65.

**Disk images**
- **Inside an image with `IMAGE.d81:/PATH`,** on the card (`m65:/GAMES/x.d81:/intro`) or local
  (`./x.d64:/readme`), in `ls` (`-l`: size, blocks, type), `cat`, `stat`, `cp` (in, out,
  wildcards), `mv`, `rm` and `touch`; `m65.boot m65:/x.d81:/PROGRAM` starts a named program. Tab
  completion works inside images.
- **Writing is byte-identical to VICE's `c1541`:** files land exactly where a real drive puts
  them, written in a crash-safe order (data, directory, BAM), all or nothing per operation.
- **Formats:** D64, D71, D81, and the PET's **D80 (8050) and D82 (8250 / SFD-1001)**.
- **`m65.touch new.d81` makes an empty, formatted image** (`-n NAME`, `-i ID`; default "new
  disk", 00), as `c1541 -format` does; an existing image is never reformatted.
- **D81 subdirectories:** `m65.mkdir m65:/x.d81:/tools` makes a 1581 partition (400 blocks, or
  `-s BLOCKS`) with its own header, BAM and directory; `m65.rm -r` removes it.
- **File types:** a name ending in `_s`, `_p`, `_u` or `_d` sets SEQ, PRG, USR or DEL
  (`m65.cp notes.txt m65:/x.d81:/notes_s`).
- **PC files get CBM names:** `Long File Name (1985).prg` copied into an image becomes the PRG
  `long file name (`: the extension becomes the type, lower case, `_` becomes `←`, at most 16
  characters, `#2`, `#3` ... for names that collide in one copy.
- **The disk's name and ID as a file:** `m65.cat m65:/x.d81:/__HEADER__` shows them; writing
  the file changes them.
- **Scene disks list completely:** an entry whose sector chain is broken shows `?` as its size
  (with a warning) instead of stopping the listing, as `c1541` does.
- **GEOS disks:** sequential GEOS files are listed and readable, with their ASCII names
  (`photo manager`); VLIR files stay hidden. A GEOS file can be renamed or deleted (its info
  block goes with it), not overwritten.

**BASIC**
- **`m65.cat -b` lists BASIC programs as `LIST` shows them:** C64 BASIC 2, PET BASIC 4,
  C16/Plus/4 BASIC 3.5, C128 BASIC 7 and MEGA65 BASIC 65, chosen by the load address or
  `--basic=N`; control codes in strings as `{clr}`, `{rvon}` ... (petcat's names).
- **`m65.run hello.bas` tokenizes text and runs it:** BASIC 65 in MEGA65 mode, `--basic=2` C64
  BASIC in C64 mode. The tokenizer is the lister's reverse (they share their tables), so a
  listing tokenizes back byte for byte.

**The machine**
- **`m65.petsciishot` prints the text screen as Unicode,** in colour on a terminal: C64 mode
  40×25 and BASIC 65's 80×25, 40×25 and 80×50.
- **`m65.poke ADDRESS BYTE...` writes into memory** (RAM, colour RAM, I/O at `$FFD3xxx`), the
  counterpart of `m65.peek`.
- **`m65.mount` and `m65.boot` take images from any directory** of the card, not only the root
  (needs a core whose hypervisor keeps the working directory).
- **The transfer helper quits back into the mode it found:** RUN/STOP returns to C64 mode after
  `GO64`, with the C64 font.
- **Fixes:** RUN/STOP on the helper no longer hangs with a mouse in control port 1; C64-mode
  starts right after another tool no longer show a garbage font; after `m65.boot` from a
  subdirectory the next reset no longer ends in `?FILE NOT FOUND`.

**Copying**
- **`m65.cp` goes on after a file it can't copy,** as `cp` does, and ends with status 1.
- **Copies to the card stream:** the data goes straight into a new contiguous run at the pace
  of the source, without collecting it on the PC first; if the source fails, the card is
  unchanged.

**Library** (as used by [m65kio](https://github.com/woepaul/m65kio), the KIO worker for Dolphin)
- Disk images as NIO file systems (`FileSystems.newFileSystem(Path.of("game.d81"))`, or in place
  on the card through a channel), providers `d64:`, `d71:`, `d81:`, `d80:`, `d82:`.
- `BasicLister`, `BasicTokenizer`, `PetsciiText` (PETSCII text to editable text and back),
  `ImagePath`, `CbmFileSystem.deriveName`, `CbmVolume.setHeader`, `EmptyImage`, env
  `formatEmptyImages`, `Mega65Finder` (finds the MEGA65 as the tools do),
  `Mega65FileSystem.write(path, channel, size)` and `poke`.

### Tested

On a MEGA65 R6 (core 289f170 with Hyppo PR #985, ROM 920423) and against VICE 3.10:
- **Images written by m65fs** are byte for byte what `c1541` writes for the same steps (D64,
  D71, D81, D80, D82, and `-format`).
- **The MEGA65 reads and writes them:** `DIR` shows what m65fs wrote, D81 subdirectories
  included, with the same blocks free; `LOAD`/`RUN`, also after `GO64`; `TYPE`; `DSAVE` from
  BASIC into an image and into a subdirectory, which m65fs then lists back; `c1541 -validate`
  finds nothing to correct.
- **The PET core** reads D80/D82 images made by m65fs.
- **108 disk images from real collections** list (scene disks with broken entries and a GEOS
  disk included).
- **The tokenizer:** the same bytes as VICE's `petcat`; programs that `LIST` themselves on the
  MEGA65 show their source unchanged, in BASIC 65 and C64 BASIC 2.
- **`m65.petsciishot`** in all five text modes; **`m65.poke`** into RAM and the VIC.
- A test round of 68 items, partly run by BASIC programs on the machine itself (`m65.run x.bas`
  plus `m65.petsciishot`), passed.

### Getting started

1. Unpack the archive for your system and run `./m65 install` (INSTALL.txt has the details);
   open a new terminal for the updated tab completion.
2. **Add `m65:` to card paths** in your scripts: `m65.ls /GAMES` is now a local path.
3. The transfer helper is new (version 16); the tools load it onto the MEGA65 by themselves.
4. The agent skill for Claude Code: `m65fs-skill-0.4.0.zip`.

### Known limits

- `m65.petsciishot` can't tell the case (upper case unless `--lower`) and reads only screens
  BASIC or the KERNAL set up: the hypervisor's Ethernet trigger resets the VIC registers.
- REL files and GEOS VLIR files are left alone in images.
- Saving on the MEGA65 into an image with DEL files overwrites one of them (the MEGA65's DOS).
- These and more MEGA65 findings: [`docs/upstream-issues.md`](https://github.com/woepaul/m65fs/blob/main/docs/upstream-issues.md).

## 0.3.0 "petscii completions" (2026-11-28)

- **Bash tab completion**, also for card paths: TAB completes `m65:/PATH` (and plain paths in
  the tools that use the card only) like local paths, local paths where a tool takes them,
  options and their values. Card paths come only from a transfer helper that is already
  running and free; completion never takes over the MEGA65. Case-sensitive, like local files
  (unless readline's `completion-ignore-case` is on). About 50 ms per TAB, plus about 20 ms
  per directory level.
- **`m65 install`** sets everything up from the unpacked release: copies `m65` to
  `~/.local/bin` (Windows: `%LOCALAPPDATA%\Programs\m65`), creates the `m65.*` commands there
  (links; on Windows the launchers, which the Windows binary carries), installs bash
  completion and prints the line that puts the directory on the `PATH` if it isn't.
  `m65 uninstall` removes exactly that (on Windows also the running `m65.exe`, a moment after
  it has ended, and it prints the line that takes the folder off the `PATH` again).
  `m65 completion install|uninstall` handles the completion alone. The release archives now
  hold only the binary and an `INSTALL.txt` (no `bin` directory, links or launchers): unpack,
  then `./m65 install` (Windows: `.\m65.exe install`). `tools/install.sh` builds and runs
  `m65 install`.
- **`m65.cat -p` / `-P`** shows PETSCII text files (as the MEGA65's `TYPE` shows them, e.g.
  `TYPEME`) as readable text, in either character set: `-p` (`--petscii=lower`) the lower/upper
  case set that text files are written for, `-P` (`--petscii=upper`) the upper case/graphics
  set (power-on default; PETSCII art, listings). Carriage returns become line ends, `£ ↑ ←` and
  the graphics characters Unicode (box drawing, blocks, Symbols for Legacy Computing; checked
  against `TYPE` on the MEGA65), colour and cursor codes are dropped. Without either,
  `m65.cat` prints the bytes as stored.
- **Wildcards in card paths:** `m65.cp m65:/c128/roms/* .`, `m65.rm /GAMES/*.bak`: `*`, `?` and
  `[…]` in `ls`, `cp`, `mv`, `rm`, `cat` and `stat`, expanded like bash does for local paths
  (case-sensitive, sorted; no match: reported as missing).
- Progress shows the estimated time left: `m65.cp -v`, `m65.boot`, `m65.defrag --fix` and
  copies from a pipe show `[ 12%] (8 min)` after the first 5 seconds of a transfer (also at
  0 %, which a large file shows for a while), from the rate over the last 10 seconds (rounded
  up: below a minute in 10-second steps, `(50 s)` … `(<10 s)`, then minutes, `(1 h 05 min)` for
  long ones). A stalled transfer shows no estimate, an interrupted line stays as it was with
  `interrupted` added, and a finished line looks as before.
- Windows: the commands are small launchers (`m65.ls.exe`, `m65.cp.exe`, …, a few KB each)
  instead of `.cmd` wrappers, so Ctrl-C no longer asks "Terminate batch job (Y/N)?". They
  switch the console to UTF-8 for the command and back, and pass on the exit status.
- Library: file system option `runningOnly` (use only a running, free transfer helper; no
  trigger), and `nio.Globs` is public.

## 0.2.2 (2026-11-26)

- Fix: after leaving the transfer helper (RUN/STOP on the MEGA65, or `m65.reset` after a
  tool), BASIC 65 could start with `?FILE NOT FOUND ERROR` or `74,DRIVE NOT READY`. The
  helper was loaded at $0800, over BASIC's workspace, and BASIC reads some of it unchecked
  after a reset: the default drive at $1106 then came from whatever helper code byte was
  there (0.2.0 and 0.2.1 were lucky with theirs; any change of the helper could break it).
  The helper now lives at $4000 and leaves $0000-$2FFF alone (`HELPER_VERSION` 6).
- The helper's title row says what RUN/STOP does right now: `run/stop: quit to basic (idle)`,
  `run/stop: no action (busy)`, or after a fatal error `run/stop: reset (error)`. It always
  said `quit to basic (idle)`, also while busy.
- Windows: messages and file names with characters outside ASCII came out garbled in the
  console (`SHIFT+£` as `SHIFT+┬ú`): m65 writes UTF-8, the console shows its code page
  (usually 850 or 437). The `m65.*.cmd` wrappers now switch the console to UTF-8 for the
  command and back to its code page afterwards (calling `m65.exe` directly is not covered).
- The hypervisor change for the shared working directory (`m65.cd`, `m65.pwd`; mega65-core
  PR #985) is merged: it is in MEGA65 core development build 179 or later
  (https://builder.mega65.org/job/mega65-core/job/development/179/), so no patched
  `HICKUP.M65` is needed any more. Docs and `m65.cd`'s error message point there.

## 0.2.1 (2026-11-25)

- Fix: after Ctrl-C during a write to the card, the next tool hung for 3 seconds at its first
  read and failed with a timeout (the one after it worked again, with a new helper). The
  interrupted write left the SD card in an unfinished multi-sector write, which 0.2.0's reuse
  of the running helper carried over to the next session. The helper now resets the SD card
  first when a session takes over in the middle of a write batch (`HELPER_VERSION` 4). The
  sectors written so far stay; as before, nothing of the interrupted file is listed (an
  overwritten file keeps its old content, a new file is left empty).
- `m65.dsplit` says `No such file or directory` for a directory that does not exist (was:
  `Not a directory`).

## 0.2.0 (2026-11-25)

**The transfer helper's screen**

- 80 x 50 instead of a few lines in 40 columns. It shows who the helper is reserved for and
  whether it is busy or idle, statistics (requests, KiB read and written, each per second, and
  the time running), and a log of what the tools do: each command line without `m65.` (white,
  e.g. `cp -rv game m65:/GAMES`) and below it, indented, a line for every copied file (green,
  also without `-v`; red with `failed`), e.g. `  .../game/disk1.d81 -> /GAMES/game/disk1.d81`,
  and the files `m65.defrag --fix` moves. Too long lines keep the command name or indent and
  lose the start of their paths. The log fills from the top and scrolls when full, in the
  vertical blank so that the screen does not jolt. A copied file costs one round trip more
  for its line.
- The border shows the state: red while requests come in, green when idle, blinking red after
  a fatal error.
- RUN/STOP (or ESC) on the MEGA65 quits the helper into BASIC 65 when it is idle (green: no
  write batch open, no request for 5 seconds); pressed while busy, the status row says
  `(run/stop: not now)`. After a fatal helper error the same keys reset.

**Faster, and no more taking over a busy MEGA65**

- Tools reuse the running transfer helper: a tool ends its session with a release (new helper
  request `$15`), and the next tool says hello to the helper directly instead of triggering
  the MEGA65 and loading the helper again. `m65.ls` takes about 0.1 s instead of 0.5 s, the
  screen no longer jolts at every command (the trigger makes Hyppo switch to a 40-column C64
  screen for a moment), and the log and statistics go on. Only a helper of the same version
  is reused (its hello answer says it); otherwise, or if nothing answers within 150 ms, the
  tool triggers as before.
- A busy MEGA65 is no longer taken over. So far a tool always triggered the MEGA65 if the
  helper did not answer it, which ended another command's session (from a second terminal or
  another computer) in the middle of its work. Now the helper answers "busy", and the tool
  stops with exit status 1 and a message:
  - another m65 command of this computer is running: try again when it is done (after Ctrl-C
    the old session counts as ended once it has been silent for 5 seconds);
  - a command of another computer is running;
  - the helper is reserved for another computer: the computer that started it owns it (by its
    IPv6 address) until `m65.reset` there, `m65.boot`/`m65.run`, or RUN/STOP on the MEGA65.

  `m65.run` and `m65.reset` ask the helper before they trigger. `M65_FORCE=1` takes the
  MEGA65 over anyway.
- `m65.tree -L LEVEL` reads only the levels it shows. Before, it read the whole card (for the
  directory totals) and only cut the output, so `-L 1` took as long as a full tree (test card:
  4 instead of 196 requests). Directories cut off by `-L` show no totals, and the summary
  counts what was read, e.g. `6 directories, 23 files, 6.3 MiB (to level 1)`. Without `-L`
  the output is unchanged.
- Faster tree walks on the card: path lookups read the directories along the path in
  cache-sized pieces. Before, a directory larger than the sector cache's read-ahead was read
  from the card again for every lookup, so walking a large tree took minutes instead of
  seconds (11,000 files: 116 s, now 8 s).

**New: `m65.dsplit`**

- `m65.dsplit [-rv] [-m MAX] [--dry-run] DIR...` moves the files of a directory with more than
  MAX (250) files into subdirectories by name, e.g. `0-C`, `D-G`, `R`, and by the next letter
  where one letter has too many (`Sa-Sd`); as few groups as MAX allows, as evenly filled as
  the names allow. For cores whose file browser loads only so many entries (the C64 core warns
  above about 300 to 600). `-r` handles every directory below DIR, `--dry-run` only shows the
  plan. Works on the card (one session, only directory entries change) and on local
  directories.

**Also**

- The agent skill is part of the release: `m65fs-skill-0.2.0.zip`, to unpack into
  `~/.claude/skills/`.
- Library: `Mega65FileSystem.showOnMega65(line, kind, replace)` shows a line in the helper's
  log; `Mega65BusyException`, env `force`; `RemoteSdSession.attachRunning`, `ensureFree`,
  `helperAnswers`; helper requests `$14` text and `$15` release, hello answers with the
  helper version (`HELPER_VERSION`) or "busy".

## 0.1.3 (2026-11-25)

- Progress for large transfers. `m65.cp -v` prints `'src' -> 'dst'` before copying (not after),
  and on a terminal a progress field ` [ 66%]` follows after a second, updated in place and
  cleared before the newline, so finished lines look as before and logs stay clean.
  `m65.boot` shows its copy of the disk image the same way, and `m65.defrag --fix` prints each
  file first and appends the result (`  /GAMES/big.d81: defragmented (3 fragments -> 1)`;
  before: `  defragmented (3 fragments -> 1)  /GAMES/big.d81`).
  Progress counts what really moves to and from the card (a file written to the card goes
  over the network when it is closed). `M65_PROGRESS=1` forces it, `=0` turns it off.
- `m65.cp - DEST` copies standard input, e.g. a compressed image unpacked on the fly:
  `zcat hdd.img.gz | m65.cp -v - m65:/HDD.IMG` (also on Windows, where there is no
  `/dev/stdin`). The data is collected on the PC first (memory, then a temporary file), because
  the card gets the file in one contiguous run, which needs the size; progress shows the
  transfer to the card. DEST must name the file; `-` can be given once.
- Progress also shows when only standard output is a terminal (input from a pipe).
- Ctrl-C during an overwrite no longer leaves a broken file. A new version that fit into the
  old file's clusters was written over them, so an interrupted `m65.cp` (or `m65.boot` of a
  D81 of the same size) left a mix of old and new data under the old entry (measured: 688 of
  2048 4K blocks new). Content now always goes to free clusters first; the entry is switched
  and the old clusters freed only after it is complete, so an interruption keeps the old
  content. Overwriting therefore needs free space of the file's size, and the file's start
  cluster changes.
- An interrupted copy says so: the `-v` line keeps its progress and ends with `interrupted`
  (` [ 42%] interrupted`), without `-v` stderr gets `m65.cp: interrupted: 'a' -> 'b' not
  completed`; a copy that fails ends its line with `failed`. `m65.defrag --fix` marks the file
  it was moving and reports `interrupted after 7 of 12 file(s); the others are unchanged`.
- Tested on Linux only so far: Ctrl-C handling on Windows and macOS. On Windows, input from a
  pipe (`... | m65.cp -v - ...`) shows no progress field (the copy itself works).
- Library: `Mega65FileSystem.bytesRead()` / `bytesWritten()` (traffic to and from the card,
  below the cache); `Defragmenter.defragmentWithEvents` with a `Listener` (start, deferred,
  finished).

## 0.1.2 (2026-11-24)

- Fixed: the working directory was lost on every command in 0.1.0 and 0.1.1 (`m65.cd c64`,
  then `m65.ls` listed `/`). The quick check of the remembered address triggers the
  hypervisor, and the session then triggered it a second time; that second trigger saved the
  root as working directory. A session now uses ETHLOAD.M65 when it already runs, so the
  hypervisor is triggered once per command.
- Opening an SD card image: `Mega65FileSystem.openImage(path, env)`. The generic
  `FileSystems.newFileSystem(path, env)`, which asks every installed provider, now only picks
  m65fs with the `env` entry `"mega65": true` and only for files that look like an SD card
  image (MBR with a FAT32 partition, or a FAT32 volume). Before, m65fs claimed every file and
  failed on the ones it couldn't read, so other providers never got them. The CLI and
  `Defrag` use `openImage`.

## 0.1.1 (2026-11-24)

- Windows release: the `m65.COMMAND.cmd` wrappers in 0.1.0's zip had a carriage return in
  their names, and the zip used `\` as path separator. The zip is now made with 7-Zip, the
  command list is written with `\n` on every platform, and every release archive is checked
  (entry names, binary, wrappers or links) in CI and before a release.
- The release archives keep the binary and its links or wrappers in `bin/` (README, LICENSE
  and CHANGELOG at the top).
- CI and release retry fetching Maven (a failed download from Maven Central failed a run).

## 0.1.0 (2026-11-24)

### Working directory shared with the MEGA65

- New tools `m65.cd [DIR]` and `m65.pwd`. Relative card paths (`m65:NAME`, plain `NAME`,
  `m65:` alone) now start from the working directory instead of the root; `m65.ls` and
  `m65.tree` without arguments list it.
- The MEGA65 keeps the working directory, so it lasts from one tool to the next, `m65.cd DIR`
  is the same as `CHDIR "DIR",U12` in BASIC, and a `CHDIR` in BASIC is where relative paths
  start. `m65.boot`, `m65.run` and `m65.reset` keep it too: BASIC starts in it.
- Needs a hypervisor with `trap_dos_getcwd` ($0A) and `trap_dos_restorecwd` ($4C): branch
  `hyppo-preserve-cwd` of mega65-core (try it as `HICKUP.M65` in the card root). The stock
  hypervisor changes to the root directory on every Ethernet trigger and forgets the
  directory. Without the patch relative paths start at `/` and `m65.cd` reports an error; for
  `M65_IMAGE` the working directory is always `/`.
- Library: `Mega65FileSystem.workingDirectory()`, `setWorkingDirectory()`,
  `isWorkingDirectoryShared()`; `Fat32Volume.directoryPath(cluster)`;
  `RemoteSdSession.workingDirectory()` / `changeWorkingDirectory()`. A working directory that
  no longer exists (deleted since) falls back to `/`.

### m65fs' own MEGA65 code, no more mega65-tools

Everything m65fs runs on the MEGA65 is now its own 45GS02 assembly (`src/main/asm/`, ACME,
`tools/build-blobs.sh`, described in `docs/mega65-code.md`). Building it needs only ACME; no
mega65-tools checkout, cc65 or Ophis.

- **Ethlets:** three instead of mega65-tools' five. ECHO (ping), LOAD (one DMA job list copies
  the data and builds the reply) and START (mount, return to the working directory, reset into
  MEGA65 or C64 mode keeping and RUNning a loaded program, or jump). No ROM reload; C64 mode
  gets control back through a CBM80 signature in RAM instead of patching the ROM. RUN now also
  works with a disk mounted in MEGA65 mode.
- **Transfer helper:** `helper.prg`, 2.7 KB instead of `remotesd_eth.prg`'s 13 KB, same
  protocol on the wire. Started without a reset (START's jump mode), uses no ROM, copies by
  DMA, checksums with 32-bit additions.
  Like `remotesd_eth`, it answers the last sector of a write batch only after the whole batch
  is written and read back, so a finished write is on the card (the first version answered
  first and wrote afterwards).
- **`c64boot.prg`:** assembled with ACME (byte-identical).
- The never-used cartridge detection option is gone.

Measured on a MEGA65 over 100 Mbit Ethernet against `mega65_ftp -e` (version
20260719.12-develo-c2c8635, with mega65-tools' helper), same 4 MiB file, median of 3 runs
(directory: of 8); every copy compared byte for byte:

| | `mega65_ftp -e` | m65fs | |
|---|---|---|---|
| write 4 MiB | 10.62 s (386 KiB/s) | 9.05 s (453 KiB/s) | 15 % less time |
| read 4 MiB | 4.99 s (821 KiB/s) | 4.28 s (957 KiB/s) | 14 % less time |
| list `/` (incl. session start) | 0.83 s (2 of 8 runs failed) | 0.46 s | 45 % less time |

Session starts varied by up to a second in both tools: each waited for the MEGA65's beacon,
see "Faster command start" below. An 8 x 4 MiB write/read endurance run (2.5 minutes) passed
without errors.

### Faster command start

- Every command used to wait for the MEGA65's beacon (sent once a second): 0.2–1.7 s before
  anything happened. The tools now remember the address (`~/.cache/m65fs/target`) and check
  it with a quick trigger and ping instead; discovery only runs when that fails (another
  MEGA65, another interface) and refreshes the remembered address. `m65.pwd` now takes
  0.05 s, `m65.ls /` 0.08 s (against 0.85 s for `mega65_ftp -e -c dir`, median of 5).
- Discovery prefers a wired interface: a MEGA65 heard over WLAN is only taken if no wired
  interface hears it within one beacon period (reading 4 MiB took 4.15 s wired, 4.64 s over
  WLAN). A remembered WLAN address is not reused without checking for a wired one.

### Releases

- GitHub Actions: every push builds and tests (including the image tests with dosfstools and
  mtools, and a check that the bundled MEGA65 code matches its sources), and builds the
  native binary for Linux amd64 and aarch64, macOS aarch64 and Windows amd64. A tag `vX.Y.Z`
  publishes a release with the jar and those four binaries.
- `m65 --version`.
- The build scripts run on macOS (bash 3.2) and the native build on Windows (Git Bash), where
  the commands are `m65.ls.cmd`, ... wrappers around `m65.exe`. On Windows the address cache
  lives in `%LOCALAPPDATA%\m65fs\target`.

### Tooling

- `m65 --list-commands` prints the commands; `tools/install.sh` and `tools/build-native.sh`
  take the list from the binary instead of hardcoding it, and a test checks the `bin/m65.*`
  links.
