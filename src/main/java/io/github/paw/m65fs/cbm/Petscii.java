package io.github.paw.m65fs.cbm;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * PETSCII to Unicode: text (as the MEGA65's {@code TYPE} command shows it, for
 * {@code m65.cat -p/-P}) and file names in disk images ({@link #toName}, {@link #fromName}).
 * Two character sets, as on the machine: lower/upper case (after
 * Shift+C=, the one text files are written for: $41-$5A lower case, $C1-$DA and $61-$7A upper
 * case) and upper case/graphics (the power-on default: $41-$5A upper case, $C1-$DA and $61-$7A
 * graphics such as card suits and diagonal lines). Line ends are
 * carriage returns ($0D, also $8D, and CR LF counts once); colour, cursor and other control codes
 * are dropped. Graphics characters map to box drawing, block elements and the Symbols for Legacy
 * Computing block (Unicode 13), following the mapping proposed for PETSCII in Unicode L2/19-025.
 */
public final class Petscii {

  private Petscii() {}

  /** $A0-$BF in the lower/upper case set ($E0-$FE repeat them). */
  private static final int[] GRAPHICS_A0 = {
      0x00A0, 0x258C, 0x2584, 0x2594, 0x2581, 0x258F, 0x2592, 0x2595,
      0x1FB8F, 0x1FB99, 0x1FB87, 0x251C, 0x2597, 0x2514, 0x2510, 0x2582,
      0x250C, 0x2534, 0x252C, 0x2524, 0x258E, 0x258D, 0x1FB88, 0x1FB82,
      0x1FB83, 0x2583, 0x2713, 0x2596, 0x259D, 0x2518, 0x2598, 0x259A};

  /** $C0, $DB-$DF in the lower/upper case set ($60, $7B-$7F repeat them). */
  private static final int[] GRAPHICS_C0 = {0x2500};
  private static final int[] GRAPHICS_DB = {0x253C, 0x1FB8C, 0x2502, 0x1FB96, 0x1FB98};

  /** $60-$7F (and $C0-$DF) in the upper case/graphics set. */
  private static final int[] UPPER_60 = {
      0x2500, 0x2660, 0x1FB72, 0x1FB78, 0x1FB77, 0x1FB76, 0x1FB7A, 0x1FB71,
      0x1FB74, 0x256E, 0x2570, 0x256F, 0x1FB7C, 0x2572, 0x2571, 0x1FB7D,
      0x1FB7E, 0x25CF, 0x1FB7B, 0x2665, 0x1FB70, 0x256D, 0x2573, 0x25CB,
      0x2663, 0x1FB75, 0x2666, 0x253C, 0x1FB8C, 0x2502, 0x03C0, 0x25E5};

  /** The two character sets. */
  public enum Charset {
    /** Lower/upper case (text files). */
    LOWER,
    /** Upper case/graphics (the power-on default; PETSCII art, listings). */
    UPPER
  }

  /** {@link #toUnicode(int, Charset)} in the lower/upper case set. */
  public static int toUnicode(int b) {
    return toUnicode(b, Charset.LOWER);
  }

  /** The Unicode code point for {@code b}, '\n' for a line end, or -1 for a control code (dropped). */
  public static int toUnicode(int b, Charset set) {
    b &= 0xff;
    if (b == 0x0d || b == 0x8d || b == 0x0a) {
      return '\n';
    }
    if (b < 0x20 || b >= 0x80 && b < 0xa0) {
      return -1;
    }
    if (set == Charset.UPPER) {
      if (b >= 0x41 && b <= 0x5a) {
        return b; // A-Z
      }
      if (b >= 0x60 && b <= 0x7f || b >= 0xc0 && b <= 0xdf) {
        return UPPER_60[b & 0x1f];
      }
      if (b == 0xa9 || b == 0xe9) {
        return 0x25E4; // ◤ (lower/upper case set: a checkerboard triangle)
      }
      if (b == 0xba || b == 0xfa) {
        return 0x1FB7F; // (lower/upper case set: ✓)
      }
      if (b == 0xff) {
        return 0x03C0; // π
      }
    }
    if (b >= 0x41 && b <= 0x5a) {
      return b + 0x20; // a-z
    }
    if (b >= 0x61 && b <= 0x7a || b >= 0xc1 && b <= 0xda) {
      return 'A' + (b & 0x1f) - 1;
    }
    return switch (b) {
      case 0x5c -> 0x00A3; // £
      case 0x5e -> 0x2191; // ↑
      case 0x5f -> 0x2190; // ←
      case 0x60, 0xc0 -> GRAPHICS_C0[0];
      case 0xff -> GRAPHICS_DB[3];
      default -> {
        if (b >= 0x7b && b <= 0x7f) {
          yield GRAPHICS_DB[b - 0x7b];
        }
        if (b >= 0xdb && b <= 0xdf) {
          yield GRAPHICS_DB[b - 0xdb];
        }
        if (b >= 0xa0 && b <= 0xbf) {
          yield GRAPHICS_A0[b - 0xa0];
        }
        if (b >= 0xe0 && b <= 0xfe) {
          yield GRAPHICS_A0[b - 0xe0];
        }
        yield b; // space, digits, punctuation, @ [ ]: as in ASCII
      }
    };
  }

  /** Copies {@code in} to {@code out} converted, in the lower/upper case set. */
  public static void copy(InputStream in, PrintStream out) throws IOException {
    copy(in, out, Charset.LOWER);
  }

  /** Copies {@code in} to {@code out} converted. */
  public static void copy(InputStream in, PrintStream out, Charset set) throws IOException {
    byte[] buf = new byte[8192];
    StringBuilder sb = new StringBuilder();
    boolean afterCr = false;
    for (int n; (n = in.read(buf)) > 0; ) {
      for (int i = 0; i < n; i++) {
        int b = buf[i] & 0xff;
        boolean lf = b == 0x0a;
        if (lf && afterCr) {
          afterCr = false; // CR LF: one line end
          continue;
        }
        afterCr = b == 0x0d || b == 0x8d;
        int c = toUnicode(b, set);
        if (c >= 0) {
          sb.appendCodePoint(c);
        }
      }
      out.print(sb);
      sb.setLength(0);
    }
    out.flush();
  }

  // ------------------------------------------------------------------ ANSI colours

  /** The C64's 16 colours as RGB (VICE's "Pepto" palette), by colour index (0 black, 1 white, …). */
  private static final int[] PALETTE = {
      0x000000, 0xffffff, 0x68372b, 0x70a4b2, 0x6f3d86, 0x588d43, 0x352879, 0xb8c76f,
      0x6f4f25, 0x433900, 0x9a6759, 0x444444, 0x6c6c6c, 0x9ad284, 0x6c5eb5, 0x959595};

  /** The C64's 16 colours as RGB (0xRRGGBB), by colour index. */
  public static int[] palette() {
    return PALETTE.clone();
  }

  /** The colour index the control code {@code b} switches to (CTRL+1 … C=+8), or -1. */
  public static int colourOf(int b) {
    return switch (b & 0xff) {
      case 0x90 -> 0;   // black
      case 0x05 -> 1;   // white
      case 0x1c -> 2;   // red
      case 0x9f -> 3;   // cyan
      case 0x9c -> 4;   // purple
      case 0x1e -> 5;   // green
      case 0x1f -> 6;   // blue
      case 0x9e -> 7;   // yellow
      case 0x81 -> 8;   // orange
      case 0x95 -> 9;   // brown
      case 0x96 -> 10;  // light red
      case 0x97 -> 11;  // dark grey
      case 0x98 -> 12;  // grey
      case 0x99 -> 13;  // light green
      case 0x9a -> 14;  // light blue
      case 0x9b -> 15;  // light grey
      default -> -1;
    };
  }

  /** The ANSI escape that sets the foreground to C64 colour {@code index} (24-bit). */
  private static String ansiColour(int index) {
    int rgb = PALETTE[index];
    return "\u001b[38;2;" + (rgb >> 16) + ";" + (rgb >> 8 & 0xff) + ";" + (rgb & 0xff) + "m";
  }

  private static final String ANSI_REVERSE = "\u001b[7m";
  private static final String ANSI_REVERSE_OFF = "\u001b[27m";
  private static final String ANSI_RESET = "\u001b[0m";
  private static final String ANSI_DEFAULT_COLOUR = "\u001b[39m";

  /**
   * A name (or a line) for a terminal: its glyphs, its colour codes as ANSI 24-bit colours (the
   * C64 palette), reverse on/off ($12/$92) as ANSI reverse, other control codes left out; the
   * colours reset at the end. For looking at only: the result is no name ({@link #toName} is).
   */
  public static String toAnsi(byte[] text, Charset set) {
    var sb = new StringBuilder();
    boolean styled = false;
    for (byte x : text) {
      int b = x & 0xff;
      int colour = colourOf(b);
      if (colour >= 0) {
        sb.append(ansiColour(colour));
        styled = true;
      } else if (b == 0x12 || b == 0x92) {
        sb.append(b == 0x12 ? ANSI_REVERSE : ANSI_REVERSE_OFF);
        styled = true;
      } else {
        int cp = toUnicode(b, set);
        if (cp >= 0 && cp != '\n') {
          sb.appendCodePoint(cp);
        }
      }
    }
    return styled ? sb.append(ANSI_RESET).toString() : sb.toString();
  }

  /**
   * {@link #copy} for a terminal: colour codes and reverse on/off as in {@link #toAnsi}; reverse
   * ends at a line end (as RETURN does on the machine), the colour goes on; reset at the end.
   */
  public static void copyAnsi(InputStream in, PrintStream out, Charset set) throws IOException {
    var ansi = new AnsiStream(out, set, true, false);
    byte[] buf = new byte[8192];
    for (int n; (n = in.read(buf)) > 0; ) {
      ansi.write(buf, 0, n);
    }
    ansi.finish();
  }

  /**
   * PETSCII text for a terminal, written in pieces (a stream that arrives in parts keeps its
   * state between them): line ends as for {@link #copy}, with {@code colour} the colour codes and
   * reverse on/off as in {@link #copyAnsi}, with {@code switchCase} the case switches ($0E lower,
   * $8E upper) change the set, as on the screen.
   */
  public static final class AnsiStream {
    private final PrintStream out;
    private final boolean colour;
    private final boolean switchCase;
    private final StringBuilder sb = new StringBuilder();
    private Charset set;
    private boolean afterCr;
    private boolean reverse;
    private boolean styled;
    private int normal = -1;

    public AnsiStream(PrintStream out, Charset set, boolean colour, boolean switchCase) {
      this.out = out;
      this.set = set;
      this.colour = colour;
      this.switchCase = switchCase;
    }

    /**
     * The colour (index) text has when nothing highlights it: its colour code switches back to the
     * terminal's own colour instead of setting this one (-1: none).
     */
    public void normalColour(int index) {
      normal = index;
    }

    /** Converts and prints {@code len} bytes at {@code off}, then flushes. */
    public void write(byte[] buf, int off, int len) {
      for (int i = off; i < off + len; i++) {
        int b = buf[i] & 0xff;
        boolean lf = b == 0x0a;
        if (lf && afterCr) {
          afterCr = false; // CR LF: one line end
          continue;
        }
        afterCr = b == 0x0d || b == 0x8d;
        int c = colour ? colourOf(b) : -1;
        if (c >= 0) {
          sb.append(c == normal ? ANSI_DEFAULT_COLOUR : ansiColour(c));
          styled = true;
        } else if (colour && (b == 0x12 || b == 0x92)) {
          reverse = b == 0x12;
          sb.append(reverse ? ANSI_REVERSE : ANSI_REVERSE_OFF);
          styled = true;
        } else if (switchCase && (b == 0x0e || b == 0x8e)) {
          set = b == 0x0e ? Charset.LOWER : Charset.UPPER;
        } else {
          c = toUnicode(b, set);
          if (c == '\n' && reverse) {
            sb.append(ANSI_REVERSE_OFF);
            reverse = false;
          }
          if (c >= 0) {
            sb.appendCodePoint(c);
          }
        }
      }
      out.print(sb);
      sb.setLength(0);
      out.flush();
    }

    /** Resets the colours (if any were set). */
    public void finish() {
      if (styled) {
        out.print(ANSI_RESET);
        styled = false;
      }
      out.flush();
    }
  }

  /** The width of {@code s} in a terminal: its code points, without ANSI escapes ({@code ESC[…m}). */
  public static int displayWidth(String s) {
    String plain = s.replaceAll("\u001b\\[[0-9;]*m", "");
    return plain.codePointCount(0, plain.length());
  }

  /** Whether a name made by {@link #toName} has a control code (U+E000 + byte) in it. */
  public static boolean hasControlCodes(String name) {
    return name.codePoints().anyMatch(cp -> cp >= CONTROL_BASE && cp <= CONTROL_BASE + 0xff);
  }

  // ------------------------------------------------------------------ file names

  /** Where control codes in names go: U+E000 + the byte (private use; they have no glyph). */
  private static final int CONTROL_BASE = 0xE000;

  /**
   * A file name (or disk name) as a string, in the given character set. Every byte maps to
   * exactly one code point and back ({@link #fromName}): {@code /} becomes U+2215 (the path
   * separator can't be part of a name), control codes become U+E000 + the byte, and where
   * the two sets show the same glyph for two bytes, the second byte gets its own code point.
   */
  public static String toName(byte[] name, Charset set) {
    StringBuilder sb = new StringBuilder(name.length);
    for (byte b : name) {
      sb.appendCodePoint(nameCodePoint(b & 0xff, set));
    }
    return sb.toString();
  }

  /** The PETSCII bytes of a name made by {@link #toName}, or empty if {@code name} has a character no byte maps to. */
  public static Optional<byte[]> fromName(String name, Charset set) {
    var table = reverse(set);
    byte[] out = new byte[name.codePointCount(0, name.length())];
    int i = 0;
    for (int cp : name.codePoints().toArray()) {
      Integer b = table.get(cp);
      if (b == null) {
        return Optional.empty();
      }
      out[i++] = (byte) b.intValue();
    }
    return Optional.of(out);
  }

  private static int nameCodePoint(int b, Charset set) {
    if (b == '/') {
      return 0x2215; // DIVISION SLASH
    }
    if (b == 0xff) {
      return CONTROL_BASE + b; // duplicates $DE (π or the checkerboard) on the machine
    }
    if (b >= 0xe0) {
      return CONTROL_BASE + b; // $E0-$FE show the same glyphs as $A0-$BE
    }
    if (b >= 0x60 && b <= 0x7f) {
      return CONTROL_BASE + b; // $60-$7F show the same glyphs as $C0-$DF
    }
    int cp = toUnicode(b, set);
    return cp < 0 || cp == '\n' ? CONTROL_BASE + b : cp;
  }

  private static final Map<Charset, Map<Integer, Integer>> REVERSE =
      new EnumMap<>(Charset.class);

  private static synchronized Map<Integer, Integer> reverse(Charset set) {
    return REVERSE.computeIfAbsent(set, s -> {
      var m = new HashMap<Integer, Integer>();
      for (int b = 0; b < 256; b++) {
        Integer old = m.putIfAbsent(nameCodePoint(b, s), b);
        if (old != null) {
          throw new IllegalStateException("PETSCII $" + Integer.toHexString(b) + " and $"
              + Integer.toHexString(old) + " map to the same character");
        }
      }
      return Map.copyOf(m);
    });
  }
}
