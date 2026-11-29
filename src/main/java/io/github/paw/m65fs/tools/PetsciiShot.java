package io.github.paw.m65fs.tools;

import io.github.paw.m65fs.cbm.Petscii;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;

/**
 * A text screen of the MEGA65 as Unicode text ({@code m65.petsciishot}), optionally with ANSI
 * colours: the screens of C64 mode (40 x 25) and of BASIC 65 (80 x 25, 40 x 25, 80 x 50). The
 * transfer helper saves the ROM's variables, the VIC registers and the start of colour RAM when
 * it starts (before it sets up its own screen); the screen RAM is read where the ROM keeps it.
 * The character set can't be told (only the VIC knew it): upper case/graphics unless chosen.
 */
final class PetsciiShot {

  /** Where the helper keeps what it found (helper.a: SHOTVIC, SHOTMARK, SHOTCOL). */
  static final int SHOT_VIC = 0x6e00;
  static final int SHOT_MARK = 0x6e80;
  static final int SHOT_COLOURS = 0x7000;
  static final int SHOT_COLOURS_LEN = 4096;
  static final int SHOT_LOW = 0x8000;

  /** Memory of the MEGA65 (28-bit addresses). */
  interface Memory {
    byte[] read(int address, int count) throws IOException;
  }

  /**
   * The text screen as the ROM set it up. The VIC registers can't say: the hypervisor's
   * Ethernet trigger resets them to C64 values before the helper runs. So the layout comes from
   * the ROM's variables, which the helper saves ($0000-$03FF), and BASIC 65's editor mode byte.
   */
  record Layout(boolean c64, int screen, int columns, int rows, int lineStep, int background) {

    /** C64 BASIC's vectors at $0300-$0303 (IERROR $E38B, IMAIN $A483): C64 mode. */
    private static final byte[] C64_VECTORS = {(byte) 0x8b, (byte) 0xe3, (byte) 0x83, (byte) 0xa4};

    /**
     * @param low $0000-$03FF as the helper found them
     * @param vic the VIC registers as the helper found them (only the background colour, $D021,
     *     survives the trigger)
     */
    static Layout of(byte[] low, byte[] vic) {
      int background = u(vic, 0x21);
      if (Arrays.equals(Arrays.copyOfRange(low, 0x300, 0x304), C64_VECTORS)) {
        return new Layout(true, u(low, 0x288) << 8, 40, 25, 40, background);   // KERNAL's HIBASE
      }
      int mode = u(low, 0xd7);              // BASIC 65 editor: bit 7 = 40 columns, bit 6 = 50 rows
      int columns = (mode & 0x80) != 0 ? 40 : 80;
      boolean fifty = (mode & 0x40) != 0;
      return new Layout(false, fifty ? 0x40800 : 0x0800, columns, fifty ? 50 : 25, columns, background);
    }
  }

  /** Reversed glyphs that have a Unicode character of their own (plain text has no reverse). */
  private static final Map<Integer, Integer> REVERSED = Map.ofEntries(
      Map.entry((int) ' ', 0x2588), Map.entry(0x2588, (int) ' '),
      Map.entry(0x2584, 0x2580), Map.entry(0x2580, 0x2584),     // lower / upper half block
      Map.entry(0x258c, 0x2590), Map.entry(0x2590, 0x258c),     // left / right half block
      Map.entry(0x2596, 0x259c), Map.entry(0x259c, 0x2596),     // quadrants
      Map.entry(0x2597, 0x259b), Map.entry(0x259b, 0x2597),
      Map.entry(0x2598, 0x259f), Map.entry(0x259f, 0x2598),
      Map.entry(0x259d, 0x2599), Map.entry(0x2599, 0x259d),
      Map.entry(0x259a, 0x259e), Map.entry(0x259e, 0x259a),
      Map.entry(0x2592, 0x2592));

  private PetsciiShot() {}

  /**
   * The screen as text, one line per row; with {@code palette} (RGB per colour index, or
   * null) in ANSI 24-bit colours, else plain (trailing blanks cut).
   */
  static String render(Layout l, byte[] screen, byte[] colours, int[] palette, Petscii.Charset charset) {
    var sb = new StringBuilder();
    for (int r = 0; r < l.rows(); r++) {
      var line = new StringBuilder();
      int fg = -1;
      int bg = -1;
      for (int c = 0; c < l.columns(); c++) {
        int i = r * l.lineStep() + c;
        int code = u(screen, i);
        int colour = colours == null ? 1 : u(colours, i) & 0x0f;
        boolean reverse = code >= 0x80;
        int glyph = Petscii.toUnicode(screenCodeToPetscii(code), charset);
        if (palette == null) {
          line.appendCodePoint(reverse ? REVERSED.getOrDefault(glyph, glyph) : glyph);
          continue;
        }
        int f = palette[colour & 0xff];
        int b = palette[l.background() & 0xff];
        if (reverse) {
          int t = f;
          f = b;
          b = t;
        }
        if (f != fg) {
          line.append(String.format("\u001b[38;2;%d;%d;%dm", f >> 16, f >> 8 & 0xff, f & 0xff));
          fg = f;
        }
        if (b != bg) {
          line.append(String.format("\u001b[48;2;%d;%d;%dm", b >> 16, b >> 8 & 0xff, b & 0xff));
          bg = b;
        }
        line.appendCodePoint(glyph);
      }
      sb.append(palette == null ? line.toString().stripTrailing() : line + "\u001b[0m").append('\n');
    }
    return sb.toString();
  }

  /** Screen code (0-127) to the PETSCII code that shows the same glyph. */
  static int screenCodeToPetscii(int sc) {
    sc &= 0x7f;
    if (sc < 0x20) {
      return sc + 0x40;
    }
    if (sc < 0x40) {
      return sc;
    }
    if (sc < 0x60) {
      return sc + 0x80;
    }
    return sc + 0x40;
  }

  /** The MEGA65 palette registers ($D100/$D200/$D300: red, green, blue, nibbles swapped) as RGB. */
  static int[] palette(byte[] red, byte[] green, byte[] blue) {
    int[] p = new int[red.length];
    for (int i = 0; i < p.length; i++) {
      p[i] = swap(red[i]) << 16 | swap(green[i]) << 8 | swap(blue[i]);
    }
    return p;
  }

  private static int swap(byte b) {
    int v = b & 0xff;
    return (v & 0x0f) << 4 | v >> 4;
  }

  /** Reads what the helper saved and the screen RAM, and renders it. */
  static String shoot(Memory m, Boolean colour, Petscii.Charset charset) throws IOException {
    byte[] mark = m.read(SHOT_MARK, 4);
    if (!"SHOT".equals(new String(mark, java.nio.charset.StandardCharsets.US_ASCII))) {
      throw new IOException("no screen saved: the transfer helper's own screen was showing when it started"
          + " (RUN/STOP on the MEGA65 first)");
    }
    Layout l = Layout.of(readLong(m, SHOT_LOW, 1024), m.read(SHOT_VIC, 128));
    int length = l.rows() * l.lineStep();
    byte[] screen = readLong(m, l.screen(), length);
    byte[] colours = null;
    if (length <= SHOT_COLOURS_LEN) {
      colours = readLong(m, SHOT_COLOURS, length);   // colour RAM from its start, as the screen
    }
    int[] palette = null;
    if (colour) {
      palette = palette(readLong(m, 0xffd3100, 256), readLong(m, 0xffd3200, 256), readLong(m, 0xffd3300, 256));
    }
    return render(l, screen, colours, palette, charset != null ? charset : Petscii.Charset.UPPER);
  }

  private static byte[] readLong(Memory m, int address, int count) throws IOException {
    byte[] b = new byte[count];
    for (int off = 0; off < count; off += 256) {
      int n = Math.min(256, count - off);
      System.arraycopy(m.read(address + off, n), 0, b, off, n);
    }
    return b;
  }

  private static int u(byte[] b, int i) {
    return i < b.length ? b[i] & 0xff : 0;
  }
}
