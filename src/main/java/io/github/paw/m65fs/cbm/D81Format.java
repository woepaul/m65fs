package io.github.paw.m65fs.cbm;

import java.util.Optional;

/**
 * The 1581 format: 80 tracks of 40 sectors; header 40/0, BAM 40/1 (tracks 1-40) and 40/2
 * (tracks 41-80), directory from 40/3; interleave 1. Partitions that start at sector 0 of a
 * track, span whole tracks (at least 3) and stay off track 40 can be subdirectories with the
 * same layout on their first track.
 */
public record D81Format() implements CbmFormat {

  static final int HEADER_TRACK = 40;
  static final int SECTORS = 40;

  @Override
  public String name() {
    return "D81";
  }

  @Override
  public int tracks() {
    return 80;
  }

  @Override
  public int sectorsPerTrack(int track) {
    return SECTORS;
  }

  @Override
  public int directoryTrack() {
    return HEADER_TRACK;
  }

  @Override
  public TrackSector firstDirectorySector() {
    return new TrackSector(HEADER_TRACK, 3);
  }

  @Override
  public int dosVersion() {
    return 'D';
  }

  @Override
  public int diskNameOffset() {
    return 0x04;
  }

  @Override
  public int diskIdOffset() {
    return 0x16;
  }

  @Override
  public int fileInterleave() {
    return 1;
  }

  @Override
  public int directoryInterleave() {
    return 1;
  }

  @Override
  public Optional<BamSlot> bamSlot(int track) {
    return Optional.of(bamSlot(HEADER_TRACK, track));
  }

  /** The BAM entry of {@code track} in the BAM of a (sub)directory whose header is on {@code headerTrack}. */
  static BamSlot bamSlot(int headerTrack, int track) {
    var bam = new TrackSector(headerTrack, track <= 40 ? 1 : 2);
    return BamSlot.together(bam, 0x10 + 6 * ((track - 1) % 40), 5);
  }

  /** Whether a partition of {@code sectors} sectors starting at {@code start} can be a subdirectory. */
  static boolean isSubdirectoryShape(TrackSector start, int sectors) {
    int tracks = sectors / SECTORS;
    int last = start.track() + tracks - 1;
    return start.sector() == 0 && sectors % SECTORS == 0 && tracks >= 3 && start.track() >= 1
        && (last < HEADER_TRACK || start.track() > HEADER_TRACK) && last <= 80;
  }
}
