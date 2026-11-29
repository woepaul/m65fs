package io.github.paw.m65fs.cbm;

import io.github.paw.m65fs.cbm.SectorImage.Kind;
import java.io.IOException;

/** The block availability map of a disk: which sectors are free, kept in the image's sectors. */
final class Bam {

  private final SectorImage image;
  private final CbmFormat format;

  Bam(SectorImage image) {
    this.image = image;
    this.format = image.format();
  }

  /** Whether every track has a BAM entry (only then can the disk be written). */
  boolean coversAllTracks() {
    for (int t = 1; t <= format.tracks(); t++) {
      if (format.bamSlot(t).isEmpty()) {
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
      throw new IOException("sector " + ts + " is free already (the BAM is inconsistent)");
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
      if (format.countsAsFree(t)) {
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

  private BamSlot slot(int track) {
    return format.bamSlot(track).orElseThrow(() -> new IllegalStateException("no BAM for track " + track));
  }
}
