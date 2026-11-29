package io.github.paw.m65fs.cbm;

/** A sector address on a Commodore disk: tracks count from 1, sectors from 0. */
public record TrackSector(int track, int sector) {

  public TrackSector {
    if (track < 0 || sector < 0 || track > 255 || sector > 255) {
      throw new IllegalArgumentException("invalid track/sector " + track + "/" + sector);
    }
  }

  /** The link stored in the first two bytes of {@code sector} at {@code offset}. */
  static TrackSector link(byte[] sector, int offset) {
    return new TrackSector(sector[offset] & 0xff, sector[offset + 1] & 0xff);
  }

  @Override
  public String toString() {
    return track + "/" + sector;
  }
}
