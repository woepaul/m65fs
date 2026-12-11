package io.github.paw.m65fs.tools;

import io.github.paw.m65fs.cbm.BasicLister;
import io.github.paw.m65fs.cbm.BasicTokenizer;
import io.github.paw.m65fs.cbm.Petscii;
import io.github.paw.m65fs.launch.MachineMode;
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
  /** C64 mode: the VIC-II's memory pointers, bit 1 set for the lower case set (as on a C64). */
  static final int C64_CHARSET_REGISTER = 0xffd3018;
  static final int C64_CHARSET_LOWER = 0x02;

  /** The keywords Tab completes: BASIC 65's that start with a letter ("ECTORY" is DIRECTORY's second half). */
  private static final List<String> KEYWORDS = BasicTokenizer.keywordNames(BasicLister.Dialect.BASIC_65).stream()
      .filter(k -> Character.isLetter(k.charAt(0)) && !k.equals("ECTORY")).toList();

  private BasicCmd() {}

  /** The BASIC that waits at READY in {@code mode}. */
  static BasicLister.Dialect dialect(MachineMode mode) {
    return mode == MachineMode.C64 ? BasicLister.Dialect.BASIC_2 : BasicLister.Dialect.BASIC_65;
  }

  /** The register that tells {@code mode}'s case set ({@link #charset(MachineMode, byte)}). */
  static int charsetRegister(MachineMode mode) {
    return mode == MachineMode.C64 ? C64_CHARSET_REGISTER : CHARSET_REGISTER;
  }

  /** The case set {@code register} ({@link #CHARSET_REGISTER}) says BASIC 65's editor shows. */
  static Petscii.Charset charset(byte register) {
    return charset(MachineMode.MEGA65, register);
  }

  /** The case set {@code register} ({@link #charsetRegister}) says the editor of {@code mode} shows. */
  static Petscii.Charset charset(MachineMode mode, byte register) {
    int lower = mode == MachineMode.C64 ? C64_CHARSET_LOWER : CHARSET_LOWER;
    return (register & lower) != 0 ? Petscii.Charset.LOWER : Petscii.Charset.UPPER;
  }

  /**
   * Tab completion (BASIC 65; C64 mode has none): the keywords that start with the letters before
   * the cursor (any case), outside strings; null inside a string or without letters there.
   */
  static LineEditor.Completion completeKeyword(String line, int cursor) {
    return completeKeyword(line, cursor, List.of());
  }

  /**
   * As {@link #completeKeyword(String, int)}, but after the first word of a statement only the
   * words its forms in {@code formats} (the help's Format lines, {@link BasicHelp#formats}) allow
   * there: {@code SET D} gives DEF and DISK, {@code SET DISK 8 T} TO. Where a form expects a value,
   * or none fits the words typed, all keywords.
   */
  static LineEditor.Completion completeKeyword(String line, int cursor, List<String> formats) {
    return completeKeyword(line, cursor, formats, List.of());
  }

  /**
   * As {@link #completeKeyword(String, int, List)}, with {@code words} (the help's entries,
   * {@link BasicHelp#words}) completed too: keywords the tokenizer tables don't have as one word
   * (SETBIT is SET and BIT; CLRBIT, GETKEY, ...) and the reserved variables (TI$, DS$, ...).
   */
  static LineEditor.Completion completeKeyword(String line, int cursor, List<String> formats, List<String> words) {
    List<String> keywords = KEYWORDS;
    if (!words.isEmpty()) {
      var all = new java.util.TreeSet<String>(KEYWORDS);
      for (String w : words) {
        if (!all.contains(w + "(")) {             // (TAB is TAB( here)
          all.add(w);
        }
      }
      keywords = List.copyOf(all);
    }
    return completeKeyword(line, cursor, formats, keywords, true);
  }

  private static LineEditor.Completion completeKeyword(String line, int cursor, List<String> formats,
      List<String> keywords, boolean x) {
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
    while (start > 0 && line.charAt(start - 1) < 0x80 && Character.isLetterOrDigit(line.charAt(start - 1))) {
      start--;
    }
    while (start < end && Character.isDigit(line.charAt(start))) {   // a word starts with a letter (LOG2;
      start++;                                     // 10PRINT: PRINT)
    }
    if (quoted) {
      return null;
    }
    if (start == end) {                            // no letters: only the words a form wants here
      List<String> fixed = start == cursor ? onlyFixed(statementWords(line.substring(0, start)), formats) : null;
      return fixed == null ? null : new LineEditor.Completion(start, fixed);
    }
    String word = line.substring(start, cursor).toUpperCase(Locale.ROOT);
    List<String> before = statementWords(line.substring(0, start));
    if (!before.isEmpty() && !formats.isEmpty()) {
      var fixed = new java.util.LinkedHashSet<String>();
      boolean value = false;
      boolean matched = false;
      for (String f : formats) {
        Next next = next(formSlots(f), before);
        if (next != null) {
          matched = true;
          if (next.words() == null) {
            value = true;
          } else {
            fixed.addAll(next.words());
          }
        }
      }
      if (matched) {
        var words = new java.util.ArrayList<String>(fixed.stream().filter(k -> k.startsWith(word)).toList());
        if (value || words.isEmpty()) {           // a value goes here (or nothing of the forms fits)
          keywords.stream().filter(k -> k.startsWith(word) && !fixed.contains(k)).forEach(words::add);
        }
        return new LineEditor.Completion(start, words);
      }
    }
    return new LineEditor.Completion(start, keywords.stream().filter(k -> k.startsWith(word)).toList());
  }

  /** The words the forms allow after {@code before}, if they allow only words there (no value); else null. */
  private static List<String> onlyFixed(List<String> before, List<String> formats) {
    if (before.isEmpty()) {
      return null;
    }
    var fixed = new java.util.LinkedHashSet<String>();
    for (String f : formats) {
      Next next = next(formSlots(f), before);
      if (next != null) {
        if (next.words() == null) {
          return null;
        }
        fixed.addAll(next.words());
      }
    }
    return fixed.isEmpty() ? null : List.copyOf(fixed);
  }

  /** The words of the statement before the word being completed: after the last ':', THEN or ELSE. */
  static List<String> statementWords(String before) {
    var words = new java.util.ArrayList<String>();
    boolean quoted = false;
    var w = new StringBuilder();
    for (int i = 0; i <= before.length(); i++) {
      char c = i < before.length() ? before.charAt(i) : ' ';
      if (c == '"') {
        quoted = !quoted;
      }
      if (!quoted && (c == ' ' || c == ':')) {
        if (!w.isEmpty()) {
          String u = w.toString().toUpperCase(Locale.ROOT);
          if (u.equals("THEN") || u.equals("ELSE")) {
            words.clear();
          } else {
            words.add(u);
          }
          w.setLength(0);
        }
        if (c == ':') {
          words.clear();
        }
      } else {
        w.append(c);
      }
    }
    return words;
  }

  /**
   * One place in a form: the words that may stand there ({@code SET}, {@code <ON | OFF>}), a value
   * ({@code unit}: any one word typed), or the unknown rest of a form ({@code words} and
   * {@code value} both unset), past the first token this reading doesn't follow ({@code [,U unit]},
   * {@code name(limits)}).
   */
  record Slot(List<String> words, boolean value) {
    static final Slot REST = new Slot(null, false);
  }

  /** The places of a Format line, as far as they are plain words and {@code <A | B>}. */
  static List<Slot> formSlots(String format) {
    var slots = new java.util.ArrayList<Slot>();
    String[] t = format.trim().split("\\s+");
    for (int i = 0; i < t.length; i++) {
      String tok = t[i];
      if (tok.startsWith("<")) {
        var alts = new java.util.ArrayList<String>();
        String a = tok.substring(1);
        while (true) {
          boolean end = a.endsWith(">");
          if (end) {
            a = a.substring(0, a.length() - 1);
          }
          if (!a.isEmpty() && !a.equals("|")) {
            if (!FIXED.matcher(a).matches()) {
              slots.add(Slot.REST);
              return slots;
            }
            alts.add(a);
          }
          if (end) {
            break;
          }
          if (++i >= t.length) {
            slots.add(Slot.REST);
            return slots;
          }
          a = t[i];
        }
        slots.add(new Slot(alts, false));
      } else if (FIXED.matcher(tok).matches()) {
        slots.add(new Slot(List.of(tok), false));
      } else if (tok.matches("[a-z]+")) {
        slots.add(new Slot(null, true));
      } else {
        slots.add(Slot.REST);
        return slots;
      }
    }
    return slots;
  }

  /** A word of a form that is typed as it is: capitals, at least two (U, D: a unit's, a drive's letter). */
  private static final Pattern FIXED = Pattern.compile("[A-Z][A-Z0-9]+\\$?");

  /** What a form allows after the words typed: {@code words}, or (null) a value or anything. */
  record Next(List<String> words) {}

  /** Null if the form doesn't start with a word or doesn't fit {@code typed}. */
  static Next next(List<Slot> slots, List<String> typed) {
    if (slots.isEmpty() || slots.getFirst().words() == null) {
      return null;
    }
    int j = 0;
    for (String w : typed) {
      if (j >= slots.size()) {
        return null;                              // the form ends before what was typed
      }
      Slot s = slots.get(j);
      if (s == Slot.REST) {
        return new Next(null);
      }
      if (s.words() != null && !s.words().contains(w)) {
        return null;
      }
      j++;
    }
    if (j >= slots.size()) {
      return null;
    }
    Slot s = slots.get(j);
    return new Next(s.words());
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

  /** {@link #keys(String, Petscii.Charset, BasicLister.Dialect)} for BASIC 65. */
  static byte[] keys(String command, Petscii.Charset charset) throws BasicTokenizer.SyntaxException {
    return keys(command, charset, BasicLister.Dialect.BASIC_65);
  }

  /**
   * The keys that type {@code command} in {@code dialect} (PETSCII, ended by RETURN).
   *
   * @throws BasicTokenizer.SyntaxException if it isn't one line the editor takes (BASIC 65: 160
   *     characters, C64: 80)
   */
  static byte[] keys(String command, Petscii.Charset charset, BasicLister.Dialect dialect)
      throws BasicTokenizer.SyntaxException {
    return BasicTokenizer.keys(List.of(command.strip()), dialect, charset);
  }

  /** Where the lines go. */
  interface Sink {
    /** A line of output (PETSCII, without RETURN). */
    void output(byte[] line);

    /** A line with BASIC's error message. */
    void error(byte[] line);

    /** Control codes alone (colours, case, reverse): no line of their own, as on the screen. */
    void control(byte[] codes);

    /**
     * The start of a line that has no RETURN yet ({@link Lines#flushPartial}: a question such as
     * INPUT's): shown as it is, its rest follows through {@link #output} or the next call.
     */
    default void partial(byte[] start) {
    }
  }

  /**
   * Whether the command ends with {@code : REM NOWAIT} (any case and spacing, not in quotes):
   * m65.cmd types it and returns once its keys are in BASIC's buffer, without waiting for READY
   * (a program that starts and runs on). Not for a program line: that is stored, never waited for.
   */
  static boolean noWait(String command) {
    String s = command.strip();
    if (s.isEmpty() || Character.isDigit(s.charAt(0))) {
      return false;
    }
    s = s.replaceAll("\"[^\"]*(\"|$)", "\"\"");      // (strings: what they hold doesn't count)
    return NO_WAIT.matcher(s).matches();
  }

  private static final Pattern NO_WAIT = Pattern.compile("(?i).*:\\s*REM\\s*NOWAIT\\s*");

  /** Turns the captured bytes into lines for a {@link Sink}. */
  static final class Lines {
    private final Sink sink;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private boolean first = true;
    private int blanks;                 // empty lines not passed on yet
    private boolean readyHeld;          // a READY. line not passed on yet
    private boolean errors;
    private int shown;                  // bytes of the unfinished line passed on by flushPartial

    Lines(Sink sink) {
      this.sink = sink;
    }

    /** Takes {@code length} captured bytes from {@code b} at {@code from}. */
    void take(byte[] b, int from, int length) {
      for (int i = from; i < from + length; i++) {
        int c = b[i] & 0xff;
        if (c == 0x0a) {               // C64 mode: BASIC's line feed after RETURN (line ends are RETURNs)
          continue;
        }
        if (first) {
          first = false;
          if (c == 0x0d) {             // the typed line's end
            continue;
          }
        }
        if (c == 0x0d) {
          end(line.toByteArray());
          line.reset();
          shown = 0;
        } else {
          line.write(c == CRSR_RIGHT ? ' ' : c);   // (the screen's spacing for commas, TAB, SPC)
        }
      }
    }

    /**
     * Passes on what has come of the unfinished line so far: a question without RETURN (INPUT's
     * "NAME? ", "ARE YOU SURE?") shows before BASIC reads the answer. Called after each datagram.
     */
    void flushPartial() {
      if (line.size() <= shown) {
        return;
      }
      if (readyHeld) {                 // not the last line after all
        readyHeld = false;
        flushBlanks();
        sink.output(READY);
      }
      flushBlanks();
      byte[] l = line.toByteArray();
      sink.partial(Arrays.copyOfRange(l, shown, l.length));
      shown = l.length;
    }

    /** Whether the start of a line without RETURN is out (a question waits for its answer). */
    boolean partialShown() {
      return shown > 0;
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
        shown = 0;
      }
      if (readyHeld) {
        readyHeld = false;
        blanks = Math.max(0, blanks - 1);
      }
      flushBlanks();
    }

    private void end(byte[] l) {
      if (shown > 0) {                 // its start is out already: the rest (an answer typed, ...)
        sink.output(Arrays.copyOfRange(l, shown, l.length));
        return;
      }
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
      } else if (ERROR.matcher(printable(l).toUpperCase(Locale.ROOT)).matches()) {   // (also in colour)
        blanks = Math.max(0, blanks - 1);   // BASIC's RETURN before the message
        flushBlanks();
        errors = true;
        sink.error(l);
      } else {
        flushBlanks();
        sink.output(l);
      }
    }

    /** The line without its control codes (colours, reverse, case). */
    private static String printable(byte[] l) {
      var sb = new StringBuilder();
      for (byte b : l) {
        int c = b & 0xff;
        if (c >= 0x20 && c < 0x80 || c >= 0xa0) {
          sb.append((char) c);
        }
      }
      return sb.toString();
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
