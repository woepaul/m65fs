package io.github.paw.m65fs.cbm;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Lists tokenized BASIC programs as {@code LIST} shows them: line number, a space, the line as
 * stored (no spaces added), keywords spelled out. Dialects: C64 BASIC 2, PET BASIC 4, C16/Plus/4
 * BASIC 3.5, C128 BASIC 7 and MEGA65 BASIC 65. Text in strings and REMs goes through {@link Petscii} in the chosen character set;
 * control codes there are written as {@code {clr}}, {@code {rvon}}, {@code {wht}} ... (the names
 * VICE's {@code petcat} uses, so a listing can be tokenized again), others as {@code {$xx}}.
 */
public final class BasicLister {

  /** A BASIC dialect and the load address its programs normally have. */
  public enum Dialect {
    BASIC_2(0x0801), BASIC_4(0x0401), BASIC_35(0x1001), BASIC_7(0x1c01), BASIC_65(0x2001);

    private final int loadAddress;

    Dialect(int loadAddress) {
      this.loadAddress = loadAddress;
    }

    public int loadAddress() {
      return loadAddress;
    }

    /** The dialect of a program loaded at {@code address}, if it is one of the usual ones. */
    public static Optional<Dialect> forLoadAddress(int address) {
      return Arrays.stream(values()).filter(d -> d.loadAddress == address).findFirst();
    }
  }

  /**
   * The BASIC program {@code prg} (load address first) moved to {@code address}, as the machine's
   * {@code LOAD} does with a program saved on another machine: the new load address and the
   * line links recomputed; the lines themselves (tokens) stay.
   *
   * @throws NotBasicException if {@code prg} isn't a chain of BASIC lines
   */
  public static byte[] relocate(byte[] prg, int address) throws NotBasicException {
    if (prg.length < 4) {
      throw new NotBasicException("Too short for a BASIC program");
    }
    byte[] out = prg.clone();
    out[0] = (byte) address;
    out[1] = (byte) (address >> 8);
    int pos = 2;
    int at = address;
    while (pos + 1 < out.length && ((out[pos] & 0xff) | (out[pos + 1] & 0xff)) != 0) {
      int end = pos + 4;  // after the link and the line number: the line's tokens up to a 0
      while (end < out.length && out[end] != 0) {
        end++;
      }
      if (end >= out.length) {
        throw new NotBasicException("A line without its end");
      }
      int next = at + (end + 1 - pos);
      out[pos] = (byte) next;
      out[pos + 1] = (byte) (next >> 8);
      at = next;
      pos = end + 1;
    }
    if (pos + 1 >= out.length) {
      throw new NotBasicException("No end of the program");
    }
    return out;
  }

  /** Not a BASIC program (or a damaged one). */
  public static final class NotBasicException extends Exception {
    NotBasicException(String message) {
      super(message);
    }
  }

  private BasicLister() {}

  // ------------------------------------------------------------------ listing

  private static final int TOKEN_REM = 0x8f;
  private static final int PI = 0xff;

  /**
   * The lines of {@code prg} (a program file: load address, then the program).
   *
   * @param charset upper case/graphics (as after power-on: keywords in capitals) or lower/upper
   *     case (keywords in lower case, as on the machine after Shift+MEGA)
   * @throws NotBasicException if the bytes are not a BASIC program
   */
  public static List<String> list(byte[] prg, Dialect dialect, Petscii.Charset charset) throws NotBasicException {
    if (prg.length < 2) {
      throw new NotBasicException("Too short for a program file");
    }
    int load = (prg[0] & 0xff) | (prg[1] & 0xff) << 8;
    var lines = new ArrayList<String>();
    int at = 2;
    while (true) {
      if (at + 2 > prg.length) {
        throw new NotBasicException("The program ends without its end marker (offset " + at + ")");
      }
      int link = word(prg, at);
      if (link == 0) {
        return lines;
      }
      if (link <= load + at - 2 || at + 4 > prg.length) {
        throw new NotBasicException("No BASIC line at offset " + at + " (link $" + Integer.toHexString(link) + ")");
      }
      int number = word(prg, at + 2);
      int end = at + 4;
      while (end < prg.length && prg[end] != 0) {
        end++;
      }
      if (end >= prg.length) {
        throw new NotBasicException("Line " + number + " has no end");
      }
      lines.add(number + " " + line(prg, at + 4, end, dialect, charset));
      at = end + 1;
    }
  }

  private static String line(byte[] prg, int from, int to, Dialect dialect, Petscii.Charset charset) {
    var sb = new StringBuilder();
    boolean quoted = false;
    boolean remark = false;
    for (int i = from; i < to; i++) {
      int b = prg[i] & 0xff;
      if (b == '"') {
        quoted = !quoted;
        sb.append('"');
      } else if (quoted || remark) {
        text(sb, b, charset, dialect);
      } else if (b == PI) {
        sb.append('π');
      } else if (b >= 0x80) {
        String keyword;
        boolean prefixes = dialect == Dialect.BASIC_7 || dialect == Dialect.BASIC_65;
        if ((b == 0xce || b == 0xfe) && prefixes && i + 1 < to) {
          int next = prg[++i] & 0xff;
          keyword = BasicTables.prefixed(b, next, dialect);
          if (keyword == null) {
            sb.append(String.format("{$%02x}{$%02x}", b, next));
            continue;
          }
        } else {
          keyword = BasicTables.keyword(b, dialect);
        }
        if (keyword == null) {
          text(sb, b, charset, dialect); // not a token in this dialect
        } else {
          sb.append(charset == Petscii.Charset.LOWER ? keyword.toLowerCase(Locale.ROOT) : keyword);
          remark = b == TOKEN_REM;
        }
      } else {
        text(sb, b, charset, dialect);
      }
    }
    return sb.toString();
  }

  /** A character in a string or REM: its glyph, or the name of a control code. */
  private static void text(StringBuilder sb, int b, Petscii.Charset charset, Dialect dialect) {
    String name = BasicTables.controlName(b, dialect);
    if (name != null) {
      sb.append('{').append(name).append('}');
      return;
    }
    int cp = BasicTables.glyph(b, charset);
    if (cp < 0) {
      sb.append(String.format("{$%02x}", b));
    } else {
      sb.appendCodePoint(cp);
    }
  }

  private static int word(byte[] b, int at) {
    return (b[at] & 0xff) | (b[at + 1] & 0xff) << 8;
  }
}
