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
 *       glyph ($60-$7F repeat $C0-$DF, with the capitals of the lower/upper case set; $E0-$FE
 *       repeat $A0-$BE), the byte the text has more of is written as the glyph, the other as
 *       {@code {$xx}}, decided per glyph: a text converted from ASCII by swapping case has its capitals at $61-$7A
 *       and reads as plain text. {@link #encode(String, Petscii.Charset, byte[])} writes the same
 *       bytes (counted in the original), so nothing changes on the way back; without an original,
 *       the block a typed character gives.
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

  /**
   * The bytes for each glyph, for a text like {@code sample}: where two bytes show the same glyph
   * ($60-$7F and $C0-$DF; $E0-$FE and $A0-$BE), the one {@code sample} has more of; on a tie the
   * form of the rest of that block, else the one a typed character gives.
   */
  private static Map<Integer, Integer> bytesByGlyph(Petscii.Charset charset, byte[] sample) {
    var reverse = new java.util.HashMap<>(BasicTables.bytesByGlyph(charset));
    if (sample == null) {
      return reverse;
    }
    int[] count = new int[256];
    for (byte b : sample) {
      count[b & 0xff]++;
    }
    preferSecond(reverse, charset, count, 0x60, 0xc0, 0x20);
    preferSecond(reverse, charset, count, 0xe0, 0xa0, 0x1f);
    return reverse;
  }

  /**
   * Each glyph of {@code second}… whose other byte is in {@code first}…: the byte {@code count} has
   * more of; on a tie (also neither) the block {@code count} has more bytes of, so a capital
   * typed into an ASCII-converted text gets the form of the file's other capitals.
   */
  private static void preferSecond(Map<Integer, Integer> reverse, Petscii.Charset charset, int[] count, int second,
      int first, int length) {
    int inSecond = 0;
    int inFirst = 0;
    for (int i = 0; i < length; i++) {
      inSecond += count[second + i];
      inFirst += count[first + i];
    }
    for (int i = 0; i < length; i++) {
      int cp = BasicTables.glyph(second + i, charset);
      int a = count[second + i];
      int b = count[first + i];
      if (cp >= 0 && reverse.getOrDefault(cp, -1) == first + i && (a > b || a == b && inSecond > inFirst)) {
        reverse.put(cp, second + i);
      }
    }
  }

  /** {@code petscii} as text in character set {@code charset}. */
  public static String decode(byte[] petscii, Petscii.Charset charset) {
    var reverse = bytesByGlyph(charset, petscii);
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

  /** {@code text} as PETSCII in character set {@code charset}: the reverse of {@link #decode} for a new text. */
  public static byte[] encode(String text, Petscii.Charset charset) throws EncodingException {
    return encode(text, charset, null);
  }

  /**
   * {@code text} as PETSCII in character set {@code charset}, the reverse of {@link #decode} of
   * {@code original} (the bytes the text was decoded from, or null): glyphs two bytes show are
   * written in the form {@code original} mostly uses.
   */
  public static byte[] encode(String text, Petscii.Charset charset, byte[] original) throws EncodingException {
    var reverse = bytesByGlyph(charset, original);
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
