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
  private final Bam bam;
  private final Allocator allocator;
  private final boolean writable;
  private final byte[] header;
  private final Map<DirEntry, Long> sizes = new HashMap<>();
  /**
   * The sector buffer for writing files, reused like the drive's buffer: the unused end of a
   * file's last sector keeps what the buffer last held there (so images match drive-written
   * ones byte for byte).
   */
  private final byte[] writeBuffer = new byte[CbmFormat.SECTOR_SIZE];

  private CbmVolume(SectorImage image, boolean writable) throws IOException {
    this.image = image;
    this.format = image.format();
    this.bam = new Bam(image);
    this.allocator = new Allocator(format, bam);
    this.header = image.read(format.header());
    this.writable = writable;
  }

  /**
   * Opens the image behind {@code channel}; its size tells the format. The channel is owned by
   * the volume from now on (closed with it).
   *
   * @throws IOException if the size is no D64, D71 or D81 size, or the header doesn't match
   */
  public static CbmVolume open(SeekableByteChannel channel) throws IOException {
    return open(channel, false);
  }

  /**
   * Opens the image behind {@code channel}, for writing if {@code writable} (the channel must
   * then be writable too). Whether the disk can actually be written: {@link #isWritable()}.
   */
  public static CbmVolume open(SeekableByteChannel channel, boolean writable) throws IOException {
    long size = channel.size();
    var probe = CbmFormat.probe(size).orElseThrow(() -> new IOException(
        "Not a D64, D71 or D81 image (" + size + " bytes)"));
    CbmFormat format = probe.format();
    if (format instanceof D64Format d64 && d64.tracks() == 40) {
      var standard = new SectorImage(channel, format, probe.errorBlock());
      format = new D64Format(40, detectExtension(standard.read(format.header())));
    }
    return new CbmVolume(new SectorImage(channel, format, probe.errorBlock()), writable);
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

  /** The two-byte DOS type after the ID ("2A" on a 1541, "3D" on a 1581, "2C" on an 8050). */
  public byte[] dosType() {
    return Arrays.copyOfRange(header, format.diskIdOffset() + 3, format.diskIdOffset() + 5);
  }

  /**
   * Changes the disk name (0 to 16 bytes, padded with $A0), the ID and the DOS type (2 bytes
   * each), as {@code DIR} shows them. On a D81 the ID is also copied into both BAM sectors, as
   * the 1581 does when formatting. Files and the BAM's allocation are not touched.
   */
  public void setHeader(byte[] name, byte[] id, byte[] dosType) throws IOException {
    requireWritable(null);
    if (name.length > 16) {
      throw new IllegalArgumentException("A disk name has at most 16 characters");
    }
    if (id.length != 2 || dosType.length != 2) {
      throw new IllegalArgumentException("The disk ID and the DOS type have 2 characters each");
    }
    byte[] updated = image.read(format.header());
    Arrays.fill(updated, format.diskNameOffset(), format.diskNameOffset() + 16, (byte) 0xa0);
    System.arraycopy(name, 0, updated, format.diskNameOffset(), name.length);
    System.arraycopy(id, 0, updated, format.diskIdOffset(), 2);
    System.arraycopy(dosType, 0, updated, format.diskIdOffset() + 3, 2);
    change(() -> {
      image.write(format.header(), updated, SectorImage.Kind.DIRECTORY);
      if (format instanceof D81Format) {
        for (int s = 1; s <= 2; s++) {
          var ts = new TrackSector(D81Format.HEADER_TRACK, s);
          byte[] bam = image.read(ts);
          System.arraycopy(id, 0, bam, 4, 2);
          image.write(ts, bam, SectorImage.Kind.BAM);
        }
      }
      return null;
    });
    System.arraycopy(updated, 0, header, 0, header.length);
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
    for (var ts : directorySectors(dir)) {
      byte[] sector = image.read(ts);
      for (int slot = 0; slot < 8; slot++) {
        var e = DirEntry.parse(sector, ts, slot);
        if (!e.isFree()) {
          result.add(e);
        }
      }
    }
    return result;
  }

  /** The sectors of {@code dir}'s chain, in order. */
  private List<TrackSector> directorySectors(Directory dir) throws IOException {
    var result = new ArrayList<TrackSector>();
    var seen = new BitSet();
    TrackSector ts = dir.firstSector();
    boolean offTrack = false;  // the main directory left the directory track (some demo disks do)
    while (ts.track() != 0) {
      if (!image.contains(ts) || seen.get(image.index(ts))) {
        if (offTrack || ts.track() != format.directoryTrack() && dir.equals(root())) {
          throw new IOException("Not a regular CBM DOS disk (CP/M, another format, or damaged): its directory leaves track "
              + format.directoryTrack() + " and leads to " + (image.contains(ts) ? "a loop at " : "the invalid sector ") + ts);
        }
        throw new IOException(image.contains(ts) ? "Directory chain loops at " + ts
            : "Directory chain leads to the invalid sector " + ts);
      }
      offTrack |= ts.track() != format.directoryTrack() && dir.equals(root());
      seen.set(image.index(ts));
      result.add(ts);
      ts = TrackSector.link(image.read(ts), 0);
    }
    return result;
  }

  /**
   * Puts the entries of {@code dir} in a new order, as a directory editor does: {@code order} is
   * every used entry of the directory ({@link #entries}), each once. They fill the directory's
   * slots from the first on (each slot's bytes 2-31 as they are); after them the scratched ones
   * (free, but not empty: an unscratch tool may still want them), in their order; the rest is
   * empty. The chain, the files and the BAM stay as they are.
   */
  public void reorder(Directory dir, List<DirEntry> order) throws IOException {
    requireWritable(null);
    var current = entries(dir);
    if (order.size() != current.size() || !new java.util.HashSet<>(order).equals(new java.util.HashSet<>(current))) {
      throw new IllegalArgumentException("The new order must have every entry of the directory once");
    }
    var sectors = directorySectors(dir);
    change(() -> {
      var raw = new ArrayList<byte[]>();
      for (var e : order) {
        int o = e.slot() * DirEntry.SIZE;
        raw.add(Arrays.copyOfRange(image.read(e.location()), o + 2, o + DirEntry.SIZE));
      }
      for (var ts : sectors) {  // the scratched entries, after the others
        byte[] sector = image.read(ts);
        for (int slot = 0; slot < 8; slot++) {
          int o = slot * DirEntry.SIZE;
          var bytes = Arrays.copyOfRange(sector, o + 2, o + DirEntry.SIZE);
          if (DirEntry.parse(sector, ts, slot).isFree() && !Arrays.equals(bytes, new byte[DirEntry.SIZE - 2])) {
            raw.add(bytes);
          }
        }
      }
      int next = 0;
      for (var ts : sectors) {
        byte[] sector = image.read(ts);
        for (int slot = 0; slot < 8; slot++) {
          int o = slot * DirEntry.SIZE;
          if (next < raw.size()) {
            System.arraycopy(raw.get(next++), 0, sector, o + 2, DirEntry.SIZE - 2);
          } else {
            Arrays.fill(sector, o + 2, o + DirEntry.SIZE, (byte) 0);
          }
        }
        image.write(ts, sector, SectorImage.Kind.DIRECTORY);
      }
      return null;
    });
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
      case DEL, SEQ, PRG, USR -> !e.isVlir();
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
      throw new IOException("Not a subdirectory: " + e);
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
        throw new IOException("File chain leads to the invalid sector " + ts);
      }
      if (seen.get(image.index(ts))) {
        throw new IOException("File chain loops at " + ts);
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
      throw new IOException("Not a readable file: " + e);
    }
    if (e.start().track() == 0) {
      return; // an empty DEL entry, say
    }
    if (!image.contains(e.start())) {
      throw new IOException("The file starts at the invalid sector " + e.start());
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

  /**
   * Whether files can be written: opened for writing, a BAM for every track (not so for 42-track
   * and unknown 40-track D64s), and no soft write protection (DOS version byte).
   */
  public boolean isWritable() {
    return writable && bam.coversAllTracks() && !isWriteProtected();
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

  // ------------------------------------------------------------------ changes

  /**
   * Creates file {@code name} in {@code dir} with {@code content}, placed as a real drive would.
   * Like every change, it stays in memory until {@link #commit()}; if it fails, nothing of it
   * remains (earlier changes stay).
   *
   * @throws DiskFullException if the disk has too few free blocks or no room in the directory
   */
  public DirEntry create(Directory dir, byte[] name, FileType type, byte[] content) throws IOException {
    requireWritable(dir);
    requireName(name);
    requireFileType(type);
    if (find(dir, name).isPresent() || hiddenEntry(dir, name)) {
      throw new IOException("A file of this name exists: " + display(name));
    }
    var ctx = context(dir);
    return change(() -> {
      requireSpace(ctx, blocksFor(content.length));
      var slot = freeSlot(ctx);
      var chain = writeChain(ctx, content);
      return writeEntry(slot, name, 0x80 | type.ordinal(), chain.getFirst(), chain.size());
    });
  }

  /** Replaces the content of {@code file}: a new chain first, then the entry, then the old chain is freed. */
  public DirEntry replace(DirEntry file, byte[] content) throws IOException {
    requireWritable(null);
    requireChangeable(file);
    var ctx = context(directoryOf(file));
    return change(() -> {
      requireSpace(ctx, blocksFor(content.length));
      List<TrackSector> old = file.start().track() == 0 ? List.of() : chain(file);
      var chain = writeChain(ctx, content);
      var entry = writeEntry(new Slot(file.location(), file.slot()), file.name(), 0x80 | (file.typeByte() & 0x4f),
          chain.getFirst(), chain.size());
      for (var ts : old) {
        ctx.bam().free(ts);
      }
      return entry;
    });
  }

  /** Deletes (scratches) {@code file}: type byte 0, its sectors freed. */
  public void delete(DirEntry file) throws IOException {
    requireWritable(null);
    requireChangeable(file);
    var ctx = context(directoryOf(file));
    change(() -> {
      List<TrackSector> sectors = file.start().track() == 0 ? List.of() : chain(file);
      byte[] dirSector = image.read(file.location());
      dirSector[file.slot() * DirEntry.SIZE + 2] = 0;
      image.write(file.location(), dirSector, SectorImage.Kind.DIRECTORY);
      for (var ts : sectors) {
        ctx.bam().free(ts);
      }
      if (file.isGeos() && image.contains(file.info())) {
        ctx.bam().free(file.info());          // a sequential GEOS file's info block
      }
      return null;
    });
  }

  /** Gives {@code file} a new name (in its directory). */
  public DirEntry rename(DirEntry file, byte[] name) throws IOException {
    requireWritable(null);
    requireName(name);
    if (file.isLocked()) {
      throw new IOException("Locked: " + display(file.name()));
    }
    return change(() -> rewriteEntry(file, name, file.typeByte()));
  }

  /** Changes the type (PRG, SEQ, USR, DEL) and the locked flag of {@code file}. */
  public DirEntry setType(DirEntry file, FileType type, boolean locked) throws IOException {
    requireWritable(null);
    requireFileType(type);
    int typeByte = (file.typeByte() & 0x80) | (locked ? 0x40 : 0) | type.ordinal();
    return change(() -> rewriteEntry(file, file.name(), typeByte));
  }

  /**
   * Creates a D81 subdirectory: a partition of {@code tracks} whole tracks (at least 3) in
   * {@code parent}, formatted with its own header, BAM and directory, as the 1581 does with a
   * partition and {@code FORMAT}. It goes into the free tracks nearest to the parent's
   * directory track, never on or across track 40.
   *
   * @throws DiskFullException if no run of {@code tracks} completely free tracks is there
   */
  public DirEntry createSubdirectory(Directory parent, byte[] name, int tracks) throws IOException {
    requireWritable(parent);
    requireName(name);
    if (!(format instanceof D81Format)) {
      throw new IOException("A " + format.name() + " has no subdirectories (only a D81 does)");
    }
    if (tracks < 3) {
      throw new IllegalArgumentException("A subdirectory has at least 3 tracks (120 blocks)");
    }
    if (find(parent, name).isPresent() || hiddenEntry(parent, name)) {
      throw new IOException("A file of this name exists: " + display(name));
    }
    var ctx = context(parent);
    return change(() -> {
      int start = freeTrackRun(ctx, tracks).orElseThrow(() -> new DiskFullException(
          "No room for a subdirectory of " + tracks + " tracks (" + tracks * D81Format.SECTORS + " blocks in a row)"));
      var slot = freeSlot(ctx);
      for (int t = start; t < start + tracks; t++) {
        for (int s = 0; s < D81Format.SECTORS; s++) {
          ctx.bam().allocate(new TrackSector(t, s));
        }
      }
      formatSubdirectory(start, tracks, name);
      return writeEntry(slot, name, 0x80 | FileType.CBM.ordinal(), new TrackSector(start, 0), tracks * D81Format.SECTORS);
    });
  }

  /** Deletes the D81 subdirectory {@code e} (it must be empty): its partition is freed in the parent's BAM. */
  public void deleteSubdirectory(DirEntry e) throws IOException {
    requireWritable(null);
    if (!isSubdirectory(e)) {
      throw new IOException("Not a subdirectory: " + display(e.name()));
    }
    if (e.isLocked()) {
      throw new IOException("Locked: " + display(e.name()));
    }
    if (!list(subdirectory(e)).isEmpty()) {
      throw new IOException("Directory not empty: " + display(e.name()));
    }
    var ctx = context(directoryOf(e));
    change(() -> {
      byte[] dirSector = image.read(e.location());
      dirSector[e.slot() * DirEntry.SIZE + 2] = 0;
      image.write(e.location(), dirSector, SectorImage.Kind.DIRECTORY);
      int first = e.start().track();
      for (int t = first; t < first + e.blocks() / D81Format.SECTORS; t++) {
        for (int s = 0; s < D81Format.SECTORS; s++) {
          ctx.bam().free(new TrackSector(t, s));
        }
      }
      return null;
    });
  }

  /** The first track of {@code tracks} completely free tracks in a row, nearest to the directory track. */
  private Optional<Integer> freeTrackRun(Context ctx, int tracks) throws IOException {
    int dir = ctx.bam().directoryTrack();
    for (int distance = 1; distance < format.tracks(); distance++) {
      for (int start : new int[] {dir - distance - tracks + 1, dir + distance}) {
        int last = start + tracks - 1;
        if (start >= 1 && last <= format.tracks() && (last < D81Format.HEADER_TRACK || start > D81Format.HEADER_TRACK)
            && allFree(ctx.bam(), start, last)) {
          return Optional.of(start);
        }
      }
    }
    return Optional.empty();
  }

  private boolean allFree(Bam b, int from, int to) throws IOException {
    for (int t = from; t <= to; t++) {
      if (b.freeOn(t) != D81Format.SECTORS) {
        return false;
      }
    }
    return true;
  }

  /** Header, BAM and empty directory of a new subdirectory on tracks {@code start} .. start + tracks - 1. */
  private void formatSubdirectory(int start, int tracks, byte[] name) {
    byte[] empty = EmptyImage.create(format, name, diskId());
    int headerTrack = D81Format.HEADER_TRACK;
    for (int s = 0; s <= 3; s++) { // as on a new disk, then moved to the partition's first track
      byte[] sector = Arrays.copyOfRange(empty, ((headerTrack - 1) * D81Format.SECTORS + s) * CbmFormat.SECTOR_SIZE,
          ((headerTrack - 1) * D81Format.SECTORS + s + 1) * CbmFormat.SECTOR_SIZE);
      switch (s) {
        case 0 -> {
          sector[0] = (byte) start;
          sector[1] = 3;
        }
        case 1 -> {
          sector[0] = (byte) start;
          sector[1] = 2;
          setSubdirectoryBam(sector, start, tracks, 1);
        }
        case 2 -> setSubdirectoryBam(sector, start, tracks, 41);
        default -> { }
      }
      image.write(new TrackSector(start, s), sector, s == 0 || s == 3 ? SectorImage.Kind.DIRECTORY
          : SectorImage.Kind.BAM);
    }
  }

  /** The 40 BAM entries from track {@code firstTrack}: only the partition's tracks free, its first 4 sectors used. */
  private static void setSubdirectoryBam(byte[] sector, int start, int tracks, int firstTrack) {
    for (int i = 0; i < 40; i++) {
      int track = firstTrack + i;
      int o = 0x10 + 6 * i;
      boolean inside = track >= start && track < start + tracks;
      long bits = inside ? (track == start ? 0xff_ffff_fff0L : 0xff_ffff_ffffL) : 0;
      sector[o] = (byte) Long.bitCount(bits);
      for (int b = 0; b < 5; b++) {
        sector[o + 1 + b] = (byte) (bits >> (8 * b));
      }
    }
  }

  /** Writes all changes to the image (data, then directory, then BAM). */
  public void commit() throws IOException {
    image.flush();
  }

  /** Whether there are changes not yet {@linkplain #commit() written}. */
  public boolean hasChanges() {
    return image.isDirty();
  }

  /** A change: all of it, or (on failure) nothing of it; earlier changes stay. */
  private <T> T change(Change<T> change) throws IOException {
    sizes.clear();
    image.beginChange();
    try {
      T result = change.apply();
      image.endChange();
      return result;
    } catch (IOException | RuntimeException e) {
      image.rollback();
      throw e;
    }
  }

  @FunctionalInterface
  private interface Change<T> {
    T apply() throws IOException;
  }

  /** A directory slot: sector and position in it. */
  private record Slot(TrackSector sector, int index) {}

  /** Where a directory's files go: its BAM (the disk's, or a D81 subdirectory's own) and allocator. */
  private record Context(Directory directory, Bam bam, Allocator allocator) {}

  private Context context(Directory dir) {
    if (dir.equals(root())) {
      return new Context(dir, bam, allocator);
    }
    var subBam = Bam.ofSubdirectory(image, dir.header().track());
    return new Context(dir, subBam, new Allocator(format, subBam));
  }

  /** The directory that holds {@code e}: a D81 subdirectory keeps its directory on its first track. */
  private Directory directoryOf(DirEntry e) {
    int track = e.location().track();
    return track == format.directoryTrack() ? root()
        : new Directory(new TrackSector(track, 0), new TrackSector(track, 3));
  }

  /** The first free slot of {@code dir}; a new directory sector (on the directory track) if all are used. */
  private Slot freeSlot(Context ctx) throws IOException {
    TrackSector last = null;
    for (var ts = ctx.directory().firstSector(); ts.track() != 0; ts = TrackSector.link(image.read(ts), 0)) {
      byte[] sector = image.read(ts);
      for (int i = 0; i < 8; i++) {
        if (sector[i * DirEntry.SIZE + 2] == 0) {
          return new Slot(ts, i);
        }
      }
      last = ts;
    }
    var added = ctx.allocator().nextDirectorySector(last).orElseThrow(() -> new DiskFullException(
        "The directory is full (" + format.name() + ": no free sector on track " + ctx.bam().directoryTrack() + ")"));
    byte[] fresh = new byte[CbmFormat.SECTOR_SIZE];
    fresh[1] = (byte) 0xff;
    image.write(added, fresh, SectorImage.Kind.DIRECTORY);
    byte[] previous = image.read(last);
    previous[0] = (byte) added.track();
    previous[1] = (byte) added.sector();
    image.write(last, previous, SectorImage.Kind.DIRECTORY);
    return new Slot(added, 0);
  }

  /** Allocates and writes the sectors of {@code content} (at least one: an empty file has one sector, link 0/1). */
  private List<TrackSector> writeChain(Context ctx, byte[] content) throws IOException {
    int blocks = blocksFor(content.length);
    var chain = new ArrayList<TrackSector>(blocks);
    chain.add(ctx.allocator().first().orElseThrow(() -> new DiskFullException("Disk full")));
    while (chain.size() < blocks) {
      chain.add(ctx.allocator().next(chain.getLast()).orElseThrow(() -> new DiskFullException("Disk full")));
    }
    int payload = CbmFormat.SECTOR_SIZE - 2;
    byte[] sector = writeBuffer;
    for (int i = 0; i < blocks; i++) {
      int from = i * payload;
      int n = Math.min(payload, content.length - from);
      System.arraycopy(content, from, sector, 2, Math.max(0, n));
      if (i + 1 < blocks) {
        sector[0] = (byte) chain.get(i + 1).track();
        sector[1] = (byte) chain.get(i + 1).sector();
      } else {
        sector[0] = 0; // track 0: the end of the chain
        sector[1] = (byte) (Math.max(0, n) + 1); // the last used byte
      }
      image.write(chain.get(i), sector, SectorImage.Kind.DATA);
    }
    return chain;
  }

  /** {@code file}'s entry with a new name and type byte; the rest (GEOS bytes $15-$1D) kept. */
  private DirEntry rewriteEntry(DirEntry file, byte[] name, int typeByte) throws IOException {
    byte[] before = image.read(file.location());
    int o = file.slot() * DirEntry.SIZE;
    byte[] kept = Arrays.copyOfRange(before, o + 0x15, o + 0x1e);
    writeEntry(new Slot(file.location(), file.slot()), name, typeByte, file.start(), file.blocks());
    byte[] sector = image.read(file.location());
    System.arraycopy(kept, 0, sector, o + 0x15, kept.length);
    image.write(file.location(), sector, SectorImage.Kind.DIRECTORY);
    return DirEntry.parse(sector, file.location(), file.slot());
  }

  private DirEntry writeEntry(Slot slot, byte[] name, int typeByte, TrackSector start, int blocks) throws IOException {
    byte[] sector = image.read(slot.sector());
    int o = slot.index() * DirEntry.SIZE;
    Arrays.fill(sector, o + 2, o + DirEntry.SIZE, (byte) 0);
    sector[o + 2] = (byte) typeByte;
    sector[o + 3] = (byte) start.track();
    sector[o + 4] = (byte) start.sector();
    Arrays.fill(sector, o + 5, o + 5 + DirEntry.NAME_LENGTH, (byte) 0xa0);
    System.arraycopy(name, 0, sector, o + 5, name.length);
    sector[o + 30] = (byte) blocks;
    sector[o + 31] = (byte) (blocks >> 8);
    image.write(slot.sector(), sector, SectorImage.Kind.DIRECTORY);
    return DirEntry.parse(sector, slot.sector(), slot.index());
  }

  static int blocksFor(long bytes) {
    return (int) Math.max(1, (bytes + 253) / 254);
  }

  private void requireSpace(Context ctx, int blocks) throws IOException {
    int free = ctx.bam().freeForFiles();
    if (free < blocks) {
      throw new DiskFullException("Disk full: " + blocks + " blocks needed, " + free + " free");
    }
  }

  private void requireWritable(Directory dir) throws IOException {
    if (!isWritable()) {
      throw new IOException(writable ? "this " + format.name() + " image can't be written ("
          + (isWriteProtected() ? "write protected by its DOS version byte" : "no BAM for all its tracks") + ")"
          : "opened read-only");
    }

  }

  private void requireChangeable(DirEntry file) throws IOException {
    if (file.isLocked()) {
      throw new IOException("Locked: " + display(file.name()));
    }
    if (!isVisible(file) || file.type() == FileType.CBM) {
      throw new IOException("Not a file that can be changed: " + display(file.name()));
    }
  }

  private static void requireName(byte[] name) {
    if (name.length == 0 || name.length > DirEntry.NAME_LENGTH) {
      throw new IllegalArgumentException("A file name has 1 to 16 characters, not " + name.length);
    }
    if ((name[name.length - 1] & 0xff) == 0xa0) {
      throw new IllegalArgumentException("A file name can't end with shifted space ($A0, the padding)");
    }
  }

  private static void requireFileType(FileType type) {
    if (type != FileType.PRG && type != FileType.SEQ && type != FileType.USR && type != FileType.DEL) {
      throw new IllegalArgumentException("Files are PRG, SEQ, USR or DEL, not " + type);
    }
  }

  /** Whether a hidden entry (REL, GEOS, partition) has this name: it counts as taken. */
  private boolean hiddenEntry(Directory dir, byte[] name) throws IOException {
    for (var e : entries(dir)) {
      if (Arrays.equals(e.name(), name)) {
        return true;
      }
    }
    return false;
  }

  private static String display(byte[] name) {
    return "\"" + Petscii.toName(name, Petscii.Charset.LOWER) + "\"";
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
    used.set(image.index(format.header()));
    for (int t = 1; t <= format.tracks(); t++) {
      format.bamSlot(t).ifPresent(slot -> {
        used.set(image.index(slot.countSector()));
        used.set(image.index(slot.bitmapSector()));
      });
    }
    checkDirectory(root(), used, problems);
    checkBam(bam, used, problems, "");
    return problems;
  }

  /** Every used sector is allocated in {@code b}, and its free counts match its bitmaps. */
  private void checkBam(Bam b, BitSet used, List<String> problems, String where) throws IOException {
    for (int t = 1; t <= format.tracks(); t++) {
      if (format.bamSlot(t).isEmpty() && b == bam) {
        continue; // tracks without a BAM entry (42-track D64 and the like)
      }
      int free = 0;
      for (int s = 0; s < format.sectorsPerTrack(t); s++) {
        var ts = new TrackSector(t, s);
        boolean isFree = b.isFree(ts);
        free += isFree ? 1 : 0;
        if (isFree && used.get(image.index(ts))) {
          problems.add(where + "sector " + ts + " is used but free in the BAM");
        }
      }
      if (b.freeOn(t) != free) {
        problems.add(where + "track " + t + ": free count " + b.freeOn(t) + ", bitmap " + free);
      }
    }
  }

  private void checkDirectory(Directory dir, BitSet used, List<String> problems) throws IOException {
    var entries = entries(dir); // first: it rejects directory chains that loop or leave the disk
    for (var ts = dir.firstSector(); ts.track() != 0; ts = TrackSector.link(image.read(ts), 0)) {
      used.set(image.index(ts));
    }
    for (var e : entries) {
      if (e.type() == FileType.CBM) {
        int first = image.index(e.start());
        for (int i = 0; i < e.blocks() && first + i < format.totalSectors(); i++) {
          used.set(first + i);
        }
        if (isSubdirectory(e)) {
          // a disk of its own: its header, BAM and files, checked against its own BAM
          int track = e.start().track();
          var inside = new BitSet();
          for (int s = 0; s <= 2; s++) {
            inside.set(image.index(new TrackSector(track, s)));
          }
          checkDirectory(subdirectory(e), inside, problems);
          checkBam(Bam.ofSubdirectory(image, track), inside, problems,
              "subdirectory " + Petscii.toName(e.name(), Petscii.Charset.LOWER) + ": ");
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
