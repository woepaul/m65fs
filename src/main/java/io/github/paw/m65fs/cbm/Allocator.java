package io.github.paw.m65fs.cbm;

import java.io.IOException;
import java.util.Optional;

/**
 * Picks sectors the way a real 1541, 1571 or 1581 does, so that images written by m65fs look
 * drive-written (same as VICE's virtual drive and {@code c1541}): a new file starts on the free
 * track nearest to the directory track, the next sector is the previous one plus the format's
 * interleave, a full track hands over to the next one away from the directory track. Details:
 * {@code docs/cbm-disk-images.md}, "How a real drive allocates".
 */
final class Allocator {

  private final CbmFormat format;
  private final Bam bam;
  /** The directory track: the disk's, or (D81 subdirectory) the subdirectory's first track. */
  private final int directoryTrack;

  /** Allocates in {@code bam} (the disk's, or a D81 subdirectory's), around its directory track. */
  Allocator(CbmFormat format, Bam bam) {
    this.format = format;
    this.bam = bam;
    this.directoryTrack = bam.directoryTrack();
  }

  /** The first sector of a new file: searching outwards from the directory track, alternating below and above. */
  Optional<TrackSector> first() throws IOException {
    int dir = directoryTrack;
    for (int distance = 1; distance < format.tracks(); distance++) {
      for (int track : new int[] {dir - distance, dir + distance}) {
        if (track >= 1 && track <= format.tracks()) {
          var found = onTrack(track, 0);
          if (found.isPresent()) {
            return found;
          }
        }
      }
    }
    return Optional.empty();
  }

  /** The sector after {@code previous} in a file. */
  Optional<TrackSector> next(TrackSector previous) throws IOException {
    int interleave = format.fileInterleave();
    int dir = directoryTrack;
    var found = onTrack(previous.track(), step(previous.track(), previous.sector(), interleave));
    if (found.isPresent()) {
      return found;
    }
    int track = previous.track();
    int sector = previous.sector();
    for (int pass = 0; pass < 3; pass++) {
      if (track < dir) {
        for (int t = track; t >= 1; t--) {
          found = onTrack(t, step(t, sector, interleave));
          if (found.isPresent()) {
            return found;
          }
        }
        track = dir + 1; // then the other side, from its start
      } else {
        for (int t = track; t <= format.tracks(); t++) {
          found = onTrack(t, step(t, sector, interleave));
          if (found.isPresent()) {
            return found;
          }
        }
        track = dir - 1;
      }
      sector = 0;
    }
    return Optional.empty();
  }

  /** A new directory sector after {@code previous}: only on the directory track, with the directory interleave. */
  Optional<TrackSector> nextDirectorySector(TrackSector previous) throws IOException {
    int dir = directoryTrack;
    return onTrack(dir, step(dir, previous.sector(), format.directoryInterleave()));
  }

  /**
   * The first free sector on {@code track} from {@code start} upwards (wrapping around), now
   * allocated; empty if the track is full. Never the directory track for files.
   */
  private Optional<TrackSector> onTrack(int track, int start) throws IOException {
    int sectors = format.sectorsPerTrack(track);
    for (int i = 0; i < sectors; i++) {
      var ts = new TrackSector(track, (start + i) % sectors);
      if (bam.allocate(ts)) {
        return Optional.of(ts);
      }
    }
    return Optional.empty();
  }

  /** {@code sector + interleave} on {@code track}, wrapping as the drive does (on 21 sectors: 20 + 10 = 8, not 9). */
  int step(int track, int sector, int interleave) {
    int sectors = format.sectorsPerTrack(track);
    int s = sector + interleave;
    if (s >= sectors) {
      s -= sectors;
      if (s != 0) {
        s--;
      }
    }
    return s % sectors;
  }
}
