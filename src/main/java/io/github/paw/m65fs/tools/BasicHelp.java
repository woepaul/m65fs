package io.github.paw.m65fs.tools;

import io.github.paw.m65fs.cbm.Petscii;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * m65.cmd's BASIC 65 keyword help: the MEGA65 User's Guide's BASIC Command Reference as plain
 * text ({@code tools/build-help.py} makes it). It is licensed like the guide (GFDL) and isn't in
 * m65's image: a file of its own in the release archives, which {@code m65 install} puts into the
 * user's data directory.
 */
final class BasicHelp {
  static final String FILE = "basic65-help.txt.gz";

  private final Map<String, List<String>> entries;

  private BasicHelp(Map<String, List<String>> entries) {
    this.entries = entries;
  }

  /** The help in the file format {@code tools/build-help.py} writes (gzipped). */
  static BasicHelp parse(byte[] gzipped) throws IOException {
    String text;
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gzipped))) {
      text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    var map = new LinkedHashMap<String, List<String>>();
    List<String> cur = null;
    for (String line : text.split("\n", -1)) {
      if (line.startsWith("#") && cur == null) {
        continue;
      }
      if (line.startsWith("@")) {
        cur = new ArrayList<>();
        map.put(line.substring(1), cur);
      } else if (cur != null && !line.isEmpty()) {
        cur.add(line);
      }
    }
    return new BasicHelp(map);
  }

  /**
   * Where {@code m65 install} puts the help: the user's data directory ({@code
   * ~/.local/share/m65fs}, macOS {@code ~/Library/Application Support/m65fs}, Windows {@code
   * %LOCALAPPDATA%\m65fs}).
   */
  static Path dataFile(Map<String, String> env, boolean windows, boolean mac, Path home) {
    Path dir;
    String xdg = env.get("XDG_DATA_HOME");
    String local = env.get("LOCALAPPDATA");
    if (windows) {
      dir = local != null && !local.isBlank() ? Path.of(local) : home.resolve("AppData/Local");
    } else if (xdg != null && !xdg.isBlank()) {
      dir = Path.of(xdg);
    } else if (mac) {
      dir = home.resolve("Library/Application Support");
    } else {
      dir = home.resolve(".local/share");
    }
    return dir.resolve("m65fs").resolve(FILE);
  }

  /**
   * The installed help: in the data directory ({@link #dataFile}), else next to the running
   * binary (an unpacked release archive).
   */
  static BasicHelp load() throws IOException {
    String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    var places = new ArrayList<Path>();
    places.add(dataFile(System.getenv(), os.startsWith("windows"), os.contains("mac"),
        Path.of(System.getProperty("user.home"))));
    ProcessHandle.current().info().command().ifPresent(c -> {
      Path parent = Path.of(c).toAbsolutePath().getParent();
      if (parent != null) {
        places.add(parent.resolve(FILE));
      }
    });
    for (Path p : places) {
      if (Files.isRegularFile(p)) {
        return parse(Files.readAllBytes(p));
      }
    }
    throw new IOException("it isn't installed (" + places.getFirst() + "): \"m65 install\" from a release "
        + "archive puts it there, from the sources tools/install.sh");
  }

  /** The entries named by one word (SETBIT, RPT$, TI$; not DEF FN or GET#): what Tab completes too. */
  List<String> words() {
    return entries.keySet().stream().filter(k -> k.matches("[A-Z][A-Z0-9]*\\$?")).sorted().toList();
  }

  /** All entries' Format lines ("SET DISK old TO new"), as the guide writes them. */
  List<String> formats() {
    var out = new ArrayList<String>();
    for (List<String> lines : entries.values()) {
      boolean format = false;
      for (String line : lines) {
        if (line.startsWith(":")) {
          format = line.equals(":Format");
        } else if (format && line.startsWith(" ")) {
          out.add(line.substring(1));
        }
      }
    }
    return out;
  }

  /** The entry {@code word} names (PRINT, CHR$, TAB( for TAB, DEF for DEF FN), or null. */
  String name(String word) {
    String w = word.toUpperCase(Locale.ROOT);
    if (w.endsWith("(")) {
      w = w.substring(0, w.length() - 1);
    }
    if (entries.containsKey(w)) {
      return w;
    }
    for (String k : entries.keySet()) {
      if (k.startsWith(w + " ")) {
        return k;
      }
    }
    return null;
  }

  /**
   * The help for {@code word} as lines of at most {@code width} columns (code and tables as they
   * are), labels in bold with {@code bold}; null if there is none.
   */
  List<String> show(String word, int width, boolean bold) {
    String name = name(word);
    if (name == null) {
      return null;
    }
    String on = bold ? "\u001b[1m" : "";
    String off = bold ? "\u001b[0m" : "";
    var out = new ArrayList<String>();
    out.add(on + name + off);
    for (String line : entries.get(name)) {
      if (line.startsWith(":")) {
        out.add("  " + on + line.substring(1) + ":" + off);
      } else if (line.startsWith(">")) {
        out.add("  " + line.substring(1));
      } else if (line.startsWith("-")) {
        wrap(out, "• " + line.substring(1), "    ", "      ", width);
      } else {
        wrap(out, line.substring(1), "    ", "    ", width);
      }
    }
    var also = entries.keySet().stream().filter(k -> !k.equals(name) && k.startsWith(name)).toList();
    if (!also.isEmpty()) {
      out.add("  " + on + "See also:" + off + " " + String.join(", ", also));
    }
    out.replaceAll(l -> screenGlyphs(l, bold));
    return out;
  }

  /**
   * The guide's code font (mega80) shows screen characters at U+0100-U+01DF: U+0100-U+013F the
   * graphics PETSCII $60-$7F and $A0-$BF, U+0140-U+019F ASCII $20-$7F in reverse, U+01A0-U+01DF
   * those graphics in reverse. As Unicode, reverse ones in ANSI reverse video with {@code ansi}.
   */
  static String screenGlyphs(String line, boolean ansi) {
    var sb = new StringBuilder(line.length());
    boolean reversed = false;
    for (int i = 0; i < line.length(); ) {
      int cp = line.codePointAt(i);
      i += Character.charCount(cp);
      boolean rev = cp >= 0x140 && cp < 0x1e0;
      int c = cp;
      if (cp >= 0x140 && cp < 0x1a0) {
        c = cp - 0x120;
      } else if (cp >= 0x100 && cp < 0x1e0) {
        int k = (cp - 0x100) % 0xa0;               // (U+01A0-: as U+0100-)
        c = Petscii.toUnicode(k < 0x20 ? 0x60 + k : 0xa0 + k - 0x20, Petscii.Charset.UPPER);
      }
      if (ansi && rev != reversed) {
        sb.append(rev ? "\u001b[7m" : "\u001b[27m");
        reversed = rev;
      }
      sb.appendCodePoint(c);
    }
    if (reversed) {
      sb.append("\u001b[27m");
    }
    return sb.toString();
  }

  private static void wrap(List<String> out, String text, String first, String rest, int width) {
    int w = Math.max(20, Math.min(width, 100));
    String indent = first;
    var line = new StringBuilder();
    for (String word : text.split(" ")) {
      if (word.isEmpty()) {
        continue;
      }
      if (!line.isEmpty() && indent.length() + line.length() + 1 + word.length() > w) {
        out.add(indent + line);
        line.setLength(0);
        indent = rest;
      }
      if (!line.isEmpty()) {
        line.append(' ');
      }
      line.append(word);
    }
    if (!line.isEmpty()) {
      out.add(indent + line);
    }
  }
}
