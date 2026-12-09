package io.github.paw.m65fs.launch;

import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/**
 * What a ROM image is, from its own bytes rather than its file name: a MEGA65 ROM, an original
 * C65 ROM or OpenROMs, with its version and a CRC32 of the whole image (two images with the same
 * version string can differ). The rules are those of the freeze menu ({@code detect_rom} in
 * mega65-freezemenu): a version string {@code V9xxxxx} at offset $16 ({@code V92...} and later:
 * MEGA65, earlier: C65), or {@code OYYMMDDCC} and spaces at offset $10 (OpenROMs).
 *
 * @param version the version without its prefix ({@code 920423}), or null if unknown
 */
public record RomInfo(Kind kind, String version, long crc32, int size) {

  /** A ROM image: 128 KiB, in the MEGA65's RAM at $20000-$3FFFF. */
  public static final int SIZE = 128 << 10;

  public enum Kind {
    MEGA65("MEGA65"), C65("C65"), OPEN_ROMS("OpenROMs"), UNKNOWN("unknown ROM"), NOT_A_ROM("not a ROM");

    private final String label;

    Kind(String label) {
      this.label = label;
    }

    @Override
    public String toString() {
      return label;
    }
  }

  /** Bytes at the start of a ROM that tell what it is: see {@link #ofHeader}. */
  public static final int HEADER = 32;

  public static RomInfo of(byte[] image) {
    var crc = new CRC32();
    crc.update(image);
    if (image.length != SIZE) {
      return new RomInfo(Kind.NOT_A_ROM, null, crc.getValue(), image.length);
    }
    RomInfo h = ofHeader(image);
    return new RomInfo(h.kind(), h.version(), crc.getValue(), SIZE);
  }

  /**
   * Kind and version from the first {@value #HEADER} bytes alone (as read from the MEGA65's
   * RAM); {@link #crc32} is -1 then.
   */
  public static RomInfo ofHeader(byte[] header) {
    String v = text(header, 0x16, 7);
    if (v.charAt(0) == 'V' && v.charAt(1) == '9' && digits(v.substring(1))) {
      return new RomInfo(v.charAt(2) >= '2' ? Kind.MEGA65 : Kind.C65, v.substring(1), -1, SIZE);
    }
    String o = text(header, 0x10, 16);
    if (o.charAt(0) == 'O' && o.startsWith("20", 7) && o.charAt(9) == ' ') {
      return new RomInfo(Kind.OPEN_ROMS, o.substring(1, 7), -1, SIZE);   // YYMMDD
    }
    return new RomInfo(Kind.UNKNOWN, null, -1, SIZE);
  }

  /** {@code MEGA65 920423}, {@code unknown ROM}, {@code not a ROM}. */
  public String name() {
    return version == null ? kind.toString() : kind + " " + version;
  }

  /** {@link #name} with the CRC32, or for a file of another size the size. */
  public String describe() {
    return kind == Kind.NOT_A_ROM
        ? String.format("not a ROM (%d bytes, a ROM has %d)", size, SIZE)
        : String.format("%-15s crc32 %08x", name(), crc32);
  }

  private static String text(byte[] b, int from, int n) {
    return new String(b, from, n, StandardCharsets.ISO_8859_1);
  }

  private static boolean digits(String s) {
    return s.chars().allMatch(Character::isDigit);
  }
}
