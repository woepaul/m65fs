package io.github.paw.m65fs.cbm;

import io.github.paw.m65fs.cbm.BasicLister.Dialect;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Turns BASIC program text into a program file, the reverse of {@link BasicLister}: what
 * {@code m65.cat -b} lists can be tokenized again. One line per program line, a line number
 * first. The rules are the Commodore editor's ("crunch"):
 *
 * <ul>
 *   <li>Keywords are tokenized wherever they appear outside strings, {@code REM} and
 *       {@code DATA}, without spaces around them (so {@code TOTAL} is {@code TO} + {@code TAL}, as
 *       on the machine); the longest keyword that matches wins ({@code LOG10} before
 *       {@code LOG}, {@code FOREGROUND} before {@code FOR}), as the machines and petcat do. In
 *       BASIC 65 {@code DIRECTORY} becomes {@code DIR} + {@code ECTORY}, as the machine stores it.
 *   <li>Strings, the rest of a line after {@code REM} and {@code DATA} up to the next {@code :}
 *       are stored as written, in the chosen character set; control codes as
 *       {@code {clr}}, {@code {rvon}} ... (VICE's {@code petcat} names) or {@code {$xx}}.
 *   <li>Letters outside strings are folded to the character set's case (capitals in the upper
 *       case/graphics set), so {@code print} works in either; in strings, a letter the set has no
 *       glyph for (small letters in the upper case set) is taken in the other case, as petcat does.
 *   <li>Spaces after the line number are dropped, as the editor does; the others are kept.
 * </ul>
 */
public final class BasicTokenizer {

  /** The program text can't be tokenized; the message names the line. */
  public static final class SyntaxException extends Exception {
    SyntaxException(int lineIndex, String message) {
      super("line " + (lineIndex + 1) + ": " + message);
    }
  }

  private static final int TOKEN_REM = 0x8f;
  private static final int TOKEN_DATA = 0x83;
  private static final int PI = 0xff;

  private BasicTokenizer() {}

  /** The program in {@code text} as a program file at the dialect's usual load address. */
  public static byte[] tokenize(String text, Dialect dialect, Petscii.Charset charset) throws SyntaxException {
    return tokenize(text.lines().toList(), dialect, charset, dialect.loadAddress());
  }

  /**
   * The program in {@code lines} (blank lines are skipped) as a program file: load address,
   * the linked lines, the end marker.
   */
  public static byte[] tokenize(List<String> lines, Dialect dialect, Petscii.Charset charset, int loadAddress)
      throws SyntaxException {
    var keywords = BasicTables.keywords(dialect);
    var controls = BasicTables.controlCodes(dialect);
    var reverse = BasicTables.bytesByGlyph(charset);
    var out = new ByteArrayOutputStream();
    out.write(loadAddress & 0xff);
    out.write(loadAddress >> 8 & 0xff);
    int previous = -1;
    for (int n = 0; n < lines.size(); n++) {
      String line = lines.get(n).strip();
      if (line.isEmpty()) {
        continue;
      }
      int i = 0;
      while (i < line.length() && Character.isDigit(line.charAt(i))) {
        i++;
      }
      if (i == 0 || i > 5) {
        throw new SyntaxException(n, "a line starts with its number (0-63999): " + line);
      }
      int number = Integer.parseInt(line.substring(0, i));
      if (number > 63999) {
        throw new SyntaxException(n, "line number above 63999: " + number);
      }
      if (number <= previous) {
        throw new SyntaxException(n, "line numbers must increase: " + number + " after " + previous);
      }
      previous = number;
      while (i < line.length() && line.charAt(i) == ' ') {
        i++;
      }
      byte[] body = crunch(line.substring(i), n, keywords, controls, reverse, charset, true);
      int here = loadAddress + out.size() - 2;
      int next = here + 4 + body.length + 1;
      if (next > 0xffff) {
        throw new SyntaxException(n, "the program doesn't fit into 64 KB");
      }
      out.write(next & 0xff);
      out.write(next >> 8);
      out.write(number & 0xff);
      out.write(number >> 8);
      out.writeBytes(body);
      out.write(0);
    }
    out.write(0);
    out.write(0);
    return out.toByteArray();
  }

  /** The most characters BASIC 65's editor takes for one line. */
  public static final int MAX_TYPED_LINE = 160;

  /** The most characters the editor of {@code dialect}'s mode takes for one line (C64: 80, two rows). */
  public static int maxTypedLine(Dialect dialect) {
    return dialect == Dialect.BASIC_2 ? 80 : MAX_TYPED_LINE;
  }

  /**
   * The keys that type {@code lines} on the machine (PETSCII, each line ended by RETURN; blank
   * lines are skipped): the characters as {@link #tokenize} reads them ({@code {clr}} for control
   * codes; letters outside strings in the set's case), but without tokens, which the editor makes.
   */
  public static byte[] keys(List<String> lines, Dialect dialect, Petscii.Charset charset) throws SyntaxException {
    var keywords = BasicTables.keywords(dialect);
    var controls = BasicTables.controlCodes(dialect);
    var reverse = BasicTables.bytesByGlyph(charset);
    var out = new ByteArrayOutputStream();
    for (int n = 0; n < lines.size(); n++) {
      String line = lines.get(n).strip();
      if (line.isEmpty()) {
        continue;
      }
      byte[] keys = crunch(line, n, keywords, controls, reverse, charset, false);
      int max = maxTypedLine(dialect);
      if (keys.length > max) {
        throw new SyntaxException(n, "longer than the editor takes (" + max + " characters): " + line);
      }
      out.writeBytes(keys);
      out.write(0x0d);
    }
    return out.toByteArray();
  }

  /** The keywords of {@code dialect} as typed (upper case: PRINT, CHR$, ...), each once, sorted. */
  public static List<String> keywordNames(Dialect dialect) {
    return BasicTables.keywords(dialect).stream().map(BasicTables.Keyword::name).distinct().sorted().toList();
  }

  /**
   * {@code line} as the editor shows it once {@link #keys} typed it in {@code charset}: ASCII
   * letters outside strings and REM in the set's case, inside them as written, except that the
   * upper case set has no lower case letters (they show in upper case there, as {@link #keys} types
   * them); everything else unchanged, also an unfinished {@code {...}}. As long as {@code line}.
   */
  public static String shownAsTyped(String line, Dialect dialect, Petscii.Charset charset) {
    var keywords = BasicTables.keywords(dialect);
    var sb = new StringBuilder(line.length());
    boolean quoted = false;
    boolean remark = false;
    int plain = 0;
    for (int i = 0; i < line.length(); i++) {
      char c = line.charAt(i);
      if (c == '{') {
        int close = line.indexOf('}', i);
        int end = close < 0 ? line.length() : close + 1;
        sb.append(line, i, end);
        i = end - 1;
        continue;
      }
      if (c == '"') {
        quoted = !quoted;
        sb.append(c);
        continue;
      }
      boolean keyword = plain > 0;
      if (plain > 0) {
        plain--;
      } else if (!quoted && !remark) {
        var k = match(line, i, keywords);
        if (k != null) {
          remark = k.token().length == 1 && (k.token()[0] & 0xff) == TOKEN_REM;
          plain = k.name().length() - 1;
          keyword = true;
        }
      }
      if (c < 0x80 && Character.isLetter(c)) {
        if (charset == Petscii.Charset.UPPER) {
          c = Character.toUpperCase(c);
        } else if (!quoted && (!remark || keyword)) {
          c = Character.toLowerCase(c);
        }
      }
      sb.append(c);
    }
    return sb.toString();
  }

  private static byte[] crunch(String text, int n, List<BasicTables.Keyword> keywords, Map<String, Integer> controls,
      Map<Integer, Integer> reverse, Petscii.Charset charset, boolean tokens) throws SyntaxException {
    var out = new ByteArrayOutputStream();
    boolean quoted = false;
    boolean remark = false;
    boolean data = false;
    int i = 0;
    int plain = 0;  // keys: the rest of a keyword, typed as its letters
    while (i < text.length()) {
      char c = text.charAt(i);
      if (c == '{') {                                     // {clr}, {$93}
        int close = text.indexOf('}', i);
        if (close < 0) {
          throw new SyntaxException(n, "'{' without '}'");
        }
        out.write(control(text.substring(i + 1, close), n, controls));
        i = close + 1;
        continue;
      }
      if (c == '"') {
        quoted = !quoted;
        out.write('"');
        i++;
        continue;
      }
      boolean literal = quoted || remark || data;
      boolean keyword = plain > 0;                        // a keyword's letters: never REM's text
      if (plain > 0) {
        plain--;
      } else if (!literal) {
        if (c == 'π' && tokens) {
          out.write(PI);
          i++;
          continue;
        }
        var k = match(text, i, keywords);
        if (k != null) {
          int t = k.token()[0] & 0xff;
          remark = k.token().length == 1 && t == TOKEN_REM;
          data = k.token().length == 1 && t == TOKEN_DATA;
          if (tokens) {
            out.writeBytes(k.token());
            i += k.name().length();
            continue;
          }
          plain = k.name().length() - 1;  // this character, then the rest of the keyword
          keyword = true;
        }
      } else if (data && !quoted && c == ':') {
        data = false;
      }
      int cp = text.codePointAt(i);
      if (!quoted && (!remark || keyword) && Character.isLetter(cp) && cp < 0x80) {
        cp = charset == Petscii.Charset.LOWER ? Character.toLowerCase(cp) : Character.toUpperCase(cp);
      }
      Integer b = reverse.get(cp);
      if (b == null && cp < 0x80 && Character.isLetter(cp)) {      // no glyph in this set: the other case
        b = reverse.get(Character.isUpperCase(cp) ? Character.toLowerCase(cp) : Character.toUpperCase(cp));
      }
      if (b == null) {
        throw new SyntaxException(n, "'" + new String(Character.toChars(cp)) + "' has no PETSCII equivalent in the "
            + (charset == Petscii.Charset.LOWER ? "lower" : "upper") + " case set");
      }
      out.write(b);
      i += Character.charCount(cp);
    }
    return out.toByteArray();
  }

  /** The longest keyword that {@code text} has at {@code at} (ignoring case; on a tie the first in table order). */
  private static BasicTables.Keyword match(String text, int at, List<BasicTables.Keyword> keywords) {
    BasicTables.Keyword best = null;
    for (var k : keywords) {
      if ((best == null || k.name().length() > best.name().length())
          && text.regionMatches(true, at, k.name(), 0, k.name().length())) {
        best = k;
      }
    }
    return best;
  }

  private static int control(String name, int n, Map<String, Integer> controls) throws SyntaxException {
    if (name.startsWith("$") && name.length() == 3) {
      try {
        return Integer.parseInt(name.substring(1), 16);
      } catch (NumberFormatException e) {
        // fall through to the error
      }
    }
    Integer b = controls.get(name.toLowerCase(Locale.ROOT));
    if (b == null) {
      throw new SyntaxException(n, "unknown control code {" + name + "}");
    }
    return b;
  }
}
