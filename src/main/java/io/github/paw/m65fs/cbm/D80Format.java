package io.github.paw.m65fs.cbm;

import java.util.Optional;

/**
 * The 8050 format (PET dual drive, DOS 2.7): 77 tracks of 29 to 23 sectors; header 39/0 (DOS
 * version 'C'), BAM on track 38 (38/0 for tracks 1-50, 38/3 for 51-77: per track a free count and
 * a 4-byte bitmap), directory from 39/1; files interleave 6. Track 38 holds files too.
 */
public record D80Format() implements CbmFormat {

  static final int HEADER_TRACK = 39;
  static final int BAM_TRACK = 38;
  /** Tracks per BAM sector. */
  static final int TRACKS_PER_BAM = 50;

  /** Sectors per track of the 8050/8250, per side. */
  static int sectors8050(int track) {
    if (track <= 39) {
      return 29;
    }
    if (track <= 53) {
      return 27;
    }
    return track <= 64 ? 25 : 23;
  }

  /** The BAM entry of {@code track} on an 8050 or 8250 disk: BAM sectors 38/0, 38/3, 38/6, 38/9. */
  static BamSlot bamSlot8050(int track) {
    int index = (track - 1) / TRACKS_PER_BAM;
    return BamSlot.together(new TrackSector(BAM_TRACK, 3 * index), 6 + 5 * ((track - 1) % TRACKS_PER_BAM), 4);
  }

  @Override
  public String name() {
    return "D80";
  }

  @Override
  public int tracks() {
    return 77;
  }

  @Override
  public int sectorsPerTrack(int track) {
    return sectors8050(track);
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
    return 'C';
  }

  @Override
  public int diskNameOffset() {
    return 0x06;
  }

  @Override
  public int diskIdOffset() {
    return 0x18;
  }

  @Override
  public int fileInterleave() {
    return 6;
  }

  @Override
  public int directoryInterleave() {
    return 1;
  }

  @Override
  public Optional<BamSlot> bamSlot(int track) {
    return Optional.of(bamSlot8050(track));
  }
}
