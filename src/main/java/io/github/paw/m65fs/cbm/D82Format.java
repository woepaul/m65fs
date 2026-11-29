package io.github.paw.m65fs.cbm;

import java.util.Optional;

/**
 * The 8250 / SFD-1001 format: both sides of an 8050 disk, 154 tracks; BAM sectors 38/0, 38/3,
 * 38/6, 38/9 (50 tracks each); files interleave 5. Otherwise as {@link D80Format}.
 */
public record D82Format() implements CbmFormat {

  @Override
  public String name() {
    return "D82";
  }

  @Override
  public int tracks() {
    return 154;
  }

  @Override
  public int sectorsPerTrack(int track) {
    return D80Format.sectors8050(track <= 77 ? track : track - 77);
  }

  @Override
  public int directoryTrack() {
    return D80Format.HEADER_TRACK;
  }

  @Override
  public TrackSector firstDirectorySector() {
    return new TrackSector(D80Format.HEADER_TRACK, 1);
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
    return 5;
  }

  @Override
  public int directoryInterleave() {
    return 1;
  }

  @Override
  public Optional<BamSlot> bamSlot(int track) {
    return Optional.of(D80Format.bamSlot8050(track));
  }
}
