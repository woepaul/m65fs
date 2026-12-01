package io.github.paw.m65fs.cbm;

import java.util.Optional;

/**
 * The 1541 format: 35 tracks of 21 to 17 sectors, header and BAM in 18/0, directory from 18/1.
 * Images with 40 or 42 tracks exist; where the BAM of tracks 36-40 is depends on the DOS that
 * formatted them ({@link Extension}).
 *
 * @param tracks 35, 40 or 42
 * @param extension where the BAM of tracks 36-40 is (40-track images)
 */
public record D64Format(int tracks, Extension extension) implements CbmFormat {

  public static final D64Format STANDARD = new D64Format(35, Extension.NONE);
  static final int HEADER_TRACK = 18;

  /** Where a 40-track image keeps the BAM of tracks 36-40 in 18/0. */
  public enum Extension {
    /** No BAM for tracks 36 and up (35-track images, unknown 40/42-track variants). */
    NONE(-1),
    SPEED_DOS(0xc0),
    DOLPHIN_DOS(0xac);

    final int offset;

    Extension(int offset) {
      this.offset = offset;
    }
  }

  public D64Format {
    if (tracks != 35 && tracks != 40 && tracks != 42) {
      throw new IllegalArgumentException("A D64 has 35, 40 or 42 tracks, not " + tracks);
    }
  }

  /** Sectors per track, shared with the D71 (whose second side repeats the first). */
  static int sectors1541(int track) {
    if (track <= 17) {
      return 21;
    }
    if (track <= 24) {
      return 19;
    }
    return track <= 30 ? 18 : 17;
  }

  @Override
  public String name() {
    return "D64";
  }

  @Override
  public int sectorsPerTrack(int track) {
    return sectors1541(track);
  }

  @Override
  public int directoryTrack() {
    return HEADER_TRACK;
  }

  @Override
  public TrackSector firstDirectorySector() {
    return new TrackSector(HEADER_TRACK, 1);
  }

  @Override
  public int dosVersion() {
    return 'A';
  }

  @Override
  public int diskNameOffset() {
    return 0x90;
  }

  @Override
  public int diskIdOffset() {
    return 0xa2;
  }

  @Override
  public int fileInterleave() {
    return 10;
  }

  @Override
  public int directoryInterleave() {
    return 3;
  }

  @Override
  public Optional<BamSlot> bamSlot(int track) {
    TrackSector header = header();
    if (track <= 35) {
      return Optional.of(BamSlot.together(header, 4 + 4 * (track - 1), 3));
    }
    if (track <= 40 && extension != Extension.NONE) {
      return Optional.of(BamSlot.together(header, extension.offset + 4 * (track - 36), 3));
    }
    return Optional.empty();
  }
}
