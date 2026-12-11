package io.github.paw.m65fs.tools;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * A small line editor for {@code m65.cmd}'s prompt on a terminal: the terminal in raw mode
 * ({@code stty}) while a line is edited, cooked again in between (so that Ctrl+C reaches a running
 * command as SIGINT). The line is shown through a function (the letters as the MEGA65 will show
 * them, {@code BasicTokenizer.shownAsTyped}), and that is what {@link #readLine} returns. Keys:
 * the cursor keys (↑/↓: history, kept in a file: {@link History}), PgUp/PgDn (the earlier/later
 * command that starts with what is before the cursor), Home/End, Backspace, Delete, Ctrl+A/E/U/K, Tab (completion),
 * Ctrl+C (drops the line), Ctrl+D (on an empty line: the end), RETURN.
 */
final class LineEditor implements AutoCloseable {

  /** Completions of the word that ends at the cursor. */
  interface Completer {
    /**
     * @param line the line as shown
     * @param cursor where the cursor is
     * @return the start of the word to complete and its candidates (whole words), or null
     */
    Completion complete(String line, int cursor);

    /**
     * What a second Tab shows after the whole word {@code word} (help on it), as lines of at most
     * {@code width} columns; null: the candidates instead.
     */
    default List<String> help(String word, int width) {
      return null;
    }
  }

  /**
   * @param start where the word to complete starts
   * @param candidates the whole words it may become
   * @param end what follows a word completed to the only candidate (a string's closing quote)
   */
  record Completion(int start, List<String> candidates, String end) {
    Completion(int start, List<String> candidates) {
      this(start, candidates, "");
    }
  }

  private final InputStream in;
  private final PrintStream out;
  private final String saved;
  private final Thread restore;
  private History commands = History.none();
  private final java.util.ArrayDeque<Integer> typeahead = new java.util.ArrayDeque<>();
  private int cursorRow;     // the cursor's row below the prompt's first row

  private LineEditor(InputStream in, PrintStream out, String saved) {
    this.in = in;
    this.out = out;
    this.saved = saved;
    this.restore = new Thread(() -> {
      try {
        stty(saved);
      } catch (IOException e) {
        // nothing more to do
      }
    });
    Runtime.getRuntime().addShutdownHook(restore);
  }

  /** Keeps the history in {@code history} (↑/↓ start with what it has). */
  LineEditor history(History history) {
    this.commands = history;
    return this;
  }

  /** A line editor on the terminal, or null if {@code stty} doesn't work there. */
  static LineEditor open(InputStream in, PrintStream out) {
    try {
      return new LineEditor(in, out, stty("-g").strip());
    } catch (IOException e) {
      return null;
    }
  }

  private static String stty(String... args) throws IOException {
    var cmd = new ArrayList<String>();
    cmd.add("stty");
    cmd.addAll(List.of(args));
    Process p = new ProcessBuilder(cmd).redirectInput(new File("/dev/tty"))
        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    try {
      String o = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      if (p.waitFor() != 0) {
        throw new IOException("stty " + String.join(" ", args) + " failed");
      }
      return o;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new java.io.InterruptedIOException();
    }
  }

  @Override
  public void close() {
    try {
      stty(saved);
    } catch (IOException e) {
      // nothing more to do
    }
    try {
      Runtime.getRuntime().removeShutdownHook(restore);
    } catch (IllegalStateException e) {
      // shutting down
    }
  }

  /**
   * Reads a line after {@code prompt}, shown through {@code shown} as it is typed.
   *
   * @return the line as shown, or null at the end (Ctrl+D on an empty line)
   */
  String readLine(String prompt, UnaryOperator<String> shown, Completer completer) throws IOException {
    raw();
    try {
      return edit(prompt, shown, completer);
    } finally {
      stty(saved);
    }
  }

  private static void raw() throws IOException {
    stty("-icanon", "-echo", "-isig", "-ixon", "min", "1", "time", "0");
  }

  /**
   * While a command runs: the terminal raw as well, so that Ctrl+C is a key ({@link #interrupted})
   * and not SIGINT; until {@link #commandEnded}.
   */
  void commandStarts() throws IOException {
    raw();
  }

  void commandEnded() throws IOException {
    stty(saved);
  }

  /** What was typed while a command runs: Ctrl+C, and the other bytes (for the program). */
  record Typed(boolean interrupted, byte[] keys) {}

  /**
   * What was typed since the last call, while a command runs: whether Ctrl+C was pressed, and
   * the other bytes, which go to the MEGA65 (a program's INPUT, GET), not to the next line.
   */
  Typed typed() throws IOException {
    boolean c = false;
    var keys = new ByteArrayOutputStream();
    while (typeahead.peek() != null || in.available() > 0) {
      int b = read();
      if (b < 0) {
        break;
      }
      if (b == 3) {
        c = true;
      } else {
        keys.write(b);
      }
    }
    return new Typed(c, keys.toByteArray());
  }

  private int read() throws IOException {
    Integer b = typeahead.poll();
    return b != null ? b : in.read();
  }

  private int available() throws IOException {
    return typeahead.size() + in.available();
  }

  private String edit(String prompt, UnaryOperator<String> shown, Completer completer) throws IOException {
    var line = new StringBuilder();
    int pos = 0;
    List<String> history = commands.lines();
    int hist = history.size();
    String pending = "";            // the line being edited while ↑/↓ show older ones
    boolean listed = false;         // the last key was a Tab that listed nothing new
    cursorRow = 0;
    int width = width();
    draw(prompt, shown.apply(line.toString()), pos, width);
    while (true) {
      int c = readCodePoint();
      boolean tab = false;
      switch (c) {
        case -1, 4 -> {                                   // end of input, Ctrl+D
          if (c == -1 || line.isEmpty()) {
            out.print("\r\n");
            out.flush();
            return null;
          }
          if (pos < line.length()) {
            line.deleteCharAt(pos);
          }
        }
        case '\r', '\n' -> {
          String l = shown.apply(line.toString());
          draw(prompt, l, l.length(), width);
          out.print("\r\n");
          out.flush();
          commands.add(l);
          return l;
        }
        case 3 -> {                                       // Ctrl+C: drop the line
          draw(prompt, shown.apply(line.toString()), line.length(), width);
          out.print("^C\r\n");
          line.setLength(0);
          pos = 0;
          hist = history.size();
          cursorRow = 0;
        }
        case 0x7f, 8 -> {                                 // Backspace
          if (pos > 0) {
            line.deleteCharAt(--pos);
          }
        }
        case 1 -> pos = 0;                                // Ctrl+A
        case 5 -> pos = line.length();                    // Ctrl+E
        case 0x15 -> {                                    // Ctrl+U
          line.delete(0, pos);
          pos = 0;
        }
        case 0x0b -> line.setLength(pos);                 // Ctrl+K
        case '\t' -> {
          tab = true;
          var done = complete(prompt, shown, completer, line, pos, listed, width);
          if (done.listed()) {
            listed = true;
          }
          pos = done.pos();
        }
        case 0x1b -> {
          String seq = escape();
          switch (seq) {
            case "[A", "OA" -> {                          // ↑
              if (hist > 0) {
                if (hist == history.size()) {
                  pending = line.toString();
                }
                line.replace(0, line.length(), history.get(--hist));
                pos = line.length();
              }
            }
            case "[B", "OB" -> {                          // ↓
              if (hist < history.size()) {
                hist++;
                line.replace(0, line.length(), hist == history.size() ? pending : history.get(hist));
                pos = line.length();
              }
            }
            case "[5~", "[6~" -> {                        // PgUp/PgDn: an earlier/later command that
              int step = seq.equals("[5~") ? -1 : 1;      // starts as the line before the cursor does
              String prefix = line.substring(0, pos);     // (bash's history-search-backward/-forward)
              for (int h = hist + step; h >= 0 && h <= history.size(); h += step) {
                String l = h == history.size() ? pending : history.get(h);
                if (l.regionMatches(true, 0, prefix, 0, prefix.length())
                    && (h == history.size() || !l.contentEquals(line))) {   // (not the same again)
                  if (hist == history.size()) {
                    pending = line.toString();
                  }
                  hist = h;
                  line.replace(0, line.length(), l);
                  break;
                }
              }
            }
            case "[C", "OC" -> pos = Math.min(line.length(), pos + 1);
            case "[D", "OD" -> pos = Math.max(0, pos - 1);
            case "[H", "OH", "[1~", "[7~" -> pos = 0;
            case "[F", "OF", "[4~", "[8~" -> pos = line.length();
            case "[3~" -> {
              if (pos < line.length()) {
                line.deleteCharAt(pos);
              }
            }
            default -> {
              // other keys: nothing
            }
          }
        }
        default -> {
          if (c >= 0x20) {
            line.insert(pos, Character.toChars(c));
            pos += Character.charCount(c);
          }
        }
      }
      if (!tab) {
        listed = false;
      }
      draw(prompt, shown.apply(line.toString()), pos, width);
    }
  }

  private record Completed(int pos, boolean listed) {}

  /** Tab: the rest of the only candidate, else their common part, else (again) the list. */
  private Completed complete(String prompt, UnaryOperator<String> shown, Completer completer, StringBuilder line,
      int pos, boolean again, int width) {
    if (completer == null) {
      return new Completed(pos, false);
    }
    String s = shown.apply(line.toString());
    var c = completer.complete(s, pos);
    if (c == null || c.candidates().isEmpty()) {
      return new Completed(pos, false);
    }
    String word = s.substring(c.start(), pos);
    String common = c.candidates().getFirst();
    for (String k : c.candidates()) {
      int i = 0;
      while (i < common.length() && i < k.length() && Character.toUpperCase(common.charAt(i))
          == Character.toUpperCase(k.charAt(i))) {
        i++;
      }
      common = common.substring(0, i);
    }
    String add = common.length() > word.length() ? common.substring(word.length()) : "";
    if (c.candidates().size() == 1 && !c.end().isEmpty() && !s.startsWith(c.end(), pos)) {
      add += c.end();                                // the only one: its end too
    }
    if (!add.isEmpty()) {
      line.insert(pos, add);
      return new Completed(pos + add.length(), false);
    }
    boolean whole = c.candidates().stream().anyMatch(k -> k.equalsIgnoreCase(word));
    List<String> help = again && whole ? completer.help(word, width) : null;
    if (help != null) {                              // a second Tab after a whole keyword: its help
      draw(prompt, s, s.length(), width);
      out.print("\r\n");
      for (String l : help) {
        out.print(l);
        out.print("\r\n");
      }
      cursorRow = 0;
      return new Completed(pos, false);
    }
    if (c.candidates().size() > 1 && again) {        // a second Tab: the candidates
      draw(prompt, s, s.length(), width);
      out.print("\r\n");
      int w = c.candidates().stream().mapToInt(String::length).max().orElse(1) + 2;
      int perRow = Math.max(1, width / w);
      for (int i = 0; i < c.candidates().size(); i++) {
        String k = c.candidates().get(i);
        out.print(k);
        out.print(i % perRow == perRow - 1 || i == c.candidates().size() - 1 ? "\r\n" : " ".repeat(w - k.length()));
      }
      cursorRow = 0;
      return new Completed(pos, false);
    }
    return new Completed(pos, true);
  }

  /** Redraws prompt and line from the prompt's first row, the cursor at {@code pos}. */
  private void draw(String prompt, String line, int pos, int width) {
    var sb = new StringBuilder();
    if (cursorRow > 0) {
      sb.append("\u001b[").append(cursorRow).append('A');
    }
    sb.append('\r').append("\u001b[J").append(prompt).append(line);
    int total = prompt.length() + line.codePointCount(0, line.length());
    int endRow = total / width;
    if (total > 0 && total % width == 0) {
      sb.append(" \r");            // past the last column: onto the next row
    }
    int at = prompt.length() + line.codePointCount(0, Math.min(pos, line.length()));
    int row = at / width;
    int col = at % width;
    if (endRow > row) {
      sb.append("\u001b[").append(endRow - row).append('A');
    }
    sb.append('\r');
    if (col > 0) {
      sb.append("\u001b[").append(col).append('C');
    }
    cursorRow = row;
    out.print(sb);
    out.flush();
  }

  private int width() {
    try {
      String[] s = stty("size").strip().split("\\s+");
      int w = Integer.parseInt(s[1]);
      return w > 0 ? w : 80;
    } catch (IOException | RuntimeException e) {
      return 80;
    }
  }

  /** The rest of an escape sequence: "[A", "[3~", "OH", ... ("" for a lone Esc). */
  private String escape() throws IOException {
    if (!waitForInput()) {
      return "";
    }
    int b = read();
    if (b == 'O') {
      return "O" + (char) read();
    }
    if (b != '[') {
      return "";
    }
    var sb = new StringBuilder("[");
    while (true) {
      int x = read();
      if (x < 0) {
        return sb.toString();
      }
      sb.append((char) x);
      if (x >= 0x40 && x <= 0x7e) {
        return sb.toString();
      }
    }
  }

  private boolean waitForInput() throws IOException {
    for (int i = 0; i < 5; i++) {
      if (available() > 0) {
        return true;
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return available() > 0;
  }

  /** The next character (UTF-8), -1 at the end. */
  private int readCodePoint() throws IOException {
    int b = read();
    if (b < 0x80) {
      return b;
    }
    int n = b >= 0xf0 ? 3 : b >= 0xe0 ? 2 : b >= 0xc0 ? 1 : 0;
    var buf = new ByteArrayOutputStream();
    buf.write(b);
    for (int i = 0; i < n; i++) {
      int x = read();
      if (x < 0) {
        break;
      }
      buf.write(x);
    }
    String s = buf.toString(StandardCharsets.UTF_8);
    return s.isEmpty() ? '?' : s.codePointAt(0);
  }
}
