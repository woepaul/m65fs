package io.github.paw.m65fs.cbm;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * A directory entry as stored (32 bytes in a directory sector).
 *
 * @param name the name without its $A0 padding (PETSCII)
 * @param typeByte file type (bits 0-3), locked (bit 6), closed (bit 7); 0 for a free slot
 * @param start the first sector of the file (of the partition, for {@link FileType#CBM})
 * @param blocks the size in sectors as listed (not trusted; files are measured by their chain)
 * @param geosType the GEOS file type (byte $18; CBM DOS writes 0, GEOS its file type there)
 * @param geosStructure GEOS: 0 = sequential (one chain), 1 = VLIR (records; byte $17)
 * @param info GEOS: the info block (bytes $15/$16; the side sector list of a REL file)
 * @param location the directory sector that holds the entry
 * @param slot the entry's position in that sector (0-7)
 */
public record DirEntry(byte[] name, int typeByte, TrackSector start, int blocks, int geosType,
    int geosStructure, TrackSector info, TrackSector location, int slot) {

  static final int SIZE = 32;
  static final int NAME_LENGTH = 16;

  public DirEntry {
    name = name.clone();
  }

  /** Parses slot {@code slot} of the directory sector {@code sector} read from {@code location}. */
  static DirEntry parse(byte[] sector, TrackSector location, int slot) {
    int o = slot * SIZE;
    int n = NAME_LENGTH;
    while (n > 0 && (sector[o + 5 + n - 1] & 0xff) == 0xa0) {
      n--;
    }
    return new DirEntry(Arrays.copyOfRange(sector, o + 5, o + 5 + n), sector[o + 2] & 0xff,
        TrackSector.link(sector, o + 3), (sector[o + 30] & 0xff) | (sector[o + 31] & 0xff) << 8,
        sector[o + 0x18] & 0xff, sector[o + 0x17] & 0xff, TrackSector.link(sector, o + 0x15), location, slot);
  }

  @Override
  public byte[] name() {
    return name.clone();
  }

  /** The file type, or null for the invalid values 6-15. */
  public FileType type() {
    return FileType.of(typeByte);
  }

  /** A GEOS file (sequential or VLIR, with an info block). */
  public boolean isGeos() {
    return geosType != 0;
  }

  /**
   * A GEOS VLIR file: records in chains of their own, not one file; m65fs leaves them alone.
   * A sequential GEOS file is one chain like any CBM file (plus its info block).
   */
  public boolean isVlir() {
    return isGeos() && geosStructure == 1;
  }

  /** A free slot (never used, or scratched). */
  public boolean isFree() {
    return typeByte == 0;
  }

  /** Locked ({@code DIR} shows {@code <}): not to be deleted or overwritten. */
  public boolean isLocked() {
    return (typeByte & 0x40) != 0;
  }

  /** Closed properly; an unclosed ("splat", {@code *}) file was never finished. */
  public boolean isClosed() {
    return (typeByte & 0x80) != 0;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof DirEntry e && Arrays.equals(name, e.name) && typeByte == e.typeByte && start.equals(e.start)
        && blocks == e.blocks && geosType == e.geosType && geosStructure == e.geosStructure && info.equals(e.info)
        && location.equals(e.location) && slot == e.slot;
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(name) * 31 + location.hashCode() * 8 + slot;
  }

  @Override
  public String toString() {
    return "DirEntry[" + HexFormat.of().formatHex(name) + ", type $" + Integer.toHexString(typeByte) + ", " + start
        + ", " + blocks + " blocks, at " + location + "#" + slot + "]";
  }
}
