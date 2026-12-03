package io.github.paw.m65fs.remotesd;

import io.github.paw.m65fs.block.BlockDevice;
import java.util.ArrayList;
import java.util.List;

/**
 * A freeze slot on the SD card: where the hypervisor keeps a frozen program's memory and
 * registers until it is resumed (as the freeze menu's monitor reads and changes them). The slot
 * starts with one sector (the SD card's sector buffer at the freeze), then each region of the
 * hypervisor's freeze region list in turn, rounded up to whole sectors.
 *
 * @param startSector the slot's first sector on the card
 * @param regions the hypervisor's freeze region list, in slot order
 */
public record FreezeSlot(long startSector, List<Region> regions) {

  /**
   * One region of the list.
   *
   * @param base its 28-bit address (regions in hypervisor memory: $FFF0000 and up)
   * @param length bytes (up to 127 x 64 KB)
   * @param prep what the hypervisor does before it saves or restores the region (palettes and
   *     some registers are banked)
   */
  public record Region(long base, int length, int prep) {
    /** Sectors the region takes in the slot. */
    int sectors() {
      return (length + BlockDevice.SECTOR_SIZE - 1) / BlockDevice.SECTOR_SIZE;
    }
  }

  public FreezeSlot {
    regions = List.copyOf(regions);
  }

  /**
   * Reads a region list as the hypervisor copies it out (syspart trap $14): 8 bytes per region,
   * address (LE32), length (LE16), 64 KB banks (bit 7: not restored on unfreezing, but saved),
   * preparation; a preparation of $FF ends the list.
   */
  public static FreezeSlot parse(long startSector, byte[] list) {
    var regions = new ArrayList<Region>();
    for (int i = 0; i + 8 <= list.length; i += 8) {
      int prep = list[i + 7] & 0xff;
      if (prep == 0xff) {
        break;
      }
      long base = (list[i] & 0xffL) | (list[i + 1] & 0xffL) << 8 | (list[i + 2] & 0xffL) << 16
          | (list[i + 3] & 0xffL) << 24;
      int length = (list[i + 4] & 0xff) | (list[i + 5] & 0xff) << 8 | (list[i + 6] & 0x7f) << 16;
      regions.add(new Region(base & 0xfffffffL, length, prep));
    }
    return new FreezeSlot(startSector, regions);
  }

  /**
   * Where {@code address}'s byte is kept: its position in the slot (bytes from the slot's start),
   * or -1 if no region holds it (live memory then). The first region holding it counts (the four
   * palettes share their addresses: the first one).
   */
  public long offsetOf(long address) {
    long sector = 1;  // after the saved sector buffer
    for (Region r : regions) {
      long rel = address - r.base();
      if (rel >= 0 && rel < r.length()) {
        return sector * BlockDevice.SECTOR_SIZE + rel;
      }
      sector += r.sectors();
    }
    return -1;
  }

  /**
   * How many bytes from {@code address} on (at most {@code max}) are of one kind: all in the
   * slot and in one of its sectors, or all live (no region holds them).
   */
  public int run(long address, int max) {
    long off = offsetOf(address);
    int n = 1;
    if (off >= 0) {
      int inSector = BlockDevice.SECTOR_SIZE - (int) (off % BlockDevice.SECTOR_SIZE);
      while (n < max && n < inSector && offsetOf(address + n) == off + n) {
        n++;
      }
    } else {
      while (n < max && offsetOf(address + n) < 0) {
        n++;
      }
    }
    return n;
  }
}
