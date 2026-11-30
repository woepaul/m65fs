package io.github.paw.m65fs.cbm;

import io.github.paw.m65fs.cbm.BasicLister.Dialect;
import java.io.ByteArrayOutputStream;
import java.util.Map;

/**
 * PETSCII text (a SEQ file, a text file on the card) as editable Unicode text, both ways and
 * without loss: what {@link #decode} gives, {@link #encode} turns into the same bytes.
 *
 * <ul>
 *   <li>CR ($0D) is a line end ({@code \n}); {@code \r\n} and {@code \n} both encode to CR.
 *   <li>Control codes are written as in BASIC listings, with VICE's petcat names: {@code {clr}},
 *       {@code {rvon}}, {@code {red}} ...; bytes without a name or glyph as {@code {$xx}}.
 *   <li>Other bytes are their glyph in the chosen character set. Where two bytes show the same
 *       glyph (the graphics at $60-$7F repeat $C0-$DF), the one a typed character gives is
 *       written as the glyph, the other as {@code {$xx}}, so nothing changes on the way back.
 * </ul>
 *
 * <p>{@code {} can't be part of PETSCII text otherwise (no PETSCII byte shows as it).
 */
public final class PetsciiText {

  private static final int CR = 0x0d;

  private PetsciiText() {}

  /** A line of the text that can't be PETSCII (a character PETSCII lacks, an unknown name). */
  public static final class EncodingException extends Exception {
    private static final long serialVersionUID = 1L;
    private final int line;

    EncodingException(int line, String message) {
      super("line " + line + ": " + message);
      this.line = line;
    }

    /** The line (1 is the first). */
    public int line() {
      return line;
    }
  }

  /** {@code petscii} as text in character set {@code charset}. */
  public static String decode(byte[] petscii, Petscii.Charset charset) {
    var reverse = BasicTables.bytesByGlyph(charset);
    var sb = new StringBuilder(petscii.length + 16);
    for (byte value : petscii) {
      int b = value & 0xff;
      if (b == CR) {
        sb.append('\n');
        continue;
      }
      String name = BasicTables.controlName(b, Dialect.BASIC_2);
      if (name != null) {
        sb.append('{').append(name).append('}');
        continue;
      }
      int cp = BasicTables.glyph(b, charset);
      if (cp < 0 || reverse.getOrDefault(cp, -1) != b) {
        sb.append(String.format("{$%02x}", b));
      } else {
        sb.appendCodePoint(cp);
      }
    }
    return sb.toString();
  }

  /** {@code text} as PETSCII in character set {@code charset}: the reverse of {@link #decode}. */
  public static byte[] encode(String text, Petscii.Charset charset) throws EncodingException {
    var reverse = BasicTables.bytesByGlyph(charset);
    Map<String, Integer> controls = BasicTables.controlCodes(Dialect.BASIC_2);
    var out = new ByteArrayOutputStream(text.length());
    int line = 1;
    for (int i = 0; i < text.length(); ) {
      int cp = text.codePointAt(i);
      if (cp == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
        i++;
        continue;
      }
      if (cp == '\n') {
        out.write(CR);
        line++;
        i++;
        continue;
      }
      if (cp == '{') {
        int close = text.indexOf('}', i);
        int end = text.indexOf('\n', i);
        if (close < 0 || end >= 0 && end < close) {
          throw new EncodingException(line, "'{' without '}'");
        }
        String name = text.substring(i + 1, close);
        if (name.matches("\\$[0-9a-fA-F]{2}")) {
          out.write(Integer.parseInt(name.substring(1), 16));
        } else if (controls.containsKey(name.toLowerCase())) {
          out.write(controls.get(name.toLowerCase()));
        } else {
          throw new EncodingException(line, "unknown name {" + name + "} (petcat's names, or {$xx})");
        }
        i = close + 1;
        continue;
      }
      Integer b = reverse.get(cp);
      if (b == null) {
        throw new EncodingException(line, "'" + Character.toString(cp) + "' is not in the "
            + (charset == Petscii.Charset.LOWER ? "lower/upper case" : "upper case/graphics") + " character set");
      }
      out.write(b);
      i += Character.charCount(cp);
    }
    return out.toByteArray();
  }
}
