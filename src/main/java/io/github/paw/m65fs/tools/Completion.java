package io.github.paw.m65fs.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Tab completion for the m65 tools ({@code m65 __complete LINE WORDBREAKS}, called by the bash
 * script of {@code m65 completion bash}). Decides everything the shell script would otherwise
 * have to know: which tool, which word, and whether that word is a card path, a local path, an
 * option or an option's value.
 *
 * <p>A word is completed as a card path where the tool would read it as one: {@code m65:PATH}
 * everywhere, plain {@code PATH} only in tools that use the card alone; where the tool reads a
 * plain word as a local path ({@code cp}, {@code run}, an existing local directory
 * for {@code dsplit}), bash completes it locally.
 *
 * <p>The answer is its kind on the first line, then the words: {@code words} (replace the word
 * with one of these, already quoted for bash; a directory ends with "/"), {@code files} or
 * {@code dirs} (let bash complete local files or directories) or {@code none}.
 */
final class Completion {

  /** A directory entry on the card. */
  record Entry(String name, boolean dir) {}

  /** The card's directories, read only when a card path is completed. */
  interface Card {
    /** The entries of {@code dir} ("" the working directory, "/x/" or "x/"). */
    List<Entry> list(String dir) throws IOException;

    /**
     * The entries of {@code dir} inside the disk image {@code image} (a card path, or local unless
     * {@code plainIsCard}), names as the image's file system shows them.
     */
    default List<Entry> listImage(String image, boolean plainIsCard, String dir) throws IOException {
      throw new IOException("no disk images here");
    }
  }

  record Answer(String kind, List<String> words) {
    static final Answer NONE = new Answer("none", List.of());
    static final Answer FILES = new Answer("files", List.of());
    static final Answer DIRS = new Answer("dirs", List.of());

    String text() {
      StringBuilder sb = new StringBuilder(kind).append('\n');
      words.forEach(w -> sb.append(w).append('\n'));
      return sb.toString();
    }
  }

  /** bash's default COMP_WORDBREAKS. */
  static final String WORDBREAKS = " \t\n\"'><=;|&(:";

  /** Options that take a value (the next word). */
  private static final Set<String> VALUE_OPTIONS = Set.of("-L", "-m", "-s", "--mode", "--mount", "--jump");

  /** m65.reset's option with a file as its value, in the same word. */
  private static final String ROM_OPTION = "--rom=";

  /** Card-only tools: a plain word is a card path. */
  private static final Set<String> CARD_DIRS = Set.of("cd", "tree", "mkdir", "defrag");
  /** Tools that take paths into disk images ({@code x.d81:/PATH}). */
  private static final Set<String> IMAGE_TOOLS = Set.of("ls", "cat", "stat", "rm", "mv", "cp", "touch", "run");

  private final Card card;
  private final String wordbreaks;
  private final boolean ignoreCase;

  /**
   * @param ignoreCase readline's {@code completion-ignore-case}: match names regardless of case
   *     (readline copes with that then); otherwise case-sensitive, as bash completes local files
   */
  Completion(Card card, String wordbreaks, boolean ignoreCase) {
    this.card = card;
    this.wordbreaks = wordbreaks;
    this.ignoreCase = ignoreCase;
  }

  Completion(Card card, String wordbreaks) {
    this(card, wordbreaks, false);
  }

  /** Completes the last word of {@code line} (the command line up to the cursor). */
  Answer complete(String line) {
    Words w = Words.split(line);
    List<String> v = w.values();
    if (v.size() < 2) {
      return Answer.NONE; // still the command name: bash's job
    }
    String command = Path.of(v.getFirst()).getFileName().toString().replaceFirst("(?i)\\.exe$", "");
    int first; // index of the tool's first argument
    String tool;
    if (command.equals("m65")) {
      if (v.size() == 2) {
        List<String> names = new ArrayList<>(M65fs.COMMANDS);
        names.addAll(List.of("completion", "help"));
        return words(names, w.last());
      }
      tool = v.get(1);
      first = 2;
    } else if (command.startsWith("m65.")) {
      tool = command.substring(4);
      first = 1;
    } else {
      return Answer.NONE;
    }
    String cur = w.last();
    List<String> before = v.subList(first, v.size() - 1);
    if (tool.equals("completion")) {
      return before.isEmpty() ? words(List.of("bash"), cur) : Answer.NONE;
    }
    if (!M65fs.COMMANDS.contains(tool)) {
      return Answer.NONE;
    }
    String prev = before.isEmpty() ? "" : before.getLast();
    if (VALUE_OPTIONS.contains(prev)) {
      return switch (prev) {
        case "--mode" -> words(tool.equals("run") ? List.of("c64", "mega65") : List.of("mega65", "c64"), cur);
        case "--mount" -> M65fs.isCard(cur) ? card(w, e -> !e.dir() && isImage(e), true) : Answer.FILES;
        default -> Answer.NONE;
      };
    }
    if (tool.equals("reset") && cur.startsWith(ROM_OPTION)) {
      // --rom=FILE: bash completes only after "=" (a word break), so a local file is bash's job
      String value = cur.substring(ROM_OPTION.length());
      return M65fs.isCard(value) ? card(w.withoutPrefix(ROM_OPTION), e -> true, false) : Answer.FILES;
    }
    if (cur.startsWith("-") && !before.contains("--")) {
      return words(options(tool), cur);
    }
    var image = M65fs.ImageWord.of(cur);
    if (image.isPresent() && IMAGE_TOOLS.contains(tool)) {
      Predicate<Entry> wanted = tool.equals("run") ? e -> !e.dir() : e -> true;
      return inImage(w, image.get(), false, wanted);
    }
    boolean onCard = M65fs.isCard(cur);
    if (!onCard) {
      // plain words are paths on this computer, in every tool (the card needs m65:)
      return switch (tool) {
        case "cd" -> card(w, Entry::dir, false); // the MEGA65's working directory: plain is the card too
        case "mount" -> Answer.FILES; // a local image: copied to the card first
        case "defrag" -> Answer.NONE; // the card only: m65:
        case "tree", "mkdir", "dsplit" -> Answer.DIRS;
        case "listen", "iec", "boot", "pwd", "reset", "peek", "poke", "petsciishot", "tail", "cmd", "mirror", "discover" -> Answer.NONE;
        default -> Answer.FILES;
      };
    }
    if (CARD_DIRS.contains(tool) || tool.equals("dsplit")) {
      return card(w, Entry::dir, false);
    }
    return switch (tool) {
      case "run", "mount" -> card(w, e -> e.dir() || isImage(e), false);
      case "df" -> card(w, e -> e.dir() || isAnyImage(e), false);
      case "listen", "iec", "boot", "pwd", "reset", "peek", "poke", "petsciishot", "tail", "cmd", "mirror", "flash", "discover" -> Answer.NONE;
      default -> card(w, e -> true, false);
    };
  }

  private static boolean isImage(Entry e) {
    return e.name().toLowerCase(Locale.ROOT).endsWith(".d81");
  }

  /** Any disk image m65.df reads: Commodore (D64 … D82) or PC (.img, .hdd). */
  private static boolean isAnyImage(Entry e) {
    return e.name().toLowerCase(Locale.ROOT).matches(".*\\.(d64|d71|d81|d80|d82|img|hdd)");
  }

  /** The tool's options, from its usage line ({@code [-lRd]}, {@code [-L LEVEL]}, {@code --fix}). */
  static List<String> options(String tool) {
    Set<String> o = new LinkedHashSet<>();
    String usage = M65fs.usageOf(tool).replaceFirst("\\s{2,}\\(.*", ""); // without the remark
    Matcher m = Pattern.compile("\\[-([A-Za-z]+)[] |]").matcher(usage);
    while (m.find()) {
      for (char c : m.group(1).toCharArray()) {
        o.add("-" + c);
      }
    }
    m = Pattern.compile("(--[a-z][a-z-]*)(\\[)?(=[a-z0-9|]+)?").matcher(usage);
    while (m.find()) {
      if (m.group(3) == null || m.group(2) != null) {
        o.add(m.group(1)); // --fix, or --basic in --basic[=2|7|65]
      }
      if (m.group(3) != null) { // --petscii=lower|upper, --basic[=2|7|65]
        for (String v : m.group(3).substring(1).split("\\|")) {
          o.add(m.group(1) + "=" + v);
        }
      }
    }
    o.add("--help");
    return List.copyOf(o);
  }

  /** The candidates that start with {@code cur} (plain words: options, values, commands). */
  private Answer words(List<String> candidates, String cur) {
    int cut = lastBreak(cur) + 1; // bash replaces only the part after "=" in "--petscii=lo"
    return new Answer("words", candidates.stream().filter(c -> c.startsWith(cur)).map(c -> c.substring(cut)).toList());
  }

  /**
   * Completes the last word as a card path ({@code m65:} optional). {@code inRoot}: a word
   * without "/" names an entry of the root directory (run --mount), not of the working one.
   */
  private Answer card(Words w, Predicate<Entry> wanted, boolean inRoot) {
    if (w.quoted()) {
      return w.openQuote() == 0 ? Answer.NONE : quotedCard(w, wanted, inRoot);
    }
    String raw = w.raw();
    String value = w.last();
    String pre = "";
    if (M65fs.isCard(value)) {
      if (!raw.startsWith(M65fs.CARD_PREFIX)) {
        return Answer.NONE;
      }
      pre = M65fs.CARD_PREFIX;
      raw = raw.substring(pre.length());
      value = value.substring(pre.length());
    }
    String dir = value.substring(0, value.lastIndexOf('/') + 1);
    String typedName = value.substring(dir.length());
    String name = typedName.toLowerCase(Locale.ROOT);
    String rawDir = raw.substring(0, raw.lastIndexOf('/') + 1);
    List<Entry> entries;
    try {
      entries = card.list(dir.isEmpty() && inRoot ? "/" : dir);
    } catch (IOException | RuntimeException e) {
      return new Answer("words", List.of()); // MEGA65 not reachable, no such directory, ...
    }
    // bash replaces only the part after the last word break character (":" in "m65:/x")
    String typed = pre + w.raw().substring(pre.length());
    int cut = lastBreak(typed) + 1;
    List<Entry> matches = entries.stream().filter(e -> !e.name().equals(".") && !e.name().equals("..")
        && e.name().toLowerCase(Locale.ROOT).startsWith(name) && wanted.test(e)).toList();
    if (!ignoreCase) {
      // as bash completes local files: case-sensitive (readline would otherwise cut the word back
      // to the candidates' common prefix: "/c" with c64/ and CORE/ to "/")
      matches = matches.stream().filter(e -> e.name().startsWith(typedName)).toList();
    }
    List<String> out = new ArrayList<>();
    for (Entry e : matches) {
      String c = pre + rawDir + escape(e.name()) + (e.dir() ? "/" : "");
      if (c.startsWith(typed.substring(0, cut))) {
        out.add(c.substring(cut));
      }
    }
    out.sort(String.CASE_INSENSITIVE_ORDER);
    return new Answer("words", out);
  }

  /** {@link #card} for a word in quotes ({@code "m65:/My Games/D<TAB>}): see {@link #quoted}. */
  private Answer quotedCard(Words w, Predicate<Entry> wanted, boolean inRoot) {
    String value = w.last();
    String path = M65fs.isCard(value) ? value.substring(M65fs.CARD_PREFIX.length()) : value;
    String dir = path.substring(0, path.lastIndexOf('/') + 1);
    return quoted(w, dir, path.substring(dir.length()), d -> card.list(d.isEmpty() && inRoot ? "/" : d), wanted, false);
  }

  /** Lists a directory (of the card, or of an image) for {@link #quoted}. */
  @FunctionalInterface
  private interface Lister {
    List<Entry> list(String dir) throws IOException;
  }

  /**
   * Completes a word in quotes: bash replaces the text after the opening quote (word breaks don't
   * count there) and closes the quote after a single match, so the candidates are that whole
   * text, unescaped. A single folder gives what is in it (a closed quote after "sub/" would end
   * the word), down through folders that hold one folder only.
   *
   * @param rootSlash right after an image's colon: the names come with the root's "/"
   */
  private Answer quoted(Words w, String dir, String name, Lister lister, Predicate<Entry> wanted, boolean rootSlash) {
    String after = w.afterQuote();
    if (!after.endsWith(name)) {
      return Answer.NONE;
    }
    String base = after.substring(0, after.length() - name.length()) + (rootSlash ? "/" : "");
    List<Entry> matches;
    try {
      matches = lister.list(dir).stream().filter(e -> !e.name().equals(".") && !e.name().equals("..")
          && wanted.test(e) && (ignoreCase ? e.name().toLowerCase(Locale.ROOT).startsWith(name.toLowerCase(Locale.ROOT))
              : e.name().startsWith(name))).toList();
      while (matches.size() == 1 && matches.getFirst().dir()) {
        String sub = matches.getFirst().name() + "/";
        var inside = lister.list(dir + sub).stream().filter(e -> !e.name().equals(".") && !e.name().equals("..")
            && wanted.test(e)).toList();
        if (inside.isEmpty()) {
          break;  // an empty folder: itself
        }
        dir += sub;
        base += sub;
        matches = inside;
      }
    } catch (IOException | RuntimeException e) {
      return new Answer("words", List.of());
    }
    var out = new ArrayList<String>();
    for (var e : matches) {
      quotedCandidate(w.openQuote(), base, e).ifPresent(out::add);
    }
    return new Answer("words", out);
  }

  /** Completes the path inside a disk image ({@code m65:/GAMES.D81:/no<TAB>}). */
  private Answer inImage(Words w, M65fs.ImageWord image, boolean plainIsCard, Predicate<Entry> wanted) {
    String imagePath = image.image();
    if (imagePath.startsWith("~/") && w.raw().startsWith("~/")) {
      imagePath = System.getProperty("user.home") + imagePath.substring(1);  // bash expands it when it runs
    }
    if (w.quoted()) {
      return w.openQuote() == 0 ? Answer.NONE : quotedInImage(w, imagePath, image.inner(), plainIsCard, wanted);
    }
    String raw = w.raw();
    // the last image boundary, as ImageWord splits (x.img:/GAMES/y.d81:/f is inside y.d81)
    var boundary = Pattern.compile("(?i)\\.(?:d64|d71|d81|d80|d82|img|hdd):").matcher(raw);
    int end = -1;
    while (boundary.find()) {
      end = boundary.end();
    }
    if (end < 0) {
      return Answer.NONE;
    }
    String rawInner = raw.substring(end);
    String inner = image.inner();
    String dir = inner.substring(0, inner.lastIndexOf('/') + 1);
    String name = inner.substring(dir.length());
    String rawDir = rawInner.substring(0, rawInner.lastIndexOf('/') + 1);
    List<Entry> entries;
    try {
      entries = card.listImage(imagePath, plainIsCard, dir);
    } catch (IOException | RuntimeException e) {
      return new Answer("words", List.of());
    }
    // right after the colon ("x.d64:<TAB>") the names come with the "/" of the image's root
    String typedPrefix = raw.substring(0, end) + (rawInner.isEmpty() ? "/" : "") + rawDir;
    int cut = lastBreak(raw) + 1;
    var out = new ArrayList<String>();
    for (var e : entries) {
      boolean matches = ignoreCase ? e.name().toLowerCase(Locale.ROOT).startsWith(name.toLowerCase(Locale.ROOT))
          : e.name().startsWith(name);
      if (matches && wanted.test(e)) {
        String c = typedPrefix + escape(e.name()) + (e.dir() ? "/" : "");
        if (c.startsWith(raw.substring(0, cut))) {
          out.add(c.substring(cut));
        }
      }
    }
    return new Answer("words", out);
  }

  /** {@link #inImage} for a word in quotes ({@code "…/x.d64:/fi<TAB>}): see {@link #quoted}. */
  private Answer quotedInImage(Words w, String imagePath, String inner, boolean plainIsCard, Predicate<Entry> wanted) {
    String dir = inner.substring(0, inner.lastIndexOf('/') + 1);
    boolean rootSlash = inner.isEmpty() && w.afterQuote().endsWith(":");
    return quoted(w, dir, inner.substring(dir.length()), d -> card.listImage(imagePath, plainIsCard, d), wanted,
        rootSlash);
  }

  /**
   * {@code base} + the entry's name as it goes in {@code quote}: in double quotes with {@code \}
   * before {@code " $ ` \}; in single quotes as it is, none if it has a {@code '} itself.
   */
  private static java.util.Optional<String> quotedCandidate(char quote, String base, Entry e) {
    String name = e.name() + (e.dir() ? "/" : "");
    if (quote == '\'') {
      return name.indexOf('\'') >= 0 ? java.util.Optional.empty() : java.util.Optional.of(base + name);
    }
    return java.util.Optional.of((base + name).replaceAll("([\"$`\\\\])", "\\\\$1"));
  }

  /** The index of the last unescaped word break character, or -1. */
  private int lastBreak(String raw) {
    int k = -1;
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (c == '\\') {
        i++;
      } else if (wordbreaks.indexOf(c) >= 0) {
        k = i;
      }
    }
    return k;
  }

  private static final String SPECIAL = " \t\n\"'\\$`!&;|<>()*?[]{}#~";

  /** {@code name} with bash's special characters escaped by backslashes. */
  static String escape(String name) {
    StringBuilder sb = new StringBuilder();
    for (char c : name.toCharArray()) {
      if (SPECIAL.indexOf(c) >= 0) {
        sb.append('\\');
      }
      sb.append(c);
    }
    return sb.toString();
  }

  /**
   * The words of a command line as bash splits them: {@code values} without quotes and escapes
   * (the last one is the word being completed, "" after a space), {@code raw} the last word as
   * typed, {@code quoted} whether it has quotes, {@code openQuote} the quote still open at the end
   * (0: none) and {@code afterQuote} the last word's text after it, unescaped (what bash replaces
   * when completing in quotes). A new command after {@code ; | &} starts over.
   */
  record Words(List<String> values, String raw, boolean quoted, char openQuote, String afterQuote) {
    Words(List<String> values, String raw, boolean quoted) {
      this(values, raw, quoted, (char) 0, null);
    }

    String last() {
      return values.getLast();
    }

    /** The last word without {@code prefix} (an option's {@code --name=} before its value). */
    Words withoutPrefix(String prefix) {
      List<String> v = new ArrayList<>(values);
      v.set(v.size() - 1, last().substring(prefix.length()));
      return new Words(v, raw.startsWith(prefix) ? raw.substring(prefix.length()) : raw, quoted, openQuote,
          afterQuote);
    }

    static Words split(String line) {
      List<String> values = new ArrayList<>();
      StringBuilder value = new StringBuilder();
      int start = 0; // of the current word in line
      boolean inWord = false;
      boolean quoted = false;
      char quote = 0;
      int quoteStart = 0; // where the text after the last opening quote begins, in value
      for (int i = 0; i < line.length(); i++) {
        char c = line.charAt(i);
        if (quote == '\'') {
          if (c == '\'') {
            quote = 0;
          } else {
            value.append(c);
          }
          continue;
        }
        if (quote == '"') {
          if (c == '"') {
            quote = 0;
          } else if (c == '\\' && i + 1 < line.length() && "$`\"\\\n".indexOf(line.charAt(i + 1)) >= 0) {
            value.append(line.charAt(++i));
          } else {
            value.append(c);
          }
          continue;
        }
        if (c == ' ' || c == '\t' || c == '\n' || c == ';' || c == '|' || c == '&') {
          if (inWord) {
            values.add(value.toString());
            value.setLength(0);
            inWord = false;
          }
          if (c == ';' || c == '|' || c == '&') {
            values.clear(); // the next command
          }
          continue;
        }
        if (!inWord) {
          inWord = true;
          start = i;
          quoted = false;
        }
        if (c == '\\') {
          if (i + 1 < line.length()) {
            value.append(line.charAt(++i));
          }
        } else if (c == '\'' || c == '"') {
          quote = c;
          quoted = true;
          quoteStart = value.length();
        } else {
          value.append(c);
        }
      }
      if (!inWord) {
        start = line.length();
        quoted = false;
      }
      values.add(value.toString());
      return new Words(values, line.substring(start), quoted, quote,
          quote == 0 ? null : value.substring(quoteStart));
    }
  }

  /** The bash script that {@code m65 completion bash} prints (install/m65.bash, filled in). */
  static String bashScript(String version) {
    try {
      byte[] b = InstallFiles.read("m65.bash");
      if (b == null) {
        throw new IllegalStateException("this build has no bash completion script");
      }
      return new String(b, java.nio.charset.StandardCharsets.UTF_8).replace("@VERSION@", version)
          .replace("@COMMANDS@", String.join(" ", M65fs.COMMANDS.stream().map(c -> "m65." + c).toList()));
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }
}
