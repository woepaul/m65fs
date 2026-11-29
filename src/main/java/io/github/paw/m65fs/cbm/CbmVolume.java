package io.github.paw.m65fs.cbm;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.SeekableByteChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A D64, D71 or D81 disk image: its directories, files and BAM. Works on any channel, so an
 * image can be read where it is (a local file, or a file on the MEGA65's card); sectors are
 * read when needed.
 *
 * <p>Visible are the files a program can read as a byte stream: DEL, SEQ, PRG and USR (closed or
 * not), and on a D81 the partitions that are subdirectories. REL and GEOS files and other
 * partitions are left out (decided for M11: not shown, never touched). GEOS files are recognised
 * by their entry (a GEOS file type), not by a signature in the header, which not every GEOS disk
 * has (the MEGA65's GEOS65.D81 doesn't).
 */
public final class CbmVolume implements Closeable {

  private final SectorImage image;
  private final CbmFormat format;
  private final byte[] header;
  private final Map<DirEntry, Long> sizes = new HashMap<>();

  private CbmVolume(SectorImage image) throws IOException {
    this.image = image;
    this.format = image.format();
    this.header = image.read(format.header());
  }

  /**
   * Opens the image behind {@code channel}; its size tells the format. The channel is owned by
   * the volume from now on (closed with it).
   *
   * @throws IOException if the size is no D64, D71 or D81 size, or the header doesn't match
   */
  public static CbmVolume open(SeekableByteChannel channel) throws IOException {
    long size = channel.size();
    var probe = CbmFormat.probe(size).orElseThrow(() -> new IOException(
        "not a D64, D71 or D81 image (" + size + " bytes)"));
    CbmFormat format = probe.format();
    if (format instanceof D64Format d64 && d64.tracks() == 40) {
      var standard = new SectorImage(channel, format, probe.errorBlock());
      format = new D64Format(40, detectExtension(standard.read(format.header())));
    }
    return new CbmVolume(new SectorImage(channel, format, probe.errorBlock()));
  }

  /** Which DOS's BAM a 40-track D64 has for tracks 36-40 (plausible entries in its area). */
  private static D64Format.Extension detectExtension(byte[] header) {
    for (var ext : List.of(D64Format.Extension.SPEED_DOS, D64Format.Extension.DOLPHIN_DOS)) {
      boolean plausible = true;
      boolean any = false;
      for (int i = 0; i < 5 && plausible; i++) {
        int o = ext.offset + 4 * i;
        int count = header[o] & 0xff;
        int bits = Integer.bitCount((header[o + 1] & 0xff) | (header[o + 2] & 0xff) << 8 | (header[o + 3] & 0x01) << 16);
        plausible = count <= 17 && count == bits && (header[o + 3] & 0xfe) == 0;
        any |= count != 0;
      }
      if (plausible && any) {
        return ext;
      }
    }
    return D64Format.Extension.NONE;
  }

  public CbmFormat format() {
    return format;
  }

  /** The disk name (PETSCII, without padding). */
  public byte[] diskName() {
    return strip(Arrays.copyOfRange(header, format.diskNameOffset(), format.diskNameOffset() + 16));
  }

  /** The two-byte disk ID. */
  public byte[] diskId() {
    return Arrays.copyOfRange(header, format.diskIdOffset(), format.diskIdOffset() + 2);
  }

  /** Whether a real drive would refuse to write (a DOS version byte other than its own or 0). */
  public boolean isWriteProtected() {
    int dos = header[2] & 0xff;
    return dos != format.dosVersion() && dos != 0;
  }

  public boolean hasErrorBlock() {
    return image.hasErrorBlock();
  }

  /** The disk's main directory. */
  public Directory root() {
    return new Directory(format.header(), format.firstDirectorySector());
  }

  // ------------------------------------------------------------------ directories

  /** Every used entry of {@code dir}, in directory order, also those that are not {@linkplain #isVisible visible}. */
  public List<DirEntry> entries(Directory dir) throws IOException {
    var result = new ArrayList<DirEntry>();
    var seen = new BitSet();
    TrackSector ts = dir.firstSector();
    while (ts.track() != 0) {
      if (!image.contains(ts)) {
        throw new IOException("directory chain leads to the invalid sector " + ts);
      }
      if (seen.get(image.index(ts))) {
        throw new IOException("directory chain loops at " + ts);
      }
      seen.set(image.index(ts));
      byte[] sector = image.read(ts);
      for (int slot = 0; slot < 8; slot++) {
        var e = DirEntry.parse(sector, ts, slot);
        if (!e.isFree()) {
          result.add(e);
        }
      }
      ts = TrackSector.link(sector, 0);
    }
    return result;
  }

  /** The visible entries of {@code dir}: files (DEL, SEQ, PRG, USR) and subdirectories. */
  public List<DirEntry> list(Directory dir) throws IOException {
    var result = new ArrayList<DirEntry>();
    for (var e : entries(dir)) {
      if (isVisible(e)) {
        result.add(e);
      }
    }
    return result;
  }

  /** Whether {@code e} is shown: a readable file, or a subdirectory. */
  public boolean isVisible(DirEntry e) throws IOException {
    return switch (e.type()) {
      case DEL, SEQ, PRG, USR -> !e.isGeos();
      case CBM -> isSubdirectory(e);
      case REL -> false;
      case null -> false;
    };
  }

  /** Whether {@code e} is a D81 partition that is a formatted subdirectory. */
  public boolean isSubdirectory(DirEntry e) throws IOException {
    if (!(format instanceof D81Format) || e.type() != FileType.CBM
        || !D81Format.isSubdirectoryShape(e.start(), e.blocks())) {
      return false;
    }
    byte[] subHeader = image.read(new TrackSector(e.start().track(), 0));
    return (subHeader[2] & 0xff) == 'D';
  }

  /** The subdirectory in partition {@code e}. */
  public Directory subdirectory(DirEntry e) throws IOException {
    if (!isSubdirectory(e)) {
      throw new IOException("not a subdirectory: " + e);
    }
    int track = e.start().track();
    return new Directory(new TrackSector(track, 0), new TrackSector(track, 3));
  }

  /** The visible entry named {@code name} (exact bytes) in {@code dir}. */
  public Optional<DirEntry> find(Directory dir, byte[] name) throws IOException {
    for (var e : list(dir)) {
      if (Arrays.equals(e.name(), name)) {
        return Optional.of(e);
      }
    }
    return Optional.empty();
  }

  // ------------------------------------------------------------------ files

  /** The sectors of a file, in order; checked against loops and invalid links. */
  public List<TrackSector> chain(DirEntry file) throws IOException {
    var result = new ArrayList<TrackSector>();
    var seen = new BitSet();
    TrackSector ts = file.start();
    while (ts.track() != 0) {
      if (!image.contains(ts)) {
        throw new IOException("file chain leads to the invalid sector " + ts);
      }
      if (seen.get(image.index(ts))) {
        throw new IOException("file chain loops at " + ts);
      }
      seen.set(image.index(ts));
      result.add(ts);
      ts = TrackSector.link(image.read(ts), 0);
    }
    return result;
  }

  /** The content of a file. */
  public byte[] read(DirEntry file) throws IOException {
    requireFile(file);
    var out = new ByteArrayOutputStream();
    for (var ts : chain(file)) {
      byte[] s = image.read(ts);
      int used = s[0] == 0 ? Math.max(1, s[1] & 0xff) - 1 : CbmFormat.SECTOR_SIZE - 2;
      out.write(s, 2, used);
    }
    long size = out.size();
    sizes.put(file, size);
    return out.toByteArray();
  }

  /** The exact size of a file in bytes (reads its chain once, then remembered). */
  public long size(DirEntry file) throws IOException {
    requireFile(file);
    Long known = sizes.get(file);
    if (known != null) {
      return known;
    }
    var chain = chain(file);
    long size = 0;
    if (!chain.isEmpty()) {
      byte[] last = image.read(chain.getLast());
      size = (long) (chain.size() - 1) * (CbmFormat.SECTOR_SIZE - 2) + Math.max(1, last[1] & 0xff) - 1;
    }
    sizes.put(file, size);
    return size;
  }

  private void requireFile(DirEntry e) throws IOException {
    if (e.type() == FileType.CBM || !isVisible(e)) {
      throw new IOException("not a readable file: " + e);
    }
    if (e.start().track() == 0) {
      return; // an empty DEL entry, say
    }
    if (!image.contains(e.start())) {
      throw new IOException("the file starts at the invalid sector " + e.start());
    }
  }

  // ------------------------------------------------------------------ BAM

  /** Whether {@code ts} is free in the disk's BAM; empty if the BAM doesn't cover its track. */
  public Optional<Boolean> isFree(TrackSector ts) throws IOException {
    var slot = format.bamSlot(ts.track());
    if (slot.isEmpty()) {
      return Optional.empty();
    }
    byte[] map = image.read(slot.get().bitmapSector());
    int bit = map[slot.get().bitmapOffset() + ts.sector() / 8] >> (ts.sector() % 8) & 1;
    return Optional.of(bit == 1);
  }

  /** "Blocks free" as {@code DIR} shows it: the free counts without the directory tracks. */
  public int blocksFree() throws IOException {
    int free = 0;
    for (int t = 1; t <= format.tracks(); t++) {
      var slot = format.bamSlot(t);
      if (slot.isPresent() && format.countsAsFree(t)) {
        free += image.read(slot.get().countSector())[slot.get().countOffset()] & 0xff;
      }
    }
    return free;
  }

  /** All blocks a file can use (without the directory tracks). */
  public int blocksTotal() {
    int total = 0;
    for (int t = 1; t <= format.tracks(); t++) {
      if (format.bamSlot(t).isPresent() && format.countsAsFree(t)) {
        total += format.sectorsPerTrack(t);
      }
    }
    return total;
  }

  // ------------------------------------------------------------------ checks

  /**
   * Checks the structure, like a validate on the drive but without changing anything: chains
   * end properly and share no sector, every used sector is allocated in the BAM, the free counts
   * match the bitmaps. Returns the problems found (empty: consistent).
   */
  public List<String> check() throws IOException {
    var problems = new ArrayList<String>();
    var used = new BitSet();
    markSystemSectors(used);
    checkDirectory(root(), used, problems);
    for (int t = 1; t <= format.tracks(); t++) {
      var slot = format.bamSlot(t);
      if (slot.isEmpty()) {
        continue;
      }
      int free = 0;
      for (int s = 0; s < format.sectorsPerTrack(t); s++) {
        var ts = new TrackSector(t, s);
        boolean isFree = isFree(ts).orElseThrow();
        free += isFree ? 1 : 0;
        if (isFree && used.get(image.index(ts))) {
          problems.add("sector " + ts + " is used but free in the BAM");
        }
      }
      int count = image.read(slot.get().countSector())[slot.get().countOffset()] & 0xff;
      if (count != free) {
        problems.add("track " + t + ": free count " + count + ", bitmap " + free);
      }
    }
    return problems;
  }

  /** The header and the BAM sectors (the directory sectors are marked as their chain is read). */
  private void markSystemSectors(BitSet used) {
    used.set(image.index(format.header()));
    for (int t = 1; t <= format.tracks(); t++) {
      format.bamSlot(t).ifPresent(slot -> {
        used.set(image.index(slot.countSector()));
        used.set(image.index(slot.bitmapSector()));
      });
    }
  }

  private void checkDirectory(Directory dir, BitSet used, List<String> problems) throws IOException {
    var entries = entries(dir); // first: it rejects directory chains that loop or leave the disk
    for (var ts = dir.firstSector(); ts.track() != 0; ts = TrackSector.link(image.read(ts), 0)) {
      used.set(image.index(ts));
    }
    for (var e : entries) {
      if (e.type() == FileType.CBM) {
        int sectors = e.blocks();
        int first = image.index(e.start());
        for (int i = 0; i < sectors && first + i < format.totalSectors(); i++) {
          used.set(first + i);
        }
        if (isSubdirectory(e)) {
          checkDirectory(subdirectory(e), new BitSet(), problems); // its own BAM; files inside are inside the partition
        }
        continue;
      }
      if (e.type() == FileType.REL || e.type() == null || e.start().track() == 0) {
        continue; // not followed: REL side sectors, invalid types, empty entries
      }
      try {
        for (var ts : chain(e)) {
          if (used.get(image.index(ts))) {
            problems.add("sector " + ts + " of " + Arrays.toString(e.name()) + " is also used elsewhere");
          }
          used.set(image.index(ts));
        }
      } catch (IOException ex) {
        problems.add(ex.getMessage());
      }
    }
  }

  private static byte[] strip(byte[] padded) {
    int n = padded.length;
    while (n > 0 && (padded[n - 1] & 0xff) == 0xa0) {
      n--;
    }
    return Arrays.copyOf(padded, n);
  }

  @Override
  public void close() throws IOException {
    image.close();
  }
}
