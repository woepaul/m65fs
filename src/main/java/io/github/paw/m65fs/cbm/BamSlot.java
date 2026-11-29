package io.github.paw.m65fs.cbm;

/**
 * Where the BAM entry of one track is stored: the free sector count and the bitmap (one bit per
 * sector, set = free, sector 0 in bit 0 of the first byte). Most formats keep both together;
 * the second side of a D71 keeps the counts in the header and the bitmaps on track 53.
 */
record BamSlot(TrackSector countSector, int countOffset, TrackSector bitmapSector, int bitmapOffset,
    int bitmapBytes) {

  /** Count and bitmap next to each other: {@code count, bitmap...}. */
  static BamSlot together(TrackSector sector, int offset, int bitmapBytes) {
    return new BamSlot(sector, offset, sector, offset + 1, bitmapBytes);
  }
}
