# Commodore disk images (D64, D71, D81, D80, D82) for m65fs M11

The on-disk formats of the 1541, 1571 and 1581 disk images, and the design for reading and
writing them as Java NIO file systems (milestone M11, `PLAN.md` §2.7). This document plays
the role that the FAT32 analysis in `PLAN.md` Part 1 played for the card: what the bytes mean,
what a real drive does, and how m65fs implements it.

**Sources.** The "emulator file formats" chapter of VICE's manual (`vice/doc/vice.texi`,
sections D64, D71, D81, contributed by Peter Schepers) and VICE's virtual drive
(`vice/src/vdrive/vdrive-bam.c`: BAM layouts, allocation). Local sparse clone:
`~/Labs/vice` (github.com/VICE-Team/svn-mirror). Every layout fact below was checked on images
written by VICE 3.10's `c1541` (`/usr/bin/c1541`, installed here). This text is written from
scratch; no VICE code or prose is copied (VICE is GPL-2+, m65fs GPL-3).

## 1. What all three formats share

### Sectors and images

- A disk is addressed by **track** (from 1) and **sector** (from 0); every sector holds 256
  bytes. An image is all sectors, track by track, sector by sector, nothing else:
  `offset(t, s) = 256 * (sectors on tracks 1 .. t-1 + s)`.
- Optionally an **error block** follows: one byte per sector, in the same order (the 1541
  controller's error code for that sector on the original disk; 1 or 0 = no error). The image
  size tells whether it is there (table in §2). m65fs reads around it and keeps it unchanged.

### Chains (files and directory)

- Every sector of a file or of the directory starts with a **link**: next track, next sector.
  The payload is the remaining 254 bytes.
- **Track 0 ends a chain.** In the last sector, the "sector" byte is the index of the last
  used byte (2 .. 255), so that sector holds `link_sector - 1` bytes. A file of `n` sectors has
  `254 * (n - 1) + (last - 1)` bytes (checked: 3000 bytes = 12 sectors, last link 207).
- The **directory entry's block count** is what `DIR` shows; real images sometimes have it
  wrong. Sizes come from the chain; the block count is written correctly but never trusted.

### Directory

- A **header sector** (disk name, ID, DOS type; on D64/D71 also the BAM), then a chain of
  **directory sectors** with 8 entries of 32 bytes each. The first directory sector is fixed
  per format (§2). Always start there, not where the header's link points (that link should
  agree, but real disks exist where it doesn't).
- Readers follow the chain wherever it goes (some disks extend the directory off the
  directory track). **Writers never extend it off the directory track**: a real drive writes
  the final entry of a new file to the directory track regardless and corrupts such disks.
- Directory entry (32 bytes):

  | Offset | Meaning |
  |---|---|
  | $00-$01 | Link of the directory sector (meaningful only in the sector's first entry; $00 $00 in the others) |
  | $02 | File type byte (below) |
  | $03-$04 | Track/sector of the file's first sector (of a partition, on D81) |
  | $05-$14 | File name, 16 bytes PETSCII, padded with $A0 |
  | $15-$16 | REL: first side sector (D81: super side sector); else 0 |
  | $17 | REL: record length; else 0 |
  | $18-$1D | Unused, except GEOS (D81: $1C-$1D hold the new chain during SAVE/OPEN; write 0) |
  | $1E-$1F | Size in sectors, low/high |

- **File type byte:** bits 0-3 the type, 0 DEL, 1 SEQ, 2 PRG, 3 USR, 4 REL, 5 CBM (D81 only:
  partition or subdirectory); bit 5 is set only during a `SAVE@` replacement; bit 6 **locked**
  (`DIR` shows `<`); bit 7 **closed** (clear: an unfinished "splat" file, shown as `*`).
  Values 6-15 are invalid (the drive treats them inconsistently).
- **A scratched entry has type byte $00.** A closed DEL file is $80 and is a real, visible
  entry (often used as a separator line in listings). A new entry goes into the first slot
  with type $00. If the directory is full, the next free sector on the directory track (with
  the directory interleave) is appended to the chain; when the directory track is full the
  disk is full for new names, even with free blocks elsewhere.

### BAM (block availability map)

- Per track: a **free count** and a **bitmap**, one bit per sector, bit set = free, sector 0
  in bit 0 of the first bitmap byte (least significant bit first). Bits beyond the track's last
  sector are 0 (allocated). Where the counts and bitmaps sit differs per format (§2).
- "Blocks free" in `DIR` is the sum of the counts **without** the directory track (D71 also
  without track 53). The directory track's own sectors are allocated in the BAM.
- The **DOS version byte** in the header (D64/D71 $41 `A`, D81 $44 `D`) acts as soft write
  protection: any other value except $00 makes a real drive refuse to write. m65fs honours that
  (read-only, with a clear message).

### How a real drive allocates (m65fs does the same, so images look drive-written)

- **First sector of a new file:** search outwards from the directory track, alternating below
  and above it (directory track - 1, + 1, - 2, + 2, ...), never the directory track itself,
  and take the first free sector of the first track that has one, starting at sector 0.
  (On all three formats a new disk's first file starts on the track below the directory
  track: 17/0 on D64/D71, 39/0 on D81.)
- **Next sector of a file:** `s + interleave` on the same track, wrapping as the drive does:
  if `s + interleave >= sectors on the track`, subtract the track's sector count and, unless the
  result is 0, subtract 1 more (D64: 17/20 + 10 = 17/8, not 17/9). From there, the first free
  sector on that track counting upwards with wrap-around. If the track is full: continue on
  the next track away from the directory track (downwards below it, upwards above it) with the
  same interleave step; when that side is exhausted, jump to the other side of the directory
  track and continue there (up to three passes in total, as the DOS does).
- **Interleave:** D64 files 10, directory 3; D71 files 6 (native mode), directory 3; D81 1 for
  both (the 1581 buffers whole tracks). Checked: D64 17/0, 17/10, 17/20, 17/8, ...; D71
  17/0, 17/6, 17/12, 17/18, 17/2, ...; D81 39/0, 39/1, 39/2, ...
- **Delete (scratch):** type byte to $00, all sectors of the chain freed in the BAM.
- **Order of writes for a crash-safe change** (m65fs's rule, not the drive's): new data
  sectors first, then the directory sector, the BAM last; an overwrite allocates the new chain,
  switches the entry over, and only then frees the old chain.

### Names

- 16 bytes of PETSCII, padded with $A0 (shifted space). Disk name 16 bytes, disk ID 2 bytes,
  DOS type 2 bytes (`2A` for 1541/1571, `3D` for 1581).
- Names are exact byte strings: case matters, and the drive allows bytes that are awkward on a
  PC, notably `/` ($2F) and `:` ($3A), plus control codes and graphics characters.

### Not supported (decided 2026-11-28: out entirely)

- **REL files** (side-sector record files) and **GEOS VLIR** files (records in chains of their
  own; GEOS type in byte $18 non-zero and structure $17 = 1): not listed, never written; their
  sectors stay allocated and untouched when the image is changed, and their names count as
  taken. Sequential GEOS files (structure 0: one chain plus an info block at $15/$16) are files
  like any other since 2026-11-29: a delete also frees the info block, and a rename or type
  change keeps bytes $15-$1D. Their names are ASCII (GEOS writes mixed case): bytes $20-$7E
  show as ASCII (`/` as `∕`, `_` as `←`), the rest as in PETSCII names; a rename writes ASCII.
  They aren't overwritten (the info block would no longer fit the content).
- Also left alone: non-directory D81 partitions (CBM entries that don't meet the subdirectory
  rules, §2.3), the C128 boot sector (1/0 on D64/D71) and the 1581 auto-boot file
  (`COPYRIGHT CBM 86`): preserved, not shown specially.

## 2. Where the formats differ

| | D64 (1541) | D71 (1571) | D81 (1581) |
|---|---|---|---|
| Tracks | 35 (variants: 40, 42) | 70 (two sides of 35) | 80 |
| Sectors per track | 1-17: 21, 18-24: 19, 25-30: 18, 31-35 (and 36-42): 17 | side 1 (36-70) repeats side 0 | 40 everywhere |
| Sectors | 683 (40 tr.: 768, 42 tr.: 802) | 1366 | 3200 |
| Image size | 174848; with errors 175531 (40 tr.: 196608 / 197376; 42 tr.: 205312 / 206114) | 349696; with errors 351062 | 819200; with errors 822400 |
| Directory track | 18 | 18 (only; track 53 is not a directory) | 40 |
| Header | 18/0 (with the BAM) | 18/0 (with the side-0 BAM) | 40/0 (no BAM) |
| BAM | 18/0, $04-$8F: 4 bytes per track (count + 3-byte bitmap) | side 0 as D64; side 1: counts in 18/0 $DD-$FF, bitmaps in 53/0 (3 bytes per track from $00) | 40/1 tracks 1-40, 40/2 tracks 41-80; 6 bytes per track (count + 5-byte bitmap) from $10 |
| First directory sector | 18/1 | 18/1 | 40/3 |
| Max. entries | 144 (18 sectors x 8) | 144 | 296 (37 x 8), more in subdirectories |
| Interleave files / directory | 10 / 3 | 6 / 3 | 1 / 1 |
| Name, ID, DOS type in header | $90, $A2, $A5 | $90, $A2, $A5 | $04, $16, $19 |
| DOS version byte | $41 at $02 | $41 at $02, $03 = $80 (double-sided) | $44 at $02 |
| Not counted as free | track 18 | tracks 18 and 53 | track 40 |
| Subdirectories | no | no | yes (partitions, §2.3) |

### 2.1 D64

- Header 18/0: link to 18/1, DOS version, unused byte, BAM for tracks 1-35, disk name ($90,
  padded $A0), $A0 $A0, disk ID ($A2-$A3), $A0, DOS type `2A` ($A5-$A6), $A0 filler to $AA,
  then zeros.
- **40-track variants** store the BAM of tracks 36-40 in different places: SpeedDOS at
  $C0-$D3, DolphinDOS at $AC-$BF (4 bytes per track each), PrologicDOS right after the normal
  BAM at $90-$A3 and moves name and ID to $A4 onwards. The image size doesn't say which one;
  m65fs recognises SpeedDOS and DolphinDOS by plausible entries in their area (count matching
  the bitmap), reads all variants as far as it can tell them apart, and writes only standard
  35-track images and 40-track SpeedDOS/DolphinDOS ones. 42-track and PrologicDOS images are
  read-only.

### 2.2 D71

- Side 0 (tracks 1-35) is a complete D64 layout, so a 1541 can read the first side.
- 18/0 byte $03 = $80 marks the disk double-sided. The free counts of tracks 36-70 sit in
  18/0 at $DD-$FF (one byte per track; the drive keeps only one BAM sector in memory and still
  wants the total for `DIR`); their bitmaps are in 53/0, 3 bytes per track starting at $00
  (track 36 at $00, track 70 at $66). The rest of track 53 is marked allocated and unused (its
  free count is 0). Checked on a `c1541` image.
- Allocation searches up to 52 tracks away from track 18, i.e. into side 1 (track 53 is full,
  so it is skipped naturally).

### 2.3 D81

- Header 40/0: link to 40/3, $44 `D`, $00, disk name at $04 (16, $A0 padded), $A0 $A0, disk
  ID at $16-$17, $A0, DOS version `3` at $19, disk version `D` at $1A, $A0 $A0, rest zeros.
- BAM sectors 40/1 and 40/2: link (40/1 points to 40/2; 40/2 has $00 $FF), version `D`, its
  ones' complement $BB, disk ID (same as in 40/0), an I/O byte ($C0 from `c1541`: verify and
  header CRC check), the auto-boot flag, 8 reserved zeros, then 40 entries of 6 bytes from $10.
  Checked: track 40's entry on a fresh disk is $24 $F0 $FF ... (36 free; header and BAM sectors
  0-3 allocated).
- **Partitions and subdirectories:** an entry of type 5 (`CBM`) reserves a linear range of
  sectors (start t/s, size in sectors; no chain). It is a **subdirectory** if it starts at
  sector 0 of a track, its size is a multiple of 40, it is at least 120 sectors (3 tracks), and
  it doesn't start on or cross track 40. A subdirectory is a small disk of its own: its header
  is at sector 0 of its first track, its two BAM sectors at sectors 1 and 2 (same layout as
  40/1, 40/2; only the partition's sectors are free there, everything else allocated), its
  directory starts at sector 3. Subdirectories can nest. Whether an area was actually formatted
  as a directory can only be seen from its header (DOS version `D`, BAM signature).
- For NIO, subdirectories are directories: `x.d81:/TOOLS/README`. `mkdir` creates a partition
  that meets the rules and formats it; it needs 3 whole free tracks in a row on one side of
  track 40.

### 2.4 D80 and D82 (PET: 8050, 8250 / SFD-1001; added 2026-11-29)

Same sectors, chains, directory entries, names and file types as above; the differences, all
in `D80Format` / `D82Format` (checked against `c1541` images, byte for byte):

- Tracks 1-39: 29 sectors, 40-53: 27, 54-64: 25, 65-77: 23; the D82 repeats them for its second
  side (tracks 78-154). 533248 / 1066496 bytes (2083 / 4166 sectors).
- Header 39/0: link to the first BAM sector (38/0), DOS version `C`, disk name at $06 (16 bytes),
  $A0 $A0, ID at $18, $A0, DOS type `2C` at $1B, $A0 to $20. Directory from 39/1 (224 entries),
  directory interleave 1; no subdirectories.
- BAM on its own track 38, every third sector: 38/0 and 38/3 (D82 also 38/6, 38/9), each covering
  50 tracks: link to the next BAM sector (the last one to 39/1), `C`, $00, lowest track, highest
  + 1, then per track a free count and a **4-byte** bitmap. The rest of track 38 holds files: a
  new disk's first file starts at 38/1.
- File interleave **6** (8050) and **5** (8250): VICE's manual says 1, its drive code and `c1541`
  use 6 and 5, and so does m65fs.
- Names: the same rules; only the glyph of $5C differs on a PET (`\\` instead of `£`), the mapping
  stays the C64's (a `"charset": "pet"` could come later, also for national PET character sets
  such as the Swedish one, where `[` is `Ä`).
- `m65.cat -b` lists PET BASIC 4 ($0401: BASIC 2 plus the disk commands at $CC-$DA).

## 3. Design for m65fs

### 3.1 One provider base, three thin providers, the differences in format classes

The NIO side (paths, channels, attributes, directory streams, file stores) is **the same for
all three formats**; nothing in it depends on 21 vs 40 sectors per track. The differences are
all in the on-disk format: geometry, where header, BAM and directory sit, how the BAM is
encoded, interleaves, which header offsets hold name and ID, variants, and D81's
subdirectories. So:

```
io.github.paw.m65fs.cbm                       (format layer, no NIO; like fat32/)
  CbmFormat (sealed, abstract)               geometry, directory/header/BAM locations, interleaves,
    D64Format, D71Format, D81Format          header offsets, BAM codec, blocks-free rules, variants,
                                             subdirectory support; probe(image size) -> format
  SectorImage                                256-byte sectors over a SeekableByteChannel: cache,
                                             dirty set, error block kept, commit in safe order
  Bam                                        free counts + bitmaps through the format's codec
  DirEntry, Directory, Chain                 entries, directory chains, file chains
  Allocator                                  the drive's algorithm (§1), parameterised by the format
  CbmVolume                                  open/list/read/write/delete/rename, validate()
                                             (like fat32/Fat32Volume)
io.github.paw.m65fs.cbm.nio                   (or inside nio/)
  CbmFileSystemProvider (abstract)           all of NIO: newFileSystem(Path/URI/channel), paths,
                                             channels, attributes, file store
    D64FileSystemProvider  scheme "d64"      each: the scheme and its expected CbmFormat,
    D71FileSystemProvider  scheme "d71"      nothing else
    D81FileSystemProvider  scheme "d81"
  CbmFileSystem, CbmPath, CbmFileAttributes, CbmFileStore
```

Why three providers at all, if they are this thin: NIO finds a provider by URI scheme, and a
provider has exactly one scheme. `d64:`, `d71:` and `d81:` match the file extensions, the KIO
protocols (m65kio) and the users' words. Each opens its own format and refuses another one
with a clear message; `newFileSystem(Path)` on the base probes the size and picks the
format. The subclasses name the formats; the format classes encode what distinguishes them.
(One provider for everything would also work, with one scheme such as `cbm:`; rejected,
because it hides the format the user named.)

### 3.2 Opening images

- On a local file: `FileSystems.newFileSystem(Path.of("x.d81"), env)` (opt-in env entry as
  for SD card images) or `D81FileSystemProvider` directly.
- **Inside the card:** the provider works on any `SeekableByteChannel`, so a D81 on the card
  is opened through `Files.newByteChannel(mega65Path, READ, WRITE)`; m65fs reads it on demand
  and, if it was changed, writes the whole image back contiguously when the channel closes
  (800 KB for a D81). Read-only opening never writes.
- Sectors are read on demand and cached (listing a D81 reads about 5 sectors, not 800 KB);
  changes collect in the cache and are written on `close()`/`commit()` in the safe order (§1).
- A D81 that the MEGA65's hypervisor has mounted is not changed behind its back (refuse, or
  unmount first; how to detect it is open).
- One writer per image (a second writable open of the same image is refused).

### 3.3 Paths and names

- `/` is the root; on D81, subdirectories are directories; everything else is flat.
- Names are converted with `tools/Petscii` (to be moved into the library, e.g. `cbm`), the
  **lower/upper case set** by default, as VICE's `c1541` does: PETSCII $41-$5A appear as
  `a`-`z`, so typing `m65.cp x.prg y.d81:/game` stores `GAME` as a C64 in its power-on mode
  shows it. Lookups are exact (case-sensitive), like the drive.
- **Every name round-trips** (decided 2026-11-29; `Petscii.toName` / `fromName`, tested for all
  256 bytes in both sets): one code point per byte and back, so every file that is listed can
  be opened.
  - `/` ($2F, allowed in CBM names, e.g. the GEOS printer driver `ml-92/93`) becomes `∕`
    (U+2215 DIVISION SLASH): it looks the same, and the real `/` stays free as the path
    separator for (D81) subdirectories.
  - Control codes ($00-$1F, $80-$9F: colours, cursor, reverse; used in "directory art") have
    no glyph and would collide if dropped: they become U+E000 + the byte (Unicode's private use
    area), e.g. $05 (white) U+E005. Terminals usually show a box.
  - Bytes that show the same glyph as another one on the machine ($60-$7F as $C0-$DF,
    $E0-$FE as $A0-$BE, $FF as $DE) get U+E000 + the byte too, so the way back is unique; the
    main byte of each pair gets the real character (names typed on a C64 use those).
  - Rejected: `%XX` escapes (clash with URL encoding in KIO), backslash escapes (awkward in
    shells), dropping or `?` (a listed file that can't be opened).

### 3.4 Attributes and file types

- `basic`: size from the chain; directories for D81 subdirectories; times: the format has
  none (except GEOS), so all entries report the image file's last-modified time.
- View `cbm`: `type` (`PRG`, `SEQ`, `USR`, `DEL`), `locked`, `closed` (false for splat
  files), `blocks` (the entry's count), `startTrack`, `startSector`, the raw name bytes.
- Splat files are readable, never written. Locked files can't be deleted or overwritten
  (as on the drive).
- New files are `PRG` unless a type is given (open decision, §4).
- File store: `getTotalSpace`/`getUsableSpace` in blocks x 254 bytes as the drive counts them
  ("blocks free").

### 3.5 New images

- `EmptyImage.create(format, name, id)`: byte for byte as `c1541 -format "NAME,ID"` (tested
  against `c1541`'s images). Default disk name `NEW DISK`, ID `00`, the same for every new image
  (decided 2026-11-29); `m65.touch -n NAME -i ID` chooses others.
- `m65.touch FILE.d81` (card or local) creates one; m65fs's env `formatEmptyImages` does the
  same for any new, empty `*.d64`/`*.d71`/`*.d81` closed on the card, so Dolphin's "new empty
  file" (m65kio) gives a usable image.
- Checked on the MEGA65 (2026-11-29): an image made by `m65.touch` mounts, and `DIR` shows
  `0 "NEW DISK" 00 3D` with 3160 blocks free.
- **`/__HEADER__`** (done 2026-11-30): the disk name, ID and DOS type of an existing image as a
  pseudo-file of three lines (`new disk`, `00`, `3d`, in the file system's character set);
  writing it changes them (a longer name is cut to 16 characters; `CbmVolume.setHeader`; on a D81 the ID in both BAM sectors too, as the
  1581 formats). Deleting it does nothing (a disk always has a header; `Files.copy` between
  providers deletes the target first). Only in the root; D81 subdirectories (partitions) have
  headers of their own, not shown yet.
  - **Names with `_` can't collide with real files:** on the disk any byte may be in a name, but
    no PETSCII byte maps to `_` in `Petscii.toName` ($5F is `←` in both character sets), so
    `fromName("__HEADER__")` fails and no file of any image is shown under such a name. The same
    holds for `\` ($5C is `£`), `^` ($5E is `↑`) and `` ` `` `{` `|` `}` `~` (private-use
    characters); `_` is the easiest to type and needs no quoting in shells or URLs.
  - Not listed (so `m65.cp -r image.d81:/ dir` doesn't copy it as a file), but openable by its
    exact name; env `"listHeader": true` lists it (m65kio, so it shows in Dolphin).

### 3.5a Views of a file as text (done in m65kio, 2026-11-30)

Done differently than sketched below: m65kio offers `FILE.__BASIC__`, `FILE.__TEXT__` and
`FILE.__TEXT_UPPER__` next to the file (unlisted, opened by right-click entries), on the card
and in images, using m65fs's `BasicLister`/`BasicTokenizer` and `PetsciiText` (lossless both
ways). No provider here. The original idea:

A minimal provider whose files are views of one file, mirroring `m65.cat -b`, `-p` and `-P`:
`__BASIC__` (the listing), `__TEXT_LOWER__`, `__TEXT_UPPER__` (PETSCII text in either character
set). m65kio could then open a PRG or SEQ file like a folder and let users read, and later
write, BASIC programs and CBM text files directly in KDE programs. Reading exists
(`BasicLister`, `Petscii`); writing needs the reverse: a BASIC tokenizer (text to tokens, the
`petcat -w` direction, with the same `{clr}`-style names) and Unicode to PETSCII for text. The
`_` names can't collide with real CBM names (see above).

### 3.5b State of writing (M11 step 2, 2026-11-29)

- Done for the root directory of all three formats: create, replace, delete, rename, file type and
  lock flag (`CbmVolume`; NIO: `Files.write`, `delete`, `move` within a directory, `copy`,
  `setAttribute("cbm:fileType" / "cbm:locked")`).
- **Byte-identical to `c1541`**: the fixture steps (tools/make-cbm-fixtures.sh), done by m65fs on an
  empty image, give the same image byte for byte in all three formats (`CbmWriteTest`). That
  includes the drive's buffer reuse: the unused end of a file's last sector keeps what the
  buffer last held there (also from the previous file), so `CbmVolume` keeps one write buffer.
- Each operation is all or nothing (an undo log in `SectorImage`); earlier operations stay.
  `CbmFileSystem` commits after every complete change (a file: when its channel closes).
- Images opened through a channel are read-only unless env `"readOnly": false` (a channel is
  often opened read-only); by path they are writable unless `"readOnly": true`.
- Checked on the card: writing into `/LABS/NEWDISK.D81` in place through m65fs (2.7 s, most of it
  m65fs writing the 800 KB image back contiguously).
- Step 3 (2026-11-29): D81 subdirectories are written like the root: each has its own BAM (on
  its first track) and allocator (around its first track); `createSubdirectory` takes the free
  whole tracks nearest to the parent's directory track, never on or across track 40, and formats
  them; `deleteSubdirectory` (empty only) frees them in the parent's BAM; moving between
  directories is copy + delete. Size: 10 tracks (400 blocks) by default, `m65.mkdir -s BLOCKS`
  (rounded up to whole tracks, at least 3) or the attribute `cbm:tracks` (decided 2026-11-29). No reference from c1541
  (it can't make partitions); checked on the MEGA65 instead (2026-11-29): its 1581 DOS used a
  subdirectory made by `m65.mkdir` (`DSAVE` into it and into the root), and m65fs read back what
  the DOS wrote.
- Names derived for files copied into an image directory (2026-11-29): extension
  `.prg`/`.seq`/`.usr`/`.del` as type, lower case, `_` as `←` ($5F), unmappable as `-`, cut to 16;
  collisions within one command get `#2`, `#3` ... (DOS used `~2`, but PETSCII has no `~`).
- The tools: `x.d81:/` in ls, cat, stat, cp, mv, rm, touch, mkdir, boot (a named program),
  wildcards and completion inside images; the `_s`/`_p`/`_u`/`_d` type suffix.

### 3.6 Testing

- Reference images from `c1541` in both directions: m65fs reads what `c1541 -write` wrote
  (byte-exact contents, names, types); `c1541 -list` and `-read` accept what m65fs wrote;
  images written by both from the same steps are compared sector by sector where the drive
  algorithm determines the layout (same allocation, same interleave).
- `CbmVolume.validate()` after every mutating test, like the FAT32 invariant check: every
  chain ends properly, no sector in two chains, BAM bitmaps match the chains plus the system
  sectors, free counts match the bitmaps, directory entries sane.
- Real images: `~/Labs/mega65/sound.d81`, `~/Labs/mega65/d81/`, the D64/D81 collections on the
  user's card (`/c64/d64/...`, `/c64/d81/...`), read-only.
- Hardware: the MEGA65 mounts and boots a D81 that m65fs wrote (`DIR`, `LOAD`, `TYPE`).

**Checked on the MEGA65 (test round, 2026-11-29).** With BASIC programs run by `m65.run x.bas`
and the screen read by `m65.petsciishot`, and by the user at the machine:

- `DIR` shows everything m65fs wrote, D81 subdirectories as `CBM`, with the same blocks free;
  `LOAD`/`RUN` (also `GO64` and `m65.boot --mode c64`), `TYPE` of a SEQ file.
- The MEGA65 writes into images m65fs made (`DSAVE`, also into a subdirectory after entering
  it); m65fs reads that back, writes again, and `DIR` agrees; `c1541 -validate` changes nothing.
- The PET core reads D80/D82 images m65fs made and programs copied into them.
- 108 images from the user's collections: all list (entries with broken chains show `?`); the
  sequential files of a GEOS disk are listed (VLIR hidden), their ASCII names readable.

**The MEGA65's DOS and DEL files.** Its `DSAVE` reused the directory slot of a closed DEL file
(type byte $80, as `c1541` and m65fs write it) as if it were free: the DEL entry was gone and
its block stayed allocated (an orphan that `c1541 -validate` frees). A 1581 only reuses
scratched entries ($00); the MEGA65's DOS apparently looks at the file type bits only (DEL =
0). On scene disks every save on the MEGA65 eats a DEL separator line and leaks a block. Not an
m65fs matter; a candidate for an upstream report (`docs/upstream-issues.md` #1).

### 3.7 Suggested order

1. Format layer read-only for all three (with variants and the D81 subdirectory structure),
   provider and NIO read-only; `m65.ls`/`m65.cat`/`m65.cp` out of images; the `x.d81:/`
   separator in the tools.
2. Writing (create, overwrite, delete, rename) on D64, D71, D81 root directories; `m65.cp`
   into images; creating empty images (e.g. `m65.mkd81`).
3. D81 subdirectories: writing inside them, `mkdir` (partition + format).
4. Completion into images; m65kio's `d81:`/`d64:`/`d71:` protocols use the same providers.

## 4. Open decisions

1. ~~Escape form for names~~: decided (§3.3). Revisit the private-use characters for control
   codes only if they bother anyone in practice.
2. ~~How to choose the file type when creating~~: decided 2026-11-29. A trailing **`_s`, `_p`,
   `_u` or `_d`** on a name sets the type (SEQ, PRG, USR, DEL) and is not part of the name:
   `m65.cp notes.txt m65:/x.d81:/notes_s` creates the SEQ file `notes`. It is a rule of
   `CbmFileSystem` (so it works in Dolphin through m65kio too), for creating and for finding:
   `notes_s` refers to the file `notes`; writing it replaces `notes` and makes it SEQ. `_` is
   chosen because no CBM name can contain it (§3.3: no PETSCII byte maps to `_`), so there is no
   ambiguity: any other `_` in a name is an error; and it means nothing in shells, URLs or
   Windows (unlike `\ | { } ` + "`" + ` ^ ~`). Commas are ordinary name characters (CBM DOS uses `,s`
   in `OPEN`, but a name may contain commas). Names starting with `__` are reserved for
   pseudo-files. New files without a suffix are PRG; no automatic mapping of PC extensions.
3. **Default character set for names:** lower/upper case set (as `c1541`, recommended above)
   or the upper case/graphics set (as `DIR` looks on a freshly started machine); perhaps an env
   option.
4. **Detecting a mounted D81** on the MEGA65 before writing to it.
5. **Times:** the image file's time for all entries (above), or nothing (epoch 0).
