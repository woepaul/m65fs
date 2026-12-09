package io.github.paw.m65fs.tools;

import io.github.paw.m65fs.cbm.BasicLister;
import io.github.paw.m65fs.cbm.BasicTokenizer;
import io.github.paw.m65fs.cbm.Petscii;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * {@code m65.cmd}'s parts that don't need the machine: the line typed for a BASIC 65 command (in
 * the network printer's {@code CMD 4}, so that its output comes as datagrams), the datagrams'
 * payload as output, and what the screen shows besides (errors, and what didn't go through
 * device 4).
 */
final class BasicCmd {
  /**
   * Typed before the command: a file 4 left open by an earlier error closed, then CMD 4
   * ({@code close4:open4,4:cmd4:} in BASIC 65's abbreviations, a shifted letter ending the
   * keyword: clO, oP, cM).
   */
  static final String HEAD = "cl{$cf}4:o{$d0}4,4:c{$cd}4:";
  /**
   * Typed after the command: a NUL on device 4 (the end marker; PRINT# also ends the CMD) and
   * CLOSE (sends what is left): {@code :print#4,chr$(0);:close4} abbreviated (pR, chR, clO).
   * Not reached after an error, nor after RUN (which closes files).
   */
  static final String TAIL = ":p{$d2}4,ch{$d2}(0);:cl{$cf}4";
  /** The keys {@link #HEAD} and {@link #TAIL} type. */
  static final int WRAPPING = keysOf(HEAD).length + keysOf(TAIL).length;
  /** The most characters of a command (BASIC 65's editor takes 160 for the whole line). */
  static final int MAX_COMMAND = BasicTokenizer.MAX_TYPED_LINE - WRAPPING;

  private static final Pattern ERROR = Pattern.compile("^\\?.*ERROR.*");

  private BasicCmd() {}

  private static byte[] keysOf(String text) {
    try {
      byte[] k = BasicTokenizer.keys(List.of(text), BasicLister.Dialect.BASIC_65, Petscii.Charset.UPPER);
      return java.util.Arrays.copyOf(k, k.length - 1);   // without RETURN
    } catch (BasicTokenizer.SyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  /** {@link #HEAD} as the screen shows it once typed, in {@code charset}. */
  static String typedHead(Petscii.Charset charset) {
    var sb = new StringBuilder();
    for (byte b : keysOf(HEAD)) {
      sb.appendCodePoint(Petscii.toUnicode(b & 0xff, charset));
    }
    return sb.toString();
  }

  /**
   * The keys that type {@code command} wrapped (PETSCII, ended by RETURN).
   *
   * @throws IllegalArgumentException if the command is longer than {@link #MAX_COMMAND}
   */
  static byte[] keys(String command, Petscii.Charset charset) throws BasicTokenizer.SyntaxException {
    String c = command.strip();
    byte[] own = BasicTokenizer.keys(List.of(c), BasicLister.Dialect.BASIC_65, charset);
    if (own.length - 1 > MAX_COMMAND) {
      throw new IllegalArgumentException((own.length - 1) + " characters, at most " + MAX_COMMAND
          + " (BASIC 65's editor takes " + BasicTokenizer.MAX_TYPED_LINE + " for the whole line, m65.cmd adds "
          + WRAPPING + ")");
    }
    return BasicTokenizer.keys(List.of(HEAD + c + TAIL), BasicLister.Dialect.BASIC_65, charset);
  }

  /** A command's output from the datagrams' payloads, without CMD's RETURN and the end marker. */
  static final class Output {
    private boolean first = true;
    private boolean ended;

    /** The part of {@code payload} to print. */
    byte[] take(byte[] payload, int from, int length) {
      var out = new ByteArrayOutputStream();
      int end = from + length;
      if (first && length > 0) {
        first = false;
        if (payload[from] == 0x0d) {   // CMD prints a RETURN, as PRINT does
          from++;
        }
      }
      if (end > from && payload[end - 1] == 0) {
        end--;
        ended = true;
      }
      out.write(payload, from, Math.max(0, end - from));
      return out.toByteArray();
    }

    /** Whether the end marker came (the command ran to its end without an error). */
    boolean ended() {
      return ended;
    }
  }

  /** What the screen shows besides the typed line and READY: output, and BASIC's error messages. */
  record Screen(List<String> output, List<String> errors) {}

  /**
   * The rows between the typed line ({@code typed} characters, as {@code columns} wide rows, in
   * {@code charset}) and the last READY; if the typed line scrolled away, all rows above READY.
   */
  static Screen screen(List<String> rows, int columns, int typed, Petscii.Charset charset) {
    int ready = -1;
    for (int r = rows.size() - 1; r >= 0; r--) {
      if (rows.get(r).strip().equalsIgnoreCase("READY.")) {
        ready = r;
        break;
      }
    }
    if (ready < 0) {
      return new Screen(List.of(), List.of());
    }
    int start = 0;
    String head = typedHead(charset);
    for (int r = ready - 1; r >= 0; r--) {
      if (rows.get(r).startsWith(head)) {
        start = r + Math.max(1, (typed + columns - 1) / columns);
        break;
      }
    }
    List<String> lines = new ArrayList<>();
    for (int r = start; r < ready; r++) {
      lines.add(rows.get(r).stripTrailing());
    }
    while (!lines.isEmpty() && lines.getFirst().isEmpty()) {
      lines.removeFirst();
    }
    while (!lines.isEmpty() && lines.getLast().isEmpty()) {
      lines.removeLast();
    }
    List<String> output = new ArrayList<>();
    List<String> errors = new ArrayList<>();
    for (String l : lines) {
      (ERROR.matcher(l.toUpperCase(Locale.ROOT)).matches() ? errors : output).add(l);
    }
    return new Screen(output, errors);
  }
}
