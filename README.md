# m65fs

[![CI](https://github.com/woepaul/m65fs/actions/workflows/ci.yml/badge.svg)](https://github.com/woepaul/m65fs/actions/workflows/ci.yml)

Tools and a Java library for working with a [MEGA65](https://mega65.org) over Ethernet:
manage the files on its SD card and start software on it from your computer. You don't need
a card reader, and nothing has to be installed on the MEGA65. m65fs uses the hypervisor's
Ethernet remote control (`ETHLOAD.M65`) with its own small 45GS02 programs; the protocols are
those of mega65-tools' `mega65_ftp -e` and `etherload`, reduced to what m65fs needs.
Using [KDE](https://kde.org)? [m65kio](https://github.com/woepaul/m65kio) shows the card in Dolphin, using
m65fs as a shared library.

- **Command line tools in the style of the Unix core utilities:** `m65.ls`, `m65.tree`,
  `m65.cd`, `m65.pwd`, `m65.cp`, `m65.mv`, `m65.rm`, `m65.mkdir`, `m65.touch`, `m65.cat`, `m65.stat`,
  `m65.df`, plus `m65.dsplit` for directories with more files than a core's file browser
  loads. They copy single files or whole directory trees in either direction, and they're
  built as one native binary (GraalVM). A command such as `m65.ls m65:/` takes about 0.1 s,
  writing runs at about 450 KiB/s and reading at about 950 KiB/s (see `CHANGELOG.md`).
- **A working directory shared with BASIC:** `m65.cd m65:/GAMES` is the same as
  `CHDIR "/GAMES",U12`, and relative card paths start where BASIC left off (needs MEGA65 core
  [development build 179](https://builder.mega65.org/job/mega65-core/job/development/179/) or later, see [What you need](#what-you-need)).
- **Push and run software with one command:** `m65.boot` boots a D81 disk image and
  `m65.run` starts a PRG, in MEGA65 mode or in C64 mode (as entered with `GO64`).
  `m65.reset` gives you the machine back.
- **No fragmented files:** some cores and the hypervisor can't use fragmented files.
  m65fs always writes files contiguously, and `m65.defrag` finds and fixes fragmented files
  left by other tools.
- **A Java NIO file system** (`mega65://`): any Java code that uses `java.nio.file.Files`
  works on the card. The lower layers (FAT32, block devices, the Ethernet protocols) are
  usable on their own.
- **An agent skill** (`.claude/skills/m65fs`) that lets AI agents serve MEGA65 requests with
  the tools.

```sh
m65.tree -L 1                        # what's on the card
m65.cp -r ./mygame m65:/GAMES/       # copy a directory tree to the card
m65.boot game.d81                    # copy the disk to the card, mount it, run its first program
m65.run demo.prg                     # load a program into memory and start it
m65.defrag                           # report fragmented files (--fix to defragment)
```

The same from Java:

```java
try (var fs = (Mega65FileSystem) FileSystems.newFileSystem(URI.create("mega65://auto/"), Map.of())) {
  try (Stream<Path> s = Files.list(fs.getPath("/"))) {
    s.forEach(System.out::println);
  }
  Files.copy(Path.of("game.d81"), fs.getPath("/GAME.D81"), StandardCopyOption.REPLACE_EXISTING);
  fs.closeAndBoot(fs.getPath("/GAME.D81"));   // ends the session, mounts the disk, runs it
}
```

The library is pure Java 25 with no dependencies; the native binary is optional. It also
works on SD card image files. Everything has been tested on real hardware.

## Installation

**From a [release](https://github.com/woepaul/m65fs/releases):** native binaries, no Java
needed:

| Platform | Archive | Contents |
|---|---|---|
| Linux amd64 / aarch64 | `m65-VERSION-linux-amd64.tar.gz`, `…-linux-aarch64.tar.gz` | `m65` |
| macOS (Apple silicon) | `m65-VERSION-macos-aarch64.tar.gz` | `m65` |
| Windows amd64 | `m65-VERSION-windows-amd64.zip` | `m65.exe` |

Each holds the binary with a short `INSTALL.txt`, README, LICENSE and CHANGELOG. Unpack it and
run **`./m65 install`**
(Windows: `.\m65.exe install`). It copies `m65` to
`~/.local/bin` (Windows: `%LOCALAPPDATA%\Programs\m65`), creates the `m65.*` commands there,
installs bash completion and tells you if that directory still has to go on your `PATH` (with
the line for your shell). `m65 install DIR` installs elsewhere, `--no-completion` skips the
completion, and `m65 uninstall` removes exactly what was installed. On macOS the binary isn't
signed; if it is blocked, `xattr -d com.apple.quarantine m65` allows it. `m65 --version`
shows the version.

**The jar** (`m65fs-VERSION.jar`, on every platform with Java 25): `java -jar m65fs-VERSION.jar
ls m65:/` runs `m65.ls m65:/`, and so on. It is also the library.

**From source:** `tools/install.sh` builds the native binary and runs `m65 install` (into
`~/.local/bin`, or the directory given) (`--jvm`: without GraalVM, running the jar).

## What you need

| | Required | Optional |
|---|---|---|
| **Running the tools** | Java 25, or nothing with the native binary | |
| **On the MEGA65** | a standard SD card (`ETHLOAD.M65` in the root), Ethernet, remote mode (DIP switch 2 or SHIFT+£) | for `m65.cd` / `m65.pwd` (working directory shared with BASIC): MEGA65 core [development build 179](https://builder.mega65.org/job/mega65-core/job/development/179/) or later; for getting back to the interrupted program instead of a reset: a hypervisor that freezes on the trigger ([below](#requirements-on-the-mega65)) |
| **Building** | the Maven wrapper (`./mvnw`, fetches Maven and the Java build plugins) | GraalVM for the native binary (downloaded by `tools/build-native.sh`); ACME 0.97+ to rebuild the MEGA65 code (the built blobs are in the repository); `dosfstools` and `mtools` for the image tests |

Nothing has to be installed on the MEGA65: everything m65fs runs there is its own small 45GS02
code, bundled in the jar and in the binary.

## How it works

For files, m65fs talks to the MEGA65 the way `mega65_ftp -e` does:

1. **Bootstrap.** A trigger packet puts the MEGA65 hypervisor into Ethernet remote control.
   Small 45GS02 programs ("ethlets") then upload the transfer helper `helper.prg` (3.7 KB)
   and start it. Its 80 x 50 screen shows statistics (requests, KiB read and written per
   second) and a log of what the tools do: each command line and the `'src' -> 'dst'` line of
   every copied file. RUN/STOP quits it when it is idle: back to the program the trigger
   interrupted, exactly where it was, with a hypervisor that freezes on the trigger, otherwise
   into BASIC 65.
2. **Session.** The helper serves raw SD card sectors over UDP (IPv6 link-local, port 4510).
   The library sends requests through a sliding window with retransmission.
3. **FAT32 on the PC.** All file system logic runs in Java: MBR, FAT32, VFAT long names and
   cluster allocation. The MEGA65 is only a remote block device.

Starting software works the same way: after the trigger, ethlets write the program (or a
small boot loader) into memory, mount a disk image and reset into C64 or MEGA65 mode.

`docs/mega65-code.md` describes the code that runs on the MEGA65 and its protocols. `PLAN.md`
is the original design plan, written against mega65-tools' programs.

## Requirements on the MEGA65

* Ethernet cable to the same network segment as the PC. IPv6 link-local must work; that is
  the default on Linux, macOS and Windows.
* Remote mode on, which makes the MEGA65 send its "mega65" discovery beacon: DIP switch 2 on,
  or press SHIFT+£.
* Nothing to install on the card. The MEGA65 code is bundled (see [Blobs](#blobs)).
* For a working directory shared with BASIC (`m65.cd`, `m65.pwd`): MEGA65 core
  [development build 179](https://builder.mega65.org/job/mega65-core/job/development/179/) or later (and its `sdcard-files`, including `ETHLOAD.M65`, in the
  card root). Its hypervisor has `trap_dos_getcwd` ($0A) and `trap_dos_restorecwd` ($4C):
  older hypervisors change to the root directory on every Ethernet trigger and forget the
  directory; since build 179 the trigger saves it, and the helper returns to it when it starts
  ([issue #984](https://github.com/MEGA65/mega65-core/issues/984),
  [PR #985](https://github.com/MEGA65/mega65-core/pull/985), merged 2026-11-26). With an
  older core everything else works; relative paths then start at `/`.
* For getting back to what the MEGA65 was doing (RUN/STOP on the helper, quit,
  `m65.petsciishot`): a hypervisor whose Ethernet trigger first freezes the interrupted program,
  as RESTORE does. It is on mega65-core's branch `hyppo-ethernet-freeze`
  ([fork](https://github.com/woepaul/mega65-core/tree/hyppo-ethernet-freeze),
  [PR #989](https://github.com/MEGA65/mega65-core/pull/989)), not in a core build yet. Each
  m65fs release carries a `HICKUP.M65` built from it (`HICKUP.txt` names the commit), or build
  it yourself (`make bin/HICKUP.M65`). Copy it to the card root and power the MEGA65 off and on
  (delete it to go back). **When you update the core, delete `HICKUP.M65` first:** a
  hypervisor has to match its core, and this one is mega65-core's development branch plus the
  freeze change; with a newer core it can misbehave. Without the file the MEGA65 uses the
  hypervisor built into the core. Quit then continues the program exactly where the trigger stopped it,
  even in the middle of a run; without it quit resets, as before, and `m65.peek`, `m65.poke`
  and `m65.petsciishot` keep the transfer screen instead of quitting. Only the
  first trigger of a session freezes (into freeze slot 0, which replaces a RESTORE freeze kept
  there); the commands after it don't. The working directory and a disk image mounted during
  the session stay as they are when the program continues. `docs/mega65-code.md` has the
  details.
  Mixing in mega65-tools' `etherload`: it starts programs without ending the trigger's session,
  so afterwards the next trigger doesn't freeze the program it started, and quit brings back
  the one frozen before it. Its ethlets need to end the session as m65fs' START does
  ([mega65-tools PR #249](https://github.com/MEGA65/mega65-tools/pull/249)). Until then,
  `m65.reset` (or the reset button) after `etherload` gets a clean start.

## Opening a file system

| URI / call | Meaning |
|---|---|
| `mega65://auto/` (or `mega65:///`) | Discover the MEGA65 on all interfaces (waits for its beacon, sent once a second; wired interfaces are preferred). |
| `mega65://[fe80::4065:1ff:fe00:1%eth0]/` | Fixed address with its interface. `%25eth0` (RFC 6874) works too. |
| `Mega65FileSystem.openImage(Path.of("card.img"), env)` | A local SD card image (MBR + FAT32, or a bare FAT32 volume). |
| `FileSystems.newFileSystem(Path.of("card.img"), Map.of("mega65", true))` | The same through the generic NIO call. That call asks every installed provider, so m65fs only takes the file with the `"mega65": true` entry and only if it is an SD card image; anything else is left to the other providers. |
| `mega65://name/` with env `imageFile` | A local image registered under a URI, so `Path.of(URI)` works. |

There is one session per MEGA65, because the helper locks itself to the first client. The
computer that started the helper owns it until the helper ends (`m65.reset`, booting or running
a program, RUN/STOP on the MEGA65). While another session runs, or while another computer owns
the helper, opening a file system throws `Mega65BusyException` instead of triggering the MEGA65
(which would end the other session); env `force` = `true` takes it over anyway.
`FileSystems.getFileSystem(uri)` returns the open instance.

### Options (`env` map)

| Key | Default | Meaning |
|---|---|---|
| `target` | — | `fe80::…%if`; overrides the URI host |
| `discoveryTimeout` | 2500 ms | Time to wait for the beacon with `auto` |
| `timeout` | 3000 ms | Per-request timeout (each request is retransmitted within it) |
| `writeWindow` | 3 or 28 | Unacknowledged write packets; the default depends on the board model, as in `mega65_ftp` |
| `readAhead` | 16 | Sectors read ahead on cache misses |
| `quitOnClose` | `true` | Send quit on close. The MEGA65 then leaves the helper: it continues the program the trigger interrupted (with a hypervisor that freezes on the trigger, see [Requirements](#requirements-on-the-mega65)) or resets. With `false` the session ends with release instead: the helper keeps running, and the next session uses it without a trigger and upload (about 0.1 s instead of 0.5 s). |
| `readOnly` | `false` | Reject all changes |
| `runningOnly` | `false` | Use only a transfer helper that is already running and free (no trigger, the MEGA65 is left alone); otherwise opening fails. For quick lookups such as tab completion |
| `runningTimeout` | 150 ms | Time `runningOnly` waits for the running helper's answer |
| `formatEmptyImages` | `false` | A new file named `*.d64`, `*.d71`, `*.d81`, `*.d80` or `*.d82` that is closed empty (or streamed empty with `write`) becomes an empty disk image (disk name "new disk", ID 00). For file managers, whose "new file" is always empty (m65kio turns it on) |
| `zone` | system | Time zone for FAT timestamps, which are stored as local times |
| `imageFile` | — | Use a local image instead of the network |
| `shadowMemoryLimit` | 8 MiB | Write buffer per open channel kept in memory before spilling to a temp file |

Durations accept a `Duration`, a number of milliseconds, or an ISO-8601 string (`PT5S`).

## Files are always contiguous

Some MEGA65 cores can't read fragmented files, and the hypervisor refuses to mount a
fragmented D81. So **this library never fragments a file**. Writes go to a buffer on the PC.
When the channel or stream is closed, the complete content is written to one contiguous run
of free clusters, and only then is the entry switched and the old copy freed. A file is never
rewritten in place, so an interrupted write (Ctrl-C, lost connection) leaves the complete old
content; overwriting needs free space of the new size. If no free run is large enough, `close()` throws
`io.github.paw.m65fs.fat32.NoContiguousSpaceException` and the file keeps its previous
content. `Mega65FileStore.getLargestContiguousSpace()` returns the largest file that still
fits. `fs.write(path, channel, size)` skips the buffer on the PC and streams the content to
the card as it is read (same contiguity and safety); with an unknown size (`-1`) it uses the
free run where the last write ended instead of searching the whole FAT for a large enough one.

Directories may fragment. The hypervisor follows their cluster chains, and so does every
other FAT implementation.

Files that are already fragmented (written by other tools) can be read. Rewriting one
defragments it.

## When changes are on the card

Every operation is complete on the SD card when it returns. That covers `Files.write`,
`copy`, `move`, `delete`, `createDirectory`, attribute changes and closing a channel or
stream. Data, both FATs, FSInfo and the directory entry are written, and the MEGA65 has
acknowledged them. The helper acknowledges a batch only after writing it and reading it back
to verify. Nothing waits on the PC to be written later.

The only exception is a write channel that is still open: its content stays on the PC until
it is closed. `Mega65FileSystem.commit()` writes it anyway and leaves the channel open. With
no channels open, `commit()` returns at once. Either way the session stays open, so there is
no need to close (and reset) just to be sure things are saved.

```java
var m65 = (Mega65FileSystem) fs;
try (var log = Files.newByteChannel(fs.getPath("/LOG.BIN"), CREATE, WRITE, APPEND)) {
  log.write(chunk);
  m65.commit();      // LOG.BIN is on the card now; keep writing
}
```

Closing the file system closes any write channels still open, which writes their content.

## What is supported

* **Paths.** Absolute and relative, `/` separator. They compare case-insensitively like FAT
  (`/Games/README.TXT` equals `/games/readme.txt`). `toRealPath()` returns the names as stored
  on the card.
* **Names.** VFAT long names (up to 255 UTF-16 chars) with generated 8.3 aliases (`LONGNA~1.D81`).
* **Operations.** `Files.newByteChannel` / streams (READ, WRITE, APPEND, CREATE, CREATE_NEW,
  TRUNCATE_EXISTING, DELETE_ON_CLOSE), `newDirectoryStream` with glob filters, `walk`, `find`,
  `createDirectory`, `delete` (directories must be empty), `copy` and `move` within the card
  and between the card and the default file system (REPLACE_EXISTING, COPY_ATTRIBUTES).
  `ATOMIC_MOVE` is not supported.
* **Attributes.**
  * `basic`: times and size, with FAT resolution (2 s).
  * `dos`: read-only, hidden, system and archive.
  * `mega65` (`Mega65FileAttributes`): `shortName`, `firstCluster`, `startSector`,
    `contiguous`.
* **File store.** Label, total, free and usable space, and the largest contiguous free space.
* **Glob and regex** path matchers.
* **MEGA65 extras on `Mega65FileSystem`.**
  * `mountD81(path)` mounts an image as drive 0, from any directory. It must be contiguous,
    its name printable ASCII, its path at most 127 characters.
  * `workingDirectory()` / `setWorkingDirectory(path)`: the directory relative paths start
    from. With a hypervisor that has `trap_dos_getcwd`, this is the MEGA65's own working
    directory (`isWorkingDirectoryShared()`): a new file system starts where BASIC's `CHDIR` or
    the last session left it, and changing it is like `CHDIR "DIR",U12`. Otherwise it starts
    at `/` and only lives as long as the file system.
  * `peek(address, count)` reads memory (28-bit address).
  * `target()` returns the MEGA65's address.

Not supported: symbolic links, watch services, file locks, user principals, and FAT12/16 or
exFAT.

### Disk images in Java

D64, D71, D81, D80 and D82 images are NIO file systems too (package `cbm.nio`), local or on the
card:

```java
try (var disk = FileSystems.newFileSystem(Path.of("game.d81"))) {         // writable
  Files.readAllBytes(disk.getPath("/intro"));
  Files.write(disk.getPath("/notes_s"), text);                            // a SEQ file
}
var onCard = card.getPath("/GAMES/game.d81");                             // in place, on the card
try (var disk = CbmFileSystemProvider.newFileSystem(
    Files.newByteChannel(onCard, READ, WRITE), Map.of("readOnly", false))) { ... }
```

Env: `charset` (`lower`, the default, or `upper`: the character set names are shown in),
`readOnly` (images opened by path are writable, through a channel read-only unless `false`),
`listHeader` (list `/__HEADER__`: the disk name, ID and DOS type as three lines of text,
written to change them; readable and writable by name either way). Attributes: `cbm:fileType`,
`cbm:locked`, `cbm:blocks` (`CbmFileAttributes`). `ImagePath.of("/GAMES/x.d81:/intro")` splits
the tools' path syntax, `CbmFileSystem.deriveName("game.prg")` gives the CBM name a copied file
gets. The formats and the design: `docs/cbm-disk-images.md`.

### Mount notes

Hyppo keeps a mount across the soft reset that `quit` performs, and a hypervisor that freezes
on the trigger keeps it when `quit` continues the interrupted program. A hardware reset (the reset
button or power-on) detaches the drive, and so does `closeAndReset(MachineMode.MEGA65)`. At that point Hyppo mounts `MEGA65.D81` if the
root directory has one. **Don't delete a mounted image** before pressing reset: drive 0 would
point at freed clusters (or detach it first with `closeAndReset`). The current mount can be read with
`peek(0xFFD368B, 5)`: the flags (`$D68B`) and the image's start sector (`$D68C`–`$D68F`).

## Command line tools

The `m65.*` tools work like the Unix core utilities. They're one native binary, built with
GraalVM `native-image`, so they start in milliseconds:

```sh
tools/install.sh                     # build the native binary, install m65 + m65.* into ~/.local/bin

m65.ls -l m65:/GAMES                 # list (-l: size, time, [fragmented]; -R recursive)
m65.tree > card.txt                  # tree view with sizes, dates and directory totals
m65.cp -r ./mygame m65:/GAMES/       # copy like cp: card paths are m65:/PATH
m65.cd m65:/GAMES                    # same as CHDIR "/GAMES",U12; kept by the MEGA65
m65.cp demo.prg m65:                 # m65:NAME is relative to it
m65.cp -rp m65:/GAMES ./backup       # whole trees out, keeping times
m65.cp 'm65:/c128/roms/*' ./roms/    # wildcards in card paths (expanded by the tool)
m65.cat -p m65:/TYPEME               # a PETSCII text file as readable text
m65.cat -b m65:/GAMES/intro.prg      # a BASIC program as LIST shows it (C64, C128, MEGA65)
m65.touch m65:/GAMES/new.d81         # a new, empty disk image (-n NAME -i ID; default "new disk", 00)
zcat hdd.img.gz | m65.cp -v - m65:/HDD.IMG   # - = standard input (unpack on the fly)
m65.mv m65:/old.d81 m65:/new.d81     # on the card
m65.rm -r m65:/GAMES/mygame
m65.boot game.d81                    # copy to the card root, mount, reset, run the first program
m65.run demo.prg                     # load into memory and start ($0801 C64 / $2001 MEGA65)
m65.run hello.bas                    # BASIC text: tokenized here, run in MEGA65 mode (--basic=2: C64)
m65.run --mount data.d71 game.prg    # with a data disk as drive 8 (a local one is copied to the card root)
m65.run -i 'dir' -i 'print fre(0)'   # MEGA65 mode: type BASIC lines in immediate mode (-i -: stdin)
m65.run -i list hello.bas            # load a program, then type the lines instead of RUN
m65.cp --basic=2 my.txt m65:/x.d81:/my  # BASIC text into a program file (2, 4, 35, 7 or 65)
m65.reset                            # MEGA65 mode, drive 0 detached
m65.petsciishot > screen.txt         # the text screen as Unicode (colours on a terminal)
m65.tail                             # live output of a program printing on device 4 (OPEN 4,4,1:CMD 4)
m65.mirror                           # live copy of the screen of a program run with m65.run --mirror
m65.peek 400 40                      # the interrupted program's memory (28-bit hex address; count 40, or $28)
m65.poke ffd3021 6                   # write into it; the program continues with it
M65_RESUME=0 m65.peek 400 4          # a series: keep the transfer screen (20 ms a call) ...
m65.resume                           # ... then continue the program
m65.defrag [--fix]                   # report / fix fragmented files
m65.dsplit -r --dry-run m65:/c64/prg # plan: directories with > 250 files into subdirectories
```

The full set is `m65.ls`, `m65.tree`, `m65.cd`, `m65.pwd`, `m65.cp`, `m65.mv`, `m65.rm`, `m65.mkdir`, `m65.cat`, `m65.stat`,
`m65.df`, `m65.defrag`, `m65.dsplit`, `m65.boot`, `m65.run`, `m65.reset`, `m65.mount`, `m65.peek`,
`m65.poke`, `m65.petsciishot`, `m65.tail`, `m65.mirror`, `m65.resume` and `m65.discover`. Each takes `--help`, and `m65 help` lists them all.

- **Card paths always start with `m65:`** (`m65:/PATH`, or `m65:PATH` relative to the working
  directory); a plain path is on this computer, in every tool. So `m65.ls`, `m65.cat`,
  `m65.stat` work on local files and local disk images too (`m65.ls "game.d64:/"`). Alone,
  `m65.ls` and `m65.tree` show the card's working directory; `m65.cd` takes plain paths as card
  paths (there is no local working directory to change); `m65.mount`, `m65.defrag` and
  `run --mount` only take card paths.
- **`m65.cp`** has GNU cp semantics: `-r` for directories, several sources into a directory,
  overwriting by default (`-n` keeps existing files) and `-p` to keep times. A failed
  overwrite on the card leaves the old file intact (no contiguous space, for example).
- **`m65.mv`** works on the card only.
- **`m65.cat -p`** shows PETSCII text files, the ones the MEGA65's `TYPE` shows (e.g. `TYPEME`),
  as readable text in the lower/upper case set; **`-P`** uses the upper case/graphics set (the
  power-on default, for PETSCII art and listings). The case of the letter is the case of the
  set; the long forms are `--petscii=lower` and `--petscii=upper`. Without them `m65.cat` prints
  the bytes as stored. **`m65.cat -b`** lists a tokenized BASIC program as `LIST` shows it, in
  capitals (`-bp`: lower case, as after Shift+MEGA); the dialect comes from the load address
  ($0801 C64 BASIC 2, $0401 PET BASIC 4, $1001 C16/Plus/4 BASIC 3.5, $1C01 C128 BASIC 7, $2001
  MEGA65 BASIC 65), `--basic=2|4|35|7|65` forces one.
  Control codes in strings appear as `{clr}`, `{rvon}`, `{wht}` ..., the names VICE's `petcat`
  uses, so a listing can be tokenized again.
- **Inside disk images:** a path `IMAGE.d81:/PATH` (also `.d64`, `.d71`, and the PET formats `.d80`
  and `.d82`) goes into a disk image,
  on the card (`m65:/GAMES/x.d81:/intro`) or on this computer (`./x.d64:/readme`):
  `m65.ls m65:/x.d81:/`, `m65.ls -l` (size, blocks, type), `m65.cat -p`/`-b`,
  `m65.stat`, `m65.cp` in and out (wildcards: `m65.cp 'm65:/x.d81:/*' ./out/`), `m65.mv` (rename
  inside an image), `m65.rm`, `m65.touch`, and `m65.boot m65:/x.d81:/PROGRAM` to start a named
  program. Names are PETSCII shown like VICE's `c1541` (`GAME` on the disk is `game`); a name
  ending in `_s`, `_p`, `_u` or `_d` gets that type (SEQ, PRG, USR, DEL; default PRG):
  `m65.cp notes.txt m65:/x.d81:/notes_s` creates the SEQ file `notes`. `_` can't be part of a CBM
  name, so this is never ambiguous. Files copied into an image's directory under their PC name
  get a CBM name: `My Little Program (1985)(Me).prg` becomes the PRG file `my little progra`
  (extension as type, lower case, at most 16 characters, `#2` for names that collide in one
  copy). Tab completion works inside images too, also in quoted paths and after `~/`. In a D81,
  `m65.mkdir m65:/x.d81:/tools` makes a subdirectory (a 1581 partition: 400 blocks, or
  `-s BLOCKS`, in whole tracks of 40); D64 and D71 have none. `IMAGE:/__HEADER__` (not listed)
  holds the disk name, ID and DOS type, one per line: `m65.cat m65:/x.d81:/__HEADER__` shows
  them, `m65.cp header.txt m65:/x.d81:/__HEADER__` changes them. `DIR/__ENTRY_SEQUENCE__` (not
  listed, in every folder of an image) holds the names in directory order; write them back in
  another order to reorder the directory (files, chain and BAM stay). `m65.df m65:/GAMES/*.d81`
  shows each image's header and blocks free on a line, lined up:
  `my games          | mg | 3d     3160 blocks free   m65:/GAMES/b.d81`. On a terminal `m65.ls`,
  `m65.stat`, `m65.df` and `m65.cat -p` show PETSCII colour codes in names, disk headers and texts
  as colours and reverse as reverse (`--color` / `--no-color`; `NO_COLOR` turns the default off);
  piped, names keep their control codes as U+E000 + byte, so they work as arguments. Note: saving on the MEGA65 into an
  image with DEL files (separator lines on scene disks) overwrites one of them and leaks its
  block; that's the MEGA65's DOS, see `docs/cbm-disk-images.md` §3.6.
- **Wildcards in card paths:** `m65.cp 'm65:/c128/roms/*' .`, `m65.rm 'm65:/GAMES/*.bak'`,
  `m65.ls -d 'm65:/c64/[a-f]*'`: `*`, `?` and `[…]` work in card paths in `ls`, `cp`, `mv`, `rm`,
  `cat` and `stat`, as bash expands them for local paths (case-sensitive, sorted; a pattern that
  matches nothing is reported as missing). Quote them or not: bash leaves `m65:/…` alone.
- **`m65.cd`** / **`m65.pwd`**: `m65.pwd` prints it as a card path (`m65:/mega65/d81`), so it
  can be pasted into the others' arguments (`m65.cp x.bas m65:/mega65/d81/new.d81:/`). All tools
  write card paths so (`m65.cp -v`, `m65.mv -v`, `m65.rm -v`, `m65.mkdir -v`, `m65.ls` and
  `m65.tree` headers, `m65.stat`, `m65.boot`, `m65.mount`, `m65.defrag`), files in images on the
  card as `m65:/DIR/X.D81:/FILE`: the same as m65kio's Dolphin locations. The MEGA65 keeps the working directory, so it holds from one
  tool to the next and BASIC sees it too (`DIR U12`), and a `CHDIR` in BASIC is where
  relative card paths start. This needs MEGA65 core
  [development build 179](https://builder.mega65.org/job/mega65-core/job/development/179/) or later (see below); with an older core relative paths start
  at `/` and `m65.cd` reports an error. `m65.boot`, `m65.run` and `m65.reset` keep it too: BASIC starts in it.
- **Finding the MEGA65:** the tools remember its address in `~/.cache/m65fs/target` and check
  it with a quick trigger (a few ms); only if that fails do they wait for its beacon (sent once
  a second) and prefer a wired interface over WLAN. `M65_TARGET` skips all of that. Programs
  using the library get the same with `Mega65Finder.find(System.getenv())` (package
  `remotesd`), and share the remembered address with the tools.
- **Environment variables:** `M65_TARGET=fe80::…%if` (default: remembered or discovered),
  `M65_IMAGE=card.img` (an SD card image instead of a MEGA65), `M65_PROGRESS=0|1` (progress
  of large transfers, `[ 12%] (8 min)` with the time left: shown on a terminal by default,
  never in pipes or logs) and `M65_RESUME=1` (quit after
  each file tool: the MEGA65 continues the interrupted program with a hypervisor that freezes on
  the trigger, otherwise it resets; by default the MEGA65 keeps showing the transfer screen until
  `m65.resume`, `m65.reset`, `m65.boot` or `m65.run`; the old name `M65_RESET` works too).
  `m65.peek`, `m65.poke` and `m65.petsciishot` quit by default, but only to continue a frozen
  program: if there is none (a hypervisor that doesn't freeze on the trigger) the helper keeps
  the transfer screen instead of resetting. `M65_RESUME=0` keeps the transfer screen after
  peek and poke anyway, for a series of them (about 20 ms each instead of a second for the
  trigger), which `m65.resume` ends; `M65_RESUME=1` resets if there is nothing to continue.
- **Peek and poke on a frozen program:** a hypervisor that freezes on the trigger keeps the
  interrupted program in freeze slot 0 on the card and resumes it from there, so `m65.peek`
  reads and `m65.poke` writes there wherever the slot holds the address (all of RAM, colour
  RAM, the VIC-IV and palette registers and more; the hypervisor's region list says), as the
  freeze menu's monitor does: the program continues with what was poked. Other addresses (most
  I/O) are live. Without a system partition everything is live. With a hypervisor that doesn't
  freeze, the slot holds an older freeze: then peek and poke see that one.
- **Exit status:** 0 ok, 1 error (`m65.defrag`: 1 = fragmented files remain, 2 = error).
- **Tab completion (bash):** installed by `m65 install` (or alone: `m65 completion install`;
  for the current shell: `eval "$(m65 completion bash)"`). It goes into bash-completion's user
  directory, `~/.local/share/bash-completion/completions/`, or, without the bash-completion
  package, as one marked line into `~/.bashrc`; `m65 completion uninstall` removes it. TAB then
  completes card paths (`m65:/PATH`) like local ones, in every tool; plain words complete as
  local paths, as the tools read them. Options and
  their values complete too. Card paths come only from a transfer helper that is already
  running and free (after any file tool): completion never takes over the MEGA65, and offers
  nothing for the card otherwise. Case-sensitive, like local files (unless readline's
  `completion-ignore-case` is on). A TAB takes about 50 ms, plus about 20 ms per directory level.

**Without installing:** `bin/m65.ls` and so on run the native binary if it's built and up to
date, and otherwise the jar on the JVM (Java 25+). `java -jar target/m65fs-*.jar ls -l /`
works too.

### Building the native binary

`tools/build-native.sh` builds `target/native/m65` (`m65 install` sets up the commands). It uses
`$GRAALVM_HOME`, or downloads GraalVM Community for JDK 25 once into `~/.cache/m65fs`
(checksum-verified). The build takes about 15 s. The resources the binary needs (the MEGA65
blobs) are listed in `META-INF/native-image/io.github.paw/m65fs/reachability-metadata.json`,
and the build fails if one isn't embedded. `tools/install.sh --jvm` installs the tools
without GraalVM.

## Agent skill

`.claude/skills/m65fs/` is an [Agent Skill](https://agentskills.io): a `SKILL.md` that tells
an AI agent how to serve MEGA65 requests with the `m65.*` tools. It covers when to use them,
every tool, common requests ("push this disk and run it", "back up the card"), safety rules
(cp-style overwrites, what changes the card or takes over the machine, when to ask first) and
troubleshooting. Claude Code picks it up automatically in this project. Other agents can load
the folder as a skill, with the tools installed on the PATH.

Each release also has the skill as `m65fs-skill-X.Y.Z.zip`. To use it in every project with
Claude Code, unpack it into your personal skills folder:

```sh
unzip m65fs-skill-0.4.1.zip -d ~/.claude/skills/     # creates ~/.claude/skills/m65fs/
```

## Finding and fixing fragmented files

Files written by other tools (or copied with a card reader) can be fragmented. The `Defrag`
tool first lists them, and changes the card only when asked:

```sh
m65.defrag                           # report only (read-only)
m65.defrag --fix                     # defragment the listed files
M65_IMAGE=card.img m65.defrag --fix  # an SD card image
```

```
scanning m65:/ ...
276 files in 23 directories
fragmented directory (fine, not changed): m65:/amiga/adf (2 fragments)
1 fragmented file(s):
    3 fragments  293.0 KiB  m65:/M65FSTEST/Frag Test.bin
run again with --fix to defragment them
```

Defragmenting a file copies its clusters into one free contiguous run, points the directory
entry at the copy and then frees the old clusters. Content, size, timestamps and attributes
stay the same, and the same crash-safe order applies as for writes. Each file needs a free run
of its own size; files without one are skipped and reported. Fragmented directories are listed
but left alone, since the hypervisor follows directory chains. A scan of a full card takes
about 5 s. Exit status: 0 = no fragmented files (left), 1 = some remain, 2 = error.

The same two steps are available as an API:

```java
Defragmenter.Report report = Defragmenter.scan(fs);                  // read-only
List<Defragmenter.Result> results = Defragmenter.defragment(fs, report.paths(), System.out::println);
```

`Fat32Volume.defragment(entry)` does one file at the lower level.

## Directories with too many files for a core

The file browsers of cores have a limit: the C64 core, for example, warns about a directory
with more files than it can load (about 300 to 600 entries). `m65.dsplit` moves the files of
such a directory into subdirectories by name, as few as the limit (`-m`, default 250) allows
and as evenly filled as the names allow. Where one letter alone has too many files, it goes
by the next letter:

```sh
m65.dsplit -r --dry-run m65:/c64/prg # the plan for every directory below /c64/prg
m65.dsplit -r m65:/c64/prg           # do it
m65.dsplit ~/c64/prg                 # a local directory (no MEGA65 needed)
```

```
m65:/c64/prg/S: 1219 files into 6 directories
  S0-Sg     210 files  (S1 Demo.prg ... Sgx Test.prg)
  Sh-Sl     214 files  (Shape Editor.prg ... Slide Show.prg)
  Sm-So     131 files  (Small Tool.prg ... Sound Board.prg)
  Sp        221 files  (Space Sample 1.prg ... Sprite Viewer.prg)
  Sq-St     231 files  (Square Fill.prg ... Stripes.prg)
  Su-Sz     212 files  (Sum Up.prg ... Sz Last.prg)
```

Subdirectories that are already there stay. On the card only directory entries change, in one
session (8,000 files in about 1.5 minutes); if a new directory's name is taken, nothing is
moved. A directory is a card path (`m65:/DIR`) or a local one (a plain path).

## Screen shots as text

`m65.petsciishot` prints the MEGA65's text screen as Unicode text, in colour on a terminal
(`--color`/`--no-color` to choose; plain text when piped). It reads the screens of C64 mode
(40×25) and of BASIC 65 (80×25, 40×25, 80×50), including PETSCII graphics (some only exist in
Unicode's "Symbols for Legacy Computing"; your terminal font decides how they look).

* The hypervisor's Ethernet trigger resets the VIC registers before m65fs runs, so the layout
  comes from the ROM's own variables, which the transfer helper saves when it starts. Screens
  a program set up itself can't be read.
* The case can't be told for the same reason: upper case/graphics unless `--lower`.
* `m65.petsciishot` quits the helper after the shot if a frozen program can continue: with a
  hypervisor that freezes on the trigger the MEGA65 continues exactly where it was, even in the
  middle of a running program (about 0.8 s in all); otherwise the transfer screen stays
  (`M65_RESUME=1`: reset into the mode it found, C64 or MEGA65).
* The helper saves the screen only when no helper ran before: after another tool left its
  helper running, press RUN/STOP on the MEGA65 first ("no screen saved").
* The 80×50 screen lies in the helper's write cache: shoot it before copying to the card.

## Live output: `m65.tail`

A program started by `m65.run`, in MEGA65 or C64 mode, finds a printer on device 4 whose output goes to
this computer: `OPEN 4,4:CMD 4` sends everything it prints from then on, `PRINT#4,...` single
lines, and `m65.tail` shows them as they arrive. That replaces the screen, as with a printer;
`OPEN 4,4,1` (secondary address 1) is a tee: the screen shows it as well. `m65.tail` shows the lines with colours and reverse video on a terminal
(`--color`/`--no-color`; `--lower` for the lower case set, which `CHR$(14)` also switches to).
Each line is one UDP datagram, sent by the MEGA65 itself while the program runs on: nothing
stops it, nothing scrolls away, and it is a little faster than printing to the screen.

```
m65.tail &                           # in another terminal, until Ctrl+C
m65.run bench.bas                    # 10 OPEN 4,4:CMD 4 ... 900 PRINT#4:CLOSE 4
```

* Only what goes through the KERNAL's output on device 4: `PRINT`, `LIST`, `DIR` after `CMD 4`,
  also typed at READY. Not what a program POKEs or DMAs into the screen (`m65.petsciishot`
  for that), not after RUN/STOP + RESTORE (until the next `m65.run`), not with `--jump`.
* C64 mode (`--basic=2`, $0801 programs): the driver lies above the C64's 64 KB, out of reach of
  C64 programs; BASIC keeps all its 38911 bytes. Only an 85-byte stub sits at $02A7-$02FB, which
  the C64 KERNAL and BASIC don't use (some C64 programs do: `--no-tail`). At the C64's 1 MHz it
  costs about 9 ms per line (100 lines of 34 characters: 5.5 s on the screen, 2.2 s to the PC
  only, 6.4 s both).
* `m65.run --no-tail` leaves device 4 to a real printer.
* The datagrams go to UDP port 4511 on this computer; a firewall must let them in. Lost ones
  are reported (`[m65.tail: 2 datagram(s) lost]`). See [docs/mega65-code.md](docs/mega65-code.md#network-printer-netprintprg-836-bytes).

## Live screen: `m65.mirror`

`m65.run --mirror` starts a BASIC 65 program with the screen mirror switched on: the MEGA65
sends its text screen to this computer whenever it changes, and `m65.mirror` shows a live copy,
in colour on a terminal. Only rows that changed are sent, and a scroll as a scroll; the rows
that scroll off the top of the MEGA65's screen go into the terminal's scrollback, above the live
copy, so everything the program printed can be scrolled back to and searched with the
terminal's own means (`--no-scrollback`: a screen of its own instead, as a full-screen program).

```
m65.mirror &                         # in another terminal, until Ctrl+C
m65.run --mirror game.bas            # 25 updates a second (--ticks=N: N, 1-60)
m65.run --mirror                     # no program: BASIC at READY, with the mirror on
m65.mirror --ticks=50                # change the rate of the running mirror, live
```

* MEGA65 mode, text screens up to 80 columns and 50 rows, with colours (tested: 40×25,
  80×25 and 80×50, ESC 4/8/5 or `PRINT CHR$(27)"5"`, also switching between them while it
  runs, line for line the same as `m65.petsciishot`); it comes with the network printer (not with `--no-tail`). `POKE $1600,N` switches it on (a tick every N-th interrupt) or off (0) from the program.
* **Rate:** a tick every N-th interrupt (50 a second PAL, 60 NTSC), so `--ticks=N` (ticks a
  second, 1-60) rounds: 25 (the default; 30 with NTSC), 50, 17, 10, 5 ... `m65.mirror --ticks=N`
  changes it on the running mirror, without a reset, and keeps it there while it runs (after
  a reset, too): it sends a small datagram to the MEGA65 (UDP port 4510, to all nodes like the
  key frames), which the mirror reads from the Ethernet controller's receive buffer at its next
  tick. Its row datagrams carry the rate, so the status line shows it.
* It costs the program time: a tick hashes every row (about 4 ms at 40 MHz), and printing as
  fast as BASIC can (2000 lines) takes 20 % longer. A tick waits while the editor is scrolling
  (so it never sees half a scroll), and printing a screenful between two ticks makes one
  (so the scrollback misses no line).
* Each tick also sends one row again, in turn. Besides, m65.mirror asks for every row when it
  starts and after a lost datagram (a control datagram like `--ticks`, at most every 2 s), so
  the screen is complete after one tick, also at low rates (rows not received yet are blank).
  The datagrams go to UDP port 4512.
* A faint line, `── ▲ scrollback ─ screen ▼ ──`, separates the live screen from the scrollback
  above it. It is redrawn with the screen, so it never goes into the scrollback itself; at the
  end it stays above the last screen.
* Below the screen a line in the same style, `── 25 ticks/s ─ 25 datagrams/s ─ 0 lost ─ 5 scrolls ─ 80×25 ──`,
  shows the mirror's rate, the datagrams per second (a still screen: one a tick; scrolling and
  changes: more; over the last 5 seconds, rounded to two digits, so that it stays still),
  datagrams lost, scrolls and, last, the text mode (columns × rows); at the end, the total of
  datagrams. In 40 columns it is as wide as it needs (up to the terminal's width).

### Typing on the MEGA65: `m65.mirror -i`

With `-i` (`--interactive`) what you type in m65.mirror's terminal goes to the MEGA65's
keyboard, so the live screen above becomes a console: `m65.run --mirror -i list prog.bas`, then
`m65.mirror -i`, and edit or run it from here.

* If no screen comes within 2 seconds (the mirror isn't on), m65.mirror -i offers a reset:
  RETURN resets the MEGA65 into BASIC with the mirror on (as `m65.run --mirror` without a
  program; what runs is lost), any other key goes to the MEGA65 as always. It can't switch the
  mirror on in a running program: everything written to its memory through the hypervisor is
  undone when the program resumes.

* `m65.reset` (MEGA65 mode) while an m65.mirror runs on this computer loads the mirror again,
  so the view goes on with BASIC's new screen (other tools that reset, such as `m65.boot`,
  don't; `m65.run` needs `--mirror`).

* The keys go over Ethernet as the PS/2 key events the MEGA65's Ethernet controller takes in
  remote-control mode (SHIFT+£, as for everything in m65fs): no code on the MEGA65, nothing
  stopped. They reach any program in either mode, even where the screen mirror doesn't run (C64
  mode, machine code).
* Characters are typed as on the machine: lower case letters unshifted, upper case with SHIFT
  (graphics in the upper case set), `"` is SHIFT+2, `^` is ↑, `_` is ←, `\` is £.
* Keys: RETURN, Backspace (DEL), Tab, the cursor keys, Home (Shift+Home: CLR), F1-F8 (F2 =
  SHIFT+F1 and so on), F9-F12 (F9, SHIFT+F9, F11, SHIFT+F11), Esc = RUN/STOP, PgUp = RESTORE,
  Insert = £, Delete = ↑ (as with a PS/2 keyboard), Ctrl+letter = CTRL+letter, Alt+key =
  MEGA+key (the C= graphics; Alt+1-8: colours 9-16). Ctrl+C quits.
* A key stays down in the core until its release frame comes, even across resets, and a key
  left down that way blocks RUN/STOP (the KERNAL then takes it for SHIFT+RUN/STOP). So
  m65.mirror -i releases all the keys it types when it starts, after a second without typing,
  and when it ends.
* What you type shows on the MEGA65's screen above, at its cursor, as soon as the MEGA65 has it
  (there is no local echo).
* The keyboard scanner takes about 25 keys a second (a key 20 ms down, 20 ms up; RUN/STOP and
  RESTORE 100 ms, as the KERNAL looks at them only once per interrupt): faster ones
  are queued, and the line below the screen shows how many are left. Each key event is sent twice,
  and m65.mirror releases every key when it ends, so none is left held down.

## Typing BASIC lines: `m65.run -i`

`m65.run -i LINES` resets into MEGA65 mode and types LINES, as if typed on the keyboard: BASIC
65 runs them in immediate mode (direct mode), and lines with a number go into the program.
With a program, the lines are typed after it is loaded, in place of `RUN`.

```
m65.run -i 'dir'                                 # list drive 8
m65.run -i 'for i=1 to 10:print i:next'          # one line, with several statements
m65.run --mirror -i list game.bas                # load game.bas, LIST it, watch with m65.mirror
printf '10 print "hi"\nrun\n' | m65.run -i -     # the lines from standard input
```

* `-i` may come more than once; a value may hold several lines; `-i -` reads standard input
  up to its end (at a terminal: Ctrl+D), then the MEGA65 gets all of it. Each line ends with RETURN, and blank lines are skipped. A line may be up to
  160 characters, the editor's limit.
* The lines are written as in a `.bas` file: control codes as `{clr}`; letters outside strings
  in the character set's case (`--lower` for the lower-case set).
* The keys are typed ahead: whenever BASIC 65's keyboard buffer is empty, up to 10 more go in.
  Whatever reads the keyboard gets them: the editor, or the program's `GET` and `INPUT` after a
  `RUN`.
* MEGA65 mode only. The code that types them comes with the network printer, so not with
  `--no-tail`. There is room for 13,312 characters.

## Booting disks and running programs

The `launch` package uses the hypervisor's Ethernet remote control and m65fs' ethlets to start
software. Every launch takes over the machine.

```java
try (var fs = (Mega65FileSystem) FileSystems.newFileSystem(URI.create("mega65://auto/"), Map.of())) {
  Files.copy(Path.of("game.d81"), fs.getPath("/GAME.D81"), StandardCopyOption.REPLACE_EXISTING);
  fs.closeAndBoot(fs.getPath("/GAME.D81"));       // mount, reset, load and run the first program
}
```

* **`closeAndBoot(image)`** reads the D81's directory from the card and picks its first
  program. The mode follows the program's load address: `$2001` boots in MEGA65 mode, anything
  else in C64 mode (as with `GO64`). `closeAndBoot(image, MachineMode.C64)` forces a mode. The
  method returns what it started, e.g. `boot GAME.D81: "GAME" ($0801) in C64 mode`.
  * **C64 mode:** the reset mounts the image. A 113-byte loader
    (`src/main/asm/c64boot.a`) then does `LOAD"name",8,1` and types `RUN`, exactly as a
    user would. Programs that start themselves during the load (autostart tricks) work too.
  * **MEGA65 mode:** the reset happens without a disk, and a one-line BASIC 65 program does
    `SYS addr:RUN"name"`. The code at addr attaches the image through the hypervisor, as the
    freezer does (BASIC's `MOUNT` from a subdirectory makes the next reset end in
    `?FILE NOT FOUND`).
* **`BasicTokenizer.tokenize(text, dialect, charset)`** turns BASIC text into a program file, the
  reverse of `BasicLister` (`m65.cat -b`): both use the same tables (`BasicTables`), so a listing
  tokenizes back byte for byte. The editor's rules: keywords anywhere outside strings, `REM`
  and `DATA` (`TOTAL` is `TO` + `TAL`), the longest match (`LOG10`, `FOREGROUND`), control codes
  as `{clr}` or `{$93}`. Checked against petcat and against `LIST` on the MEGA65 (BASIC 65 and
  C64 BASIC 2). `m65.run FILE.bas` and `m65.cp --basic=N` use it.
* **`closeAndRun(prg, options)`** or **`Mega65Launcher.runPrg(target, prg, options)`** loads a
  program file straight into memory; nothing is written to the card. A `$0801` program runs in
  C64 mode, a `$2001` program in MEGA65 mode. Options cover mounting a D81 at the same time,
  PAL/NTSC, not running the program, or `withJump(address)` for machine code at other
  addresses.
* **`closeAndReset(mode)`** or **`Mega65Launcher.reset(...)`** resets the machine. A MEGA65-mode
  reset also **detaches drive 0**, which the soft reset at the end of a normal session doesn't.
* **`D81Image`** reads a D81 directory (names, types, load addresses), from a local file or
  from an image on the card.

The `closeAnd…` methods end the session without its quit (and its soft reset). Right after a
reset the hypervisor can ignore the trigger for several seconds, so the trigger is retried
for up to about 15 s.

## Errors

* `Mega65TimeoutException` (an `IOException`): the MEGA65 didn't answer within `timeout`,
  despite retransmissions. Discovery failure is an `IOException` with a hint about remote
  mode.
* Interrupting a thread that waits for the MEGA65 throws `InterruptedIOException` at once,
  and the interrupt flag stays set.
* **After a communication failure the file system can't be used any more.** The helper's
  state and the cached FAT may no longer match the card, so every later operation throws an
  `IOException` whose cause is the original error. Close it (a quit is still attempted, with a
  short deadline) and open a new one. The on-card write order is data, then FAT, then
  directory entry, then freeing old clusters. So an interrupted operation leaves at worst lost
  clusters, or a moved file listed twice, and never a directory entry pointing to unwritten
  data. `fsck.fat` can clean up lost clusters.
* Standard NIO exceptions are used where they apply: `NoSuchFileException`,
  `FileAlreadyExistsException`, `DirectoryNotEmptyException`,
  `ReadOnlyFileSystemException`, `ClosedFileSystemException`, and so on.

## Logging

The library logs through `System.Logger` (JUL by default) and prints nothing at the default
level. Use `DEBUG` for sessions, bootstrap and write layouts, and `TRACE` for individual
retransmissions. With JUL:

```properties
handlers = java.util.logging.ConsoleHandler
java.util.logging.ConsoleHandler.level = FINE
io.github.paw.m65fs.level = FINE
```

`RemoteSdSession.retransmissions()` reports the number of retransmissions.

## Lower layers

The packages below `nio` are public, so they can be used on their own:

| Package | Contents |
|---|---|
| `transport` | `UdpLink`, `SlidingWindow`, `Mega65Locator` (discovery), `Target` |
| `etherload` | Hyperrupt trigger, ethlets, helper bootstrap, resets and jumps (`Etherload`) |
| `launch` | `Mega65Launcher` (boot disks, run PRGs, reset), `D81Image`, `MachineMode` |
| `tools` | `M65fs`: the `m65.*` command line tools (the jar's main class) |
| `remotesd` | `RemoteSdSession`: sectors, peek, mount, working directory, quit; `RemoteSdBlockDevice`; `Mega65Finder` (the tools' way of finding the MEGA65, remembered address) |
| `block` | `BlockDevice`, image files, caching, fail-fast wrapper |
| `fat32` | `Fat32Volume`: the complete FAT32 implementation on any `BlockDevice` |
| `cbm` | Commodore disk images: formats, `CbmVolume` (read, write, BAM, check), `EmptyImage`, `Petscii` and `PetsciiText` (text both ways), `BasicLister` and `BasicTokenizer` |
| `cbm.nio` | Disk images as NIO file systems (`d64:` … `d82:`), see [Disk images](#disk-images-in-java) |

## Building

```sh
./mvnw verify            # build + offline tests (simulated MEGA65, image files)
```

Test images are made with `mkfs.fat` (dosfstools). Tests compare results with `mtools` and
check every image with `fsck.fat -n`. If those tools are missing, the tests that need them
are skipped.

### Hardware tests

These tests are tagged `hardware` and only run with the `hardware` profile. Each test that
changes something needs its own opt-in flag:

```sh
./mvnw test -Phardware                                     # discover, read-only checks
./mvnw test -Phardware -Dm65.bootstrap=true                # + upload helper, hello/quit
./mvnw test -Phardware -Dm65.write=true -Dm65.testdir=M65FSTEST   # + writes and defrag inside /M65FSTEST (create it first)
./mvnw test -Phardware -Dm65.mount=true                    # + writes /M65FS.D81, mounts it, deletes it
./mvnw test -Phardware -Dm65.boot=true                     # + boots C64 and MEGA65 disks, runs PRGs
./mvnw test -Phardware -Dm65.freeze=true                   # + frozen registers: peek and poke them in freeze slot 0 (HICKUP.M65)
```

`-Dm65.target=fe80::…%if` skips discovery. The write tests stay inside the given top-level
directory, which must already exist. They check that the FAT outside it is byte-identical
afterwards.

### Releasing

GitHub Actions build and test every push (`.github/workflows/ci.yml`): the offline tests, the
bundled MEGA65 code against its sources, and the native binary on all four platforms. A
release is a tag:

1. In `CHANGELOG.md`, rename `## Unreleased` to `## X.Y.Z (date)` and commit.
2. `git tag vX.Y.Z && git push origin vX.Y.Z`.

`.github/workflows/release.yml` then builds the jar and the four native binaries with that
version and publishes them as a GitHub release, with the changelog section as release notes.
It refuses to run if the changelog has no section for the version.

### Blobs

`src/main/resources/io/github/paw/m65fs/blobs/` holds:

* the three ethlets `ethlet_echo.bin`, `ethlet_load.bin` and `ethlet_start.bin`
  (`src/main/asm/ethlets/`);
* the transfer helper `helper.prg` (`src/main/asm/helper/`);
* the C64 disk boot loader `c64boot.prg` (`src/main/asm/c64boot.a`).

All of it is m65fs' own 45GS02 assembly, described in `docs/mega65-code.md`. Rebuild it with
`tools/build-blobs.sh`, which needs only ACME 0.97 or newer.

## Related projects

* [m65kio](https://github.com/woepaul/m65kio): the MEGA65's SD card in KDE's Dolphin, as a
  KIO worker for `m65:/` URLs. It uses the m65fs library, compiled with GraalVM into a shared
  library (`libm65fs.so`), behind a thin C++ plugin.

## License

GPL-3.0, see `LICENSE`.
