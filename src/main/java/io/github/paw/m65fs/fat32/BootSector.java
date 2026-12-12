package io.github.paw.m65fs.fat32;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;

/**
 * The BIOS parameter block of a FAT32, FAT16 or FAT12 volume, restricted to 512-byte sectors and
 * exactly two FATs (what mega65_ftp accepts for the card, and what DOS formats on a hard disk).
 *
 * <p>FAT16 (a PC hard disk image, e.g. the z486 core's): 2-byte FAT entries and a root directory
 * of {@code rootEntries} slots in a fixed area between the FATs and the data; {@code rootCluster}
 * is then 0, the cluster number FAT16 directories use for the root ("..", parent references).
 * FAT12 (PC floppy images, fewer than 4085 clusters) has the FAT16 layout with 12-bit entries.
 *
 * @param fatBits 32, 16 or 12
 * @param rootEntries the fixed root directory's slots (FAT16, FAT12), 0 on FAT32
 */
public record BootSector(
    int bytesPerSector,
    int sectorsPerCluster,
    int reservedSectors,
    int numberOfFats,
    long totalSectors,
    long sectorsPerFat,
    int rootCluster,
    int fsInfoSector,
    int volumeId,
    String volumeLabel,
    int fatBits,
    int rootEntries) {

  /** Below this many clusters a FAT16-layout volume is FAT12 (Microsoft's FAT specification). */
  static final int FAT16_MIN_CLUSTERS = 4085;

  public static BootSector parse(ByteBuffer sector) throws FileSystemException {
    ByteBuffer b = sector.duplicate().order(ByteOrder.LITTLE_ENDIAN);
    if ((b.get(510) & 0xff) != 0x55 || (b.get(511) & 0xff) != 0xAA) {
      throw corrupt("invalid boot sector signature");
    }
    int bps = Short.toUnsignedInt(b.getShort(0x0B));
    int spc = b.get(0x0D) & 0xff;
    int reserved = Short.toUnsignedInt(b.getShort(0x0E));
    int fats = b.get(0x10) & 0xff;
    int rootEntries = Short.toUnsignedInt(b.getShort(0x11));
    long total = Short.toUnsignedInt(b.getShort(0x13));
    if (total == 0) {
      total = Integer.toUnsignedLong(b.getInt(0x20));
    }
    int fatSize16 = Short.toUnsignedInt(b.getShort(0x16));
    boolean fat16 = fatSize16 != 0;

    if (bps != 512) {
      throw corrupt("FAT file system uses a sector size other than 512 bytes (" + bps + ")");
    }
    if (fats != 2) {
      throw corrupt("FAT file system has " + fats + " FATs, expected 2");
    }
    if (spc == 0 || Integer.bitCount(spc) != 1) {
      throw corrupt("invalid sectors per cluster: " + spc);
    }
    BootSector bs;
    if (fat16) {
      if (rootEntries == 0 || rootEntries % 16 != 0) {
        throw corrupt("FAT12/FAT16 root directory of " + rootEntries + " entries");
      }
      int volId = b.getInt(0x27);
      byte[] label = new byte[11];
      b.get(0x2B, label);
      String name = new String(label, StandardCharsets.ISO_8859_1).stripTrailing();
      bs = new BootSector(bps, spc, reserved, fats, total, fatSize16, 0, 0, volId, name, 16, rootEntries);
      if (bs.clusterCount() < FAT16_MIN_CLUSTERS) {
        bs = new BootSector(bps, spc, reserved, fats, total, fatSize16, 0, 0, volId, name, 12, rootEntries);
      }
    } else {
      long fatSize = Integer.toUnsignedLong(b.getInt(0x24));
      if (rootEntries != 0 || fatSize == 0) {
        throw corrupt("neither a FAT32 nor a FAT16 file system");
      }
      int root = b.getInt(0x2C);
      int fsInfo = Short.toUnsignedInt(b.getShort(0x30));
      int volId = b.getInt(0x43);
      byte[] label = new byte[11];
      b.get(0x47, label);
      bs = new BootSector(bps, spc, reserved, fats, total, fatSize, root, fsInfo, volId,
          new String(label, StandardCharsets.ISO_8859_1).stripTrailing(), 32, 0);
      // No minimum cluster count: like Linux, mtools, mega65_ftp and Hyppo we go by the FAT32 BPB
      // layout, so small FAT32 volumes (< 65525 clusters, e.g. from mkfs.fat -F 32) are accepted.
      if (root < 2 || root > bs.maxCluster()) {
        throw corrupt("root cluster out of range: " + root);
      }
    }
    if (bs.clusterCount() < 1) {
      throw corrupt("volume has no data clusters");
    }
    return bs;
  }

  public boolean isFat16() {
    return fatBits == 16;
  }

  public boolean isFat12() {
    return fatBits == 12;
  }

  /** FAT16 and FAT12: the root directory is a fixed area, not a cluster chain. */
  public boolean hasFixedRoot() {
    return fatBits != 32;
  }

  public long fatStart() {
    return reservedSectors;
  }

  /** The FAT16/FAT12 root directory's first sector (relative to the volume); FAT32: where data starts. */
  public long rootDirStart() {
    return reservedSectors + numberOfFats * sectorsPerFat;
  }

  /** The FAT16 root directory's size in sectors; 0 on FAT32. */
  public int rootDirSectors() {
    return rootEntries * 32 / bytesPerSector;
  }

  public long dataStart() {
    return rootDirStart() + rootDirSectors();
  }

  public int bytesPerCluster() {
    return sectorsPerCluster * bytesPerSector;
  }

  public long clusterCount() {
    return (totalSectors - dataStart()) / sectorsPerCluster;
  }

  public int maxCluster() {
    // FAT entries beyond the FAT's capacity cannot be used either.
    long byFat = sectorsPerFat * bytesPerSector * 8 / fatBits - 1;
    long max = Math.min(clusterCount() + 1, byFat);
    return (int) (isFat16() ? Math.min(max, 0xFFF6) : isFat12() ? Math.min(max, 0xFF6) : max);
  }

  private static FileSystemException corrupt(String msg) {
    return new FileSystemException(null, null, msg);
  }
}
