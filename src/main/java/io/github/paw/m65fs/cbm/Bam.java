package io.github.paw.m65fs.cbm;

import io.github.paw.m65fs.cbm.SectorImage.Kind;
import java.io.IOException;
import java.util.Optional;
import java.util.function.IntFunction;

/**
 * A block availability map: which sectors are free, kept in the image's sectors. The disk has one
 * (its format says where); each D81 subdirectory has its own, on its first track, covering the
 * whole disk with only the subdirectory's sectors free.
 */
final class Bam {

  private final SectorImage image;
  private final CbmFormat format;
  private final IntFunction<Optional<BamSlot>> slots;
  private final int directoryTrack;

  /** The disk's BAM. */
  Bam(SectorImage image) {
    this(image, image.format()::bamSlot, image.format().directoryTrack());
  }

  /**
   * A BAM whose entries are where {@code slots} says, for a directory on {@code directoryTrack}
   * (its sectors never count as free).
   */
  Bam(SectorImage image, IntFunction<Optional<BamSlot>> slots, int directoryTrack) {
    this.image = image;
    this.format = image.format();
    this.slots = slots;
    this.directoryTrack = directoryTrack;
  }

  /** The BAM of the D81 subdirectory whose header is on {@code headerTrack}. */
  static Bam ofSubdirectory(SectorImage image, int headerTrack) {
    return new Bam(image, t -> Optional.of(D81Format.bamSlot(headerTrack, t)), headerTrack);
  }

  int directoryTrack() {
    return directoryTrack;
  }

  /** Whether {@code track}'s free sectors count for files (not the directory tracks). */
  boolean countsAsFree(int track) {
    return track != directoryTrack && (directoryTrack != format.directoryTrack() || format.countsAsFree(track));
  }

  /** Whether every track has a BAM entry (only then can the disk be written). */
  boolean coversAllTracks() {
    for (int t = 1; t <= format.tracks(); t++) {
      if (slots.apply(t).isEmpty()) {
        return false;
      }
    }
    return true;
  }

  boolean isFree(TrackSector ts) throws IOException {
    var slot = slot(ts.track());
    byte[] map = image.read(slot.bitmapSector());
    return (map[slot.bitmapOffset() + ts.sector() / 8] >> (ts.sector() % 8) & 1) == 1;
  }

  /** Marks {@code ts} used; false if it was used already. */
  boolean allocate(TrackSector ts) throws IOException {
    if (!isFree(ts)) {
      return false;
    }
    set(ts, false);
    return true;
  }

  /** Marks {@code ts} free (it must be used). */
  void free(TrackSector ts) throws IOException {
    if (isFree(ts)) {
      throw new IOException("Sector " + ts + " is free already (the BAM is inconsistent)");
    }
    set(ts, true);
  }

  /** The free sectors on {@code track} (its count in the BAM). */
  int freeOn(int track) throws IOException {
    var slot = slot(track);
    return image.read(slot.countSector())[slot.countOffset()] & 0xff;
  }

  /** Free sectors a file can use (not on the directory tracks). */
  int freeForFiles() throws IOException {
    int free = 0;
    for (int t = 1; t <= format.tracks(); t++) {
      if (countsAsFree(t)) {
        free += freeOn(t);
      }
    }
    return free;
  }

  private void set(TrackSector ts, boolean free) throws IOException {
    var slot = slot(ts.track());
    byte[] map = image.read(slot.bitmapSector());
    int at = slot.bitmapOffset() + ts.sector() / 8;
    int mask = 1 << (ts.sector() % 8);
    map[at] = (byte) (free ? map[at] | mask : map[at] & ~mask);
    image.write(slot.bitmapSector(), map, Kind.BAM);
    byte[] counts = image.read(slot.countSector());
    counts[slot.countOffset()] += (byte) (free ? 1 : -1);
    image.write(slot.countSector(), counts, Kind.BAM);
  }

  BamSlot slot(int track) {
    return slots.apply(track).orElseThrow(() -> new IllegalStateException("No BAM for track " + track));
  }
}
