package io.github.paw.m65fs.tools;

import io.github.paw.m65fs.cbm.BasicLister;
import io.github.paw.m65fs.cbm.BasicTokenizer;
import io.github.paw.m65fs.cbm.Petscii;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * {@code m65.cmd}'s parts that don't need the machine: the keys that type a BASIC 65 command, and
 * the lines of what BASIC printed (the network printer's screen capture, {@code NetPrint.CAPTURE})
 * as m65.cmd prints them: without the RETURN that ends the typed line, BASIC's final READY and the
 * empty lines BASIC puts before READY and before an error message; error messages apart.
 */
final class BasicCmd {
  private static final Pattern ERROR = Pattern.compile("^\\?.*ERROR.*");
  private static final byte[] READY = {'R', 'E', 'A', 'D', 'Y', '.'};
  private static final int CRSR_RIGHT = 0x1d;

  /** The VIC-IV register whose bit 3 BASIC 65's editor sets for the lower case set ($0E, $8E). */
  static final int CHARSET_REGISTER = 0xffd3069;
  static final int CHARSET_LOWER = 0x08;

  /** The keywords Tab completes: BASIC 65's that start with a letter ("ECTORY" is DIRECTORY's second half). */
  private static final List<String> KEYWORDS = BasicTokenizer.keywordNames(BasicLister.Dialect.BASIC_65).stream()
      .filter(k -> Character.isLetter(k.charAt(0)) && !k.equals("ECTORY")).toList();

  private BasicCmd() {}

  /** The case set {@code register} ({@link #CHARSET_REGISTER}) says the editor shows. */
  static Petscii.Charset charset(byte register) {
    return (register & CHARSET_LOWER) != 0 ? Petscii.Charset.LOWER : Petscii.Charset.UPPER;
  }

  /**
   * Tab completion: the BASIC 65 keywords that start with the letters before the cursor (any
   * case), outside strings; null inside a string or without letters there.
   */
  static LineEditor.Completion completeKeyword(String line, int cursor) {
    boolean quoted = false;
    for (int i = 0; i < cursor; i++) {
      if (line.charAt(i) == '"') {
        quoted = !quoted;
      }
    }
    int end = cursor;
    if (end > 0 && "$#(".indexOf(line.charAt(end - 1)) >= 0) {   // CHR$, PRINT#, TAB(
      end--;
    }
    int start = end;
    while (start > 0 && line.charAt(start - 1) < 0x80 && Character.isLetter(line.charAt(start - 1))) {
      start--;
    }
    if (quoted || start == end) {
      return null;
    }
    String word = line.substring(start, cursor).toUpperCase(Locale.ROOT);
    return new LineEditor.Completion(start, KEYWORDS.stream().filter(k -> k.startsWith(word)).toList());
  }

  private static final Pattern QUOTED = Pattern.compile("\"([^\"]*)\"");

  /** The strings in quotes in {@code line} (as shown), trailing spaces cut off (DIR pads names). */
  static List<String> quotedStrings(String line) {
    var l = new java.util.ArrayList<String>();
    var m = QUOTED.matcher(line);
    while (m.find()) {
      String s = m.group(1).stripTrailing();
      if (!s.isEmpty()) {
        l.add(s);
      }
    }
    return l;
  }

  /**
   * Tab completion in a string: {@code strings} (those of the previous command's output, as DIR's
   * file names) that start with what is typed after the quote (any case); null outside a string.
   */
  static LineEditor.Completion completeString(String line, int cursor, List<String> strings) {
    int start = -1;
    for (int i = 0; i < cursor; i++) {
      if (line.charAt(i) == '"') {
        start = start < 0 ? i + 1 : -1;
      }
    }
    if (start < 0) {
      return null;
    }
    String word = line.substring(start, cursor);
    return new LineEditor.Completion(start, strings.stream().distinct()
        .filter(s -> s.regionMatches(true, 0, word, 0, word.length())).toList(), "\"");
  }

  /**
   * The keys that type {@code command} (PETSCII, ended by RETURN).
   *
   * @throws BasicTokenizer.SyntaxException if it isn't one line the editor takes (160 characters)
   */
  static byte[] keys(String command, Petscii.Charset charset) throws BasicTokenizer.SyntaxException {
    return BasicTokenizer.keys(List.of(command.strip()), BasicLister.Dialect.BASIC_65, charset);
  }

  /** Where the lines go. */
  interface Sink {
    /** A line of output (PETSCII, without RETURN). */
    void output(byte[] line);

    /** A line with BASIC's error message. */
    void error(byte[] line);

    /** Control codes alone (colours, case, reverse): no line of their own, as on the screen. */
    void control(byte[] codes);
  }

  /** Turns the captured bytes into lines for a {@link Sink}. */
  static final class Lines {
    private final Sink sink;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private boolean first = true;
    private int blanks;                 // empty lines not passed on yet
    private boolean readyHeld;          // a READY. line not passed on yet
    private boolean errors;

    Lines(Sink sink) {
      this.sink = sink;
    }

    /** Takes {@code length} captured bytes from {@code b} at {@code from}. */
    void take(byte[] b, int from, int length) {
      for (int i = from; i < from + length; i++) {
        int c = b[i] & 0xff;
        if (first) {
          first = false;
          if (c == 0x0d) {             // the typed line's end
            continue;
          }
        }
        if (c == 0x0d) {
          end(line.toByteArray());
          line.reset();
        } else {
          line.write(c == CRSR_RIGHT ? ' ' : c);   // (the screen's spacing for commas, TAB, SPC)
        }
      }
    }

    /** Whether the last complete line was READY. (BASIC is probably done). */
    boolean ready() {
      return readyHeld && line.size() == 0;
    }

    /** Whether an error message came. */
    boolean errors() {
      return errors;
    }

    /** Passes on what is left: without the final READY and the empty line before it. */
    void finish() {
      if (line.size() > 0) {
        end(line.toByteArray());
        line.reset();
      }
      if (readyHeld) {
        readyHeld = false;
        blanks = Math.max(0, blanks - 1);
      }
      flushBlanks();
    }

    private void end(byte[] l) {
      if (readyHeld) {                 // not the last line after all
        readyHeld = false;
        flushBlanks();
        sink.output(READY);
      }
      if (l.length == 0) {
        blanks++;
      } else if (controlsOnly(l)) {
        sink.control(l);
      } else if (Arrays.equals(l, READY)) {
        readyHeld = true;
      } else if (ERROR.matcher(new String(l, StandardCharsets.ISO_8859_1).toUpperCase(Locale.ROOT)).matches()) {
        blanks = Math.max(0, blanks - 1);   // BASIC's RETURN before the message
        flushBlanks();
        errors = true;
        sink.error(l);
      } else {
        flushBlanks();
        sink.output(l);
      }
    }

    private static boolean controlsOnly(byte[] l) {
      for (byte b : l) {
        int c = b & 0xff;
        if (c >= 0x20 && c < 0x80 || c >= 0xa0) {
          return false;
        }
      }
      return true;
    }

    private void flushBlanks() {
      for (; blanks > 0; blanks--) {
        sink.output(new byte[0]);
      }
    }
  }
}
