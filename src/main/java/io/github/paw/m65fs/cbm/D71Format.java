package io.github.paw.m65fs.cbm;

import java.util.Optional;

/**
 * The 1571 format: both sides of a 1541 disk, 70 tracks. Side 0 is a complete D64 layout; for
 * tracks 36-70 the header 18/0 holds the free counts (from $DD) and 53/0 the bitmaps, the rest
 * of track 53 stays unused. Files use interleave 6.
 */
public record D71Format() implements CbmFormat {

  static final int SECOND_BAM_TRACK = 53;

  @Override
  public String name() {
    return "D71";
  }

  @Override
  public int tracks() {
    return 70;
  }

  @Override
  public int sectorsPerTrack(int track) {
    return D64Format.sectors1541(track <= 35 ? track : track - 35);
  }

  @Override
  public int directoryTrack() {
    return D64Format.HEADER_TRACK;
  }

  @Override
  public TrackSector firstDirectorySector() {
    return new TrackSector(D64Format.HEADER_TRACK, 1);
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
    return 6;
  }

  @Override
  public int directoryInterleave() {
    return 3;
  }

  @Override
  public Optional<BamSlot> bamSlot(int track) {
    if (track <= 35) {
      return Optional.of(BamSlot.together(header(), 4 + 4 * (track - 1), 3));
    }
    return Optional.of(new BamSlot(header(), 0xdd + track - 36, new TrackSector(SECOND_BAM_TRACK, 0),
        3 * (track - 36), 3));
  }

  @Override
  public boolean countsAsFree(int track) {
    return track != directoryTrack() && track != SECOND_BAM_TRACK;
  }
}
