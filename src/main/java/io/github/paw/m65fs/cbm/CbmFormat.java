package io.github.paw.m65fs.cbm;

import java.util.Optional;
import java.util.stream.IntStream;

/**
 * The layout of one Commodore disk format: geometry, where header, BAM and directory are, the
 * interleaves a real drive uses. Everything that distinguishes a 1541, 1571, 1581, 8050 or
 * 8250 disk is here; the rest of the package works the same for all of them. Details:
 * {@code docs/cbm-disk-images.md}.
 */
public sealed interface CbmFormat permits D64Format, D71Format, D81Format, D80Format, D82Format {

  int SECTOR_SIZE = 256;

  /** "D64", "D71", "D81", "D80" or "D82". */
  String name();

  int tracks();

  int sectorsPerTrack(int track);

  /** The track of the header and directory (18 or 40); its sectors are never used for files. */
  int directoryTrack();

  /** The header sector (disk name, ID, DOS type). */
  default TrackSector header() {
    return new TrackSector(directoryTrack(), 0);
  }

  /** Where the directory starts (always here, whatever the header's link says). */
  TrackSector firstDirectorySector();

  /** The DOS version byte at header offset 2 (another value write-protects the disk). */
  int dosVersion();

  int diskNameOffset();

  int diskIdOffset();

  int fileInterleave();

  int directoryInterleave();

  /** Where the BAM entry of {@code track} is, or empty if this image has none for it. */
  Optional<BamSlot> bamSlot(int track);

  /** Whether {@code track} counts for "blocks free" (the directory tracks don't). */
  default boolean countsAsFree(int track) {
    return track != directoryTrack();
  }

  default int totalSectors() {
    return IntStream.rangeClosed(1, tracks()).map(this::sectorsPerTrack).sum();
  }

  /** The image size without the error block (one byte per sector) that may follow. */
  default long imageSize() {
    return (long) totalSectors() * SECTOR_SIZE;
  }

  /** The format of an image of {@code size} bytes, and whether it has an error block. */
  static Optional<Probe> probe(long size) {
    for (CbmFormat f : new CbmFormat[] {D64Format.STANDARD, new D64Format(40, D64Format.Extension.NONE),
        new D64Format(42, D64Format.Extension.NONE), new D71Format(), new D81Format(), new D80Format(),
        new D82Format()}) {
      if (size == f.imageSize()) {
        return Optional.of(new Probe(f, false));
      }
      if (size == f.imageSize() + f.totalSectors()) {
        return Optional.of(new Probe(f, true));
      }
    }
    return Optional.empty();
  }

  /** The result of {@link #probe}. */
  record Probe(CbmFormat format, boolean errorBlock) {}
}
