package io.github.paw.m65fs.cbm;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.IntStream;

/**
 * Freshly formatted, empty disk images, byte for byte as VICE's {@code c1541 -format} writes
 * them: header, BAM with only the system sectors allocated, an empty first directory sector.
 */
public final class EmptyImage {

  /** The disk name of new images ("NEW DISK"; {@code DIR} shows it as {@code "new disk"}). */
  public static final byte[] DEFAULT_NAME = "NEW DISK".getBytes(StandardCharsets.US_ASCII);

  /** The disk ID of new images. */
  public static final byte[] DEFAULT_ID = "00".getBytes(StandardCharsets.US_ASCII);

  private EmptyImage() {}

  /** The format a new file of this name gets: by its extension .d64, .d71, .d81, .d80 or .d82 (any case). */
  public static Optional<CbmFormat> formatFor(String fileName) {
    String n = fileName.toLowerCase(Locale.ROOT);
    if (n.endsWith(".d64")) {
      return Optional.of(D64Format.STANDARD);
    }
    if (n.endsWith(".d71")) {
      return Optional.of(new D71Format());
    }
    if (n.endsWith(".d80")) {
      return Optional.of(new D80Format());
    }
    if (n.endsWith(".d82")) {
      return Optional.of(new D82Format());
    }
    return n.endsWith(".d81") ? Optional.of(new D81Format()) : Optional.empty();
  }

  /** An empty image named {@link #DEFAULT_NAME} with ID {@link #DEFAULT_ID}. */
  public static byte[] create(CbmFormat format) {
    return create(format, DEFAULT_NAME, DEFAULT_ID);
  }

  /**
   * An empty image.
   *
   * @param name the disk name, PETSCII, up to 16 bytes
   * @param id the disk ID, PETSCII, 2 bytes
   */
  public static byte[] create(CbmFormat format, byte[] name, byte[] id) {
    if (name.length > 16) {
      throw new IllegalArgumentException("a disk name has at most 16 characters");
    }
    if (id.length != 2) {
      throw new IllegalArgumentException("a disk ID has 2 characters");
    }
    var image = new Image(format);
    writeHeaders(image, format, name, id);
    for (int t = 1; t <= format.tracks(); t++) {
      int track = t;
      format.bamSlot(t).ifPresent(slot -> image.setAllFree(slot, format.sectorsPerTrack(track)));
    }
    for (var ts : allocatedWhenFormatted(format)) {
      image.allocate(format.bamSlot(ts.track()).orElseThrow(), ts.sector());
    }
    byte[] directory = new byte[CbmFormat.SECTOR_SIZE];
    directory[1] = (byte) 0xff; // link 0/$FF: the last directory sector
    image.write(format.firstDirectorySector(), directory);
    return image.bytes;
  }

  /** Header (and on a D81 the BAM sector headers): everything except the BAM entries. */
  private static void writeHeaders(Image image, CbmFormat format, byte[] name, byte[] id) {
    byte[] header = new byte[CbmFormat.SECTOR_SIZE];
    link(header, format.firstDirectorySector());
    header[2] = (byte) format.dosVersion();
    switch (format) {
      case D64Format d64 -> label1541(header, name, id);
      case D71Format d71 -> {
        label1541(header, name, id);
        header[3] = (byte) 0x80; // double-sided
      }
      case D80Format d80 -> label8050(image, header, name, id, 2);
      case D82Format d82 -> label8050(image, header, name, id, 4);
      case D81Format d81 -> {
        padded(header, 0x04, name, 16);
        padded(header, 0x14, new byte[0], 2);
        System.arraycopy(id, 0, header, 0x16, 2);
        header[0x18] = (byte) 0xa0;
        header[0x19] = '3';
        header[0x1a] = 'D';
        padded(header, 0x1b, new byte[0], 2);
        for (int s = 1; s <= 2; s++) {
          byte[] bam = new byte[CbmFormat.SECTOR_SIZE];
          link(bam, s == 1 ? new TrackSector(D81Format.HEADER_TRACK, 2) : new TrackSector(0, 0xff));
          bam[2] = 'D';
          bam[3] = (byte) ~'D';
          System.arraycopy(id, 0, bam, 4, 2);
          bam[6] = (byte) 0xc0; // I/O byte: verify on, check header CRC (as c1541 writes it)
          image.write(new TrackSector(D81Format.HEADER_TRACK, s), bam);
        }
      }
    }
    image.write(format.header(), header);
  }

  /**
   * The 8050/8250 header (link to the first BAM sector, name at $06, ID at $18, DOS type "2C" at
   * $1B) and the headers of its {@code bamSectors} BAM sectors on track 38 (every third sector,
   * each covering 50 tracks: link to the next one, the last to the directory; 'C'; lowest and
   * highest + 1 track).
   */
  private static void label8050(Image image, byte[] header, byte[] name, byte[] id, int bamSectors) {
    link(header, new TrackSector(D80Format.BAM_TRACK, 0));
    padded(header, 0x06, name, 16);
    padded(header, 0x16, new byte[0], 2);
    System.arraycopy(id, 0, header, 0x18, 2);
    header[0x1a] = (byte) 0xa0;
    header[0x1b] = '2';
    header[0x1c] = 'C';
    padded(header, 0x1d, new byte[0], 4);
    int tracks = image.format.tracks();
    for (int k = 0; k < bamSectors; k++) {
      byte[] bam = new byte[CbmFormat.SECTOR_SIZE];
      link(bam, k + 1 < bamSectors ? new TrackSector(D80Format.BAM_TRACK, 3 * (k + 1))
          : image.format.firstDirectorySector());
      bam[2] = 'C';
      bam[4] = (byte) (D80Format.TRACKS_PER_BAM * k + 1);
      bam[5] = (byte) Math.min(D80Format.TRACKS_PER_BAM * (k + 1) + 1, tracks + 1);
      image.write(new TrackSector(D80Format.BAM_TRACK, 3 * k), bam);
    }
  }

  /** The 1541/1571 label: name at $90, ID at $A2, DOS type "2A" at $A5, $A0 between. */
  private static void label1541(byte[] header, byte[] name, byte[] id) {
    padded(header, 0x90, name, 16);
    padded(header, 0xa0, new byte[0], 2);
    System.arraycopy(id, 0, header, 0xa2, 2);
    header[0xa4] = (byte) 0xa0;
    header[0xa5] = '2';
    header[0xa6] = 'A';
    padded(header, 0xa7, new byte[0], 4);
  }

  /** The sectors a fresh disk has allocated: header, BAM and first directory sector (D71: all of track 53). */
  private static List<TrackSector> allocatedWhenFormatted(CbmFormat format) {
    return switch (format) {
      case D64Format d64 -> List.of(new TrackSector(18, 0), new TrackSector(18, 1));
      case D71Format d71 -> {
        var sectors = new ArrayList<>(List.of(new TrackSector(18, 0), new TrackSector(18, 1)));
        IntStream.range(0, d71.sectorsPerTrack(D71Format.SECOND_BAM_TRACK))
            .forEach(s -> sectors.add(new TrackSector(D71Format.SECOND_BAM_TRACK, s)));
        yield sectors;
      }
      case D81Format d81 -> IntStream.rangeClosed(0, 3).mapToObj(s -> new TrackSector(D81Format.HEADER_TRACK, s))
          .toList();
      case D80Format d80 -> sectors8050(2);
      case D82Format d82 -> sectors8050(4);
    };
  }

  /** Header 39/0, first directory sector 39/1 and the BAM sectors 38/0, 38/3 (38/6, 38/9). */
  private static List<TrackSector> sectors8050(int bamSectors) {
    var sectors = new ArrayList<>(List.of(new TrackSector(D80Format.HEADER_TRACK, 0),
        new TrackSector(D80Format.HEADER_TRACK, 1)));
    for (int k = 0; k < bamSectors; k++) {
      sectors.add(new TrackSector(D80Format.BAM_TRACK, 3 * k));
    }
    return sectors;
  }

  private static void link(byte[] sector, TrackSector to) {
    sector[0] = (byte) to.track();
    sector[1] = (byte) to.sector();
  }

  private static void padded(byte[] sector, int offset, byte[] text, int length) {
    Arrays.fill(sector, offset, offset + length, (byte) 0xa0);
    System.arraycopy(text, 0, sector, offset, text.length);
  }

  /** An image being written: sector views into one byte array. */
  private static final class Image {
    final CbmFormat format;
    final byte[] bytes;
    final int[] trackStart;

    Image(CbmFormat format) {
      this.format = format;
      this.bytes = new byte[(int) format.imageSize()];
      this.trackStart = new int[format.tracks() + 2];
      for (int t = 1; t <= format.tracks(); t++) {
        trackStart[t + 1] = trackStart[t] + format.sectorsPerTrack(t);
      }
    }

    void write(TrackSector ts, byte[] sector) {
      System.arraycopy(sector, 0, bytes, offset(ts), CbmFormat.SECTOR_SIZE);
    }

    void setAllFree(BamSlot slot, int sectors) {
      put(slot.countSector(), slot.countOffset(), sectors);
      for (int s = 0; s < sectors; s++) {
        setBit(slot, s, true);
      }
    }

    void allocate(BamSlot slot, int sector) {
      setBit(slot, sector, false);
      int at = offset(slot.countSector()) + slot.countOffset();
      bytes[at]--;
    }

    private void setBit(BamSlot slot, int sector, boolean free) {
      int at = offset(slot.bitmapSector()) + slot.bitmapOffset() + sector / 8;
      int mask = 1 << (sector % 8);
      bytes[at] = (byte) (free ? bytes[at] | mask : bytes[at] & ~mask);
    }

    private void put(TrackSector ts, int offset, int value) {
      bytes[offset(ts) + offset] = (byte) value;
    }

    private int offset(TrackSector ts) {
      return (trackStart[ts.track()] + ts.sector()) * CbmFormat.SECTOR_SIZE;
    }
  }
}
