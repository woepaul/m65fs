package io.github.paw.m65fs.tools;

import io.github.paw.m65fs.cbm.BasicLister;
import io.github.paw.m65fs.cbm.BasicTokenizer;
import io.github.paw.m65fs.cbm.DiskFullException;
import io.github.paw.m65fs.cbm.EmptyImage;
import io.github.paw.m65fs.cbm.FileType;
import io.github.paw.m65fs.cbm.Petscii;
import io.github.paw.m65fs.cbm.nio.CbmFileAttributes;
import io.github.paw.m65fs.cbm.nio.CbmFileSystem;
import io.github.paw.m65fs.cbm.nio.CbmFileSystemProvider;
import io.github.paw.m65fs.cbm.nio.ImagePath;
import io.github.paw.m65fs.launch.Video;
import io.github.paw.m65fs.launch.AtReady;
import io.github.paw.m65fs.launch.Keyboard;
import io.github.paw.m65fs.launch.MachineMode;
import io.github.paw.m65fs.launch.Mega65Launcher;
import io.github.paw.m65fs.launch.Mirror;
import io.github.paw.m65fs.launch.NetPrint;
import io.github.paw.m65fs.launch.RemoteMode;
import io.github.paw.m65fs.launch.RomInfo;
import io.github.paw.m65fs.nio.Globs;
import io.github.paw.m65fs.nio.Mega65FileAttributes;
import io.github.paw.m65fs.nio.Mega65FileStore;
import io.github.paw.m65fs.nio.Mega65FileSystem;
import io.github.paw.m65fs.hyppo.CoreSlot;
import io.github.paw.m65fs.hyppo.HyppoSession;
import io.github.paw.m65fs.transport.Mega65Finder;
import io.github.paw.m65fs.transport.Target;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The m65 command line tools, modelled on the Unix core utilities: {@code m65.ls}, {@code m65.tree},
 * {@code m65.cp}, {@code m65.mv}, {@code m65.rm}, {@code m65.mkdir}, {@code m65.cat},
 * {@code m65.stat}, {@code m65.df}, plus {@code m65.boot}, {@code m65.run}, {@code m65.reset},
 * {@code m65.mount}, {@code m65.peek}, {@code m65.discover} and {@code m65.defrag}.
 *
 * <pre>
 * java -jar m65fs.jar COMMAND [ARGS]      (the bin/m65.* wrappers do this)
 * </pre>
 *
 * Card paths are written {@code m65:/path} where local paths are possible too ({@code m65.cp});
 * a plain path is on this computer, in every tool. Environment: {@code M65_TARGET}
 * (address, default: discovery), {@code M65_IMAGE} (SD card image instead of a MEGA65). Every
 * command that talks to the MEGA65 freezes the running program for its duration; it then
 * continues where it was. Exit status 0 = success, 1 = error; {@code defrag}: 1 = fragmented files remain,
 * 2 = error.
 */
public final class M65fs {

  /** Prefix that marks a path on the MEGA65's SD card. */
  public static final String CARD_PREFIX = "m65:";

  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);
  /** The commands; each is an {@code m65.COMMAND} (bin/ scripts, and made by {@code m65 install}). */
  static final List<String> COMMANDS = List.of("ls", "tree", "cd", "pwd", "cp", "mv", "rm", "mkdir", "touch", "cat",
      "stat", "df", "defrag", "dsplit", "boot", "run", "reset", "mount", "peek", "poke", "petsciishot", "tail",
      "cmd", "mirror", "flash", "rom", "listen", "iec", "discover");

  private final PrintStream out;
  private final PrintStream err;
  private final InputStream in;
  private boolean stdinUsed;
  private final Map<String, String> env;
  private String prog = "m65";
  /** The command as typed, for the status line on the MEGA65. */
  private String commandLine = "m65";
  private int status;

  private M65fs(Map<String, String> env, InputStream in, PrintStream out, PrintStream err) {
    this.env = env;
    this.in = in;
    this.out = out;
    this.err = err;
    HyppoSession.setNoticeHandler(m -> err.println(prog + ": note: " + m));   // prog: known by then
  }

  public static void main(String[] args) {
    System.exit(run(withInvokedCommand(programName(), args), System.getenv(), System.out, System.err));
  }

  /**
   * Prepends the command when the program was invoked as {@code m65.CMD} (a link to the native
   * binary), so {@code m65.ls -l} runs like {@code m65 ls -l}.
   */
  static String[] withInvokedCommand(String programName, String[] args) {
    if (programName == null) {
      return args;
    }
    String base = Path.of(programName).getFileName().toString();
    if (base.startsWith("m65.") && base.length() > 4) {
      String[] all = new String[args.length + 1];
      all[0] = base.substring(4);
      System.arraycopy(args, 0, all, 1, args.length);
      return all;
    }
    return args;
  }

  /**
   * argv[0] in the native image; {@code null} on the JVM (where it is always "java") and on
   * Windows, where native images can't read it (there the m65.COMMAND.exe launchers pass the
   * command as the first argument instead).
   */
  private static String programName() {
    if ("runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode"))) {
      return NativeImage.programName();
    }
    return null;
  }

  /** Separate class so the GraalVM SDK (compile-time only) is never touched on the JVM. */
  private static final class NativeImage {
    static String programName() {
      try {
        return org.graalvm.nativeimage.ProcessProperties.getArgumentVectorProgramName();
      } catch (UnsupportedOperationException e) {
        return null; // Windows: "Argument vector support not available"
      }
    }
  }

  /** Runs {@code COMMAND [ARGS]}; returns the exit status. */
  public static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
    return run(args, env, System.in, out, err);
  }

  /** As above, with {@code in} as standard input (for {@code m65.cp - DEST}). */
  public static int run(String[] args, Map<String, String> env, InputStream in, PrintStream out, PrintStream err) {
    return new M65fs(env, in, out, err).dispatch(new ArrayList<>(List.of(args)));
  }

  /** A failure reported as {@code m65.cmd: message}. */
  private static final class Failure extends RuntimeException {
    Failure(String message) {
      super(message);
    }
  }

  private int dispatch(List<String> a) {
    if (a.equals(List.of("--version"))) {
      out.print("m65fs " + version() + "\n");
      return 0;
    }
    if (a.equals(List.of("--list-commands"))) {
      // for scripts (tools/install.sh --jvm, the CI smoke test); "\n" also on Windows, so that no
      // "\r" ends up in a file name
      COMMANDS.forEach(c -> out.print(c + "\n"));
      out.flush();
      return 0;
    }
    if (a.size() >= 2 && a.get(1).equals("__complete") && COMMANDS.contains(a.getFirst())) {
      a.removeFirst(); // m65.ls __complete ... (the script calls the command that was typed)
    }
    if (!a.isEmpty() && a.getFirst().equals("__complete")) {
      return complete(a);
    }
    if (!a.isEmpty() && a.getFirst().equals("completion")) {
      return completion(a);
    }
    if (!a.isEmpty() && (a.getFirst().equals("install") || a.getFirst().equals("uninstall"))) {
      return install(a);
    }
    if (a.isEmpty() || a.getFirst().equals("help") || a.getFirst().equals("--help")) {
      usage(a.isEmpty() ? err : out);
      return a.isEmpty() ? 1 : 0;
    }
    String cmd = a.removeFirst();
    prog = "m65." + cmd;
    commandLine = String.join(" ", prog, String.join(" ", a)).strip();
    if (!COMMANDS.contains(cmd)) {
      err.println("m65: unknown command '" + cmd + "' (m65 help lists the commands)");
      return 1;
    }
    if (a.contains("--help")) {
      out.println("usage: " + usageOf(cmd));
      return 0;
    }
    try {
      int s = switch (cmd) {
        case "ls" -> ls(a);
        case "tree" -> tree(a);
        case "cd" -> cd(a);
        case "pwd" -> pwd(a);
        case "cp" -> cp(a);
        case "mv" -> mv(a);
        case "rm" -> rm(a);
        case "mkdir" -> mkdir(a);
        case "touch" -> touch(a);
        case "dsplit" -> dsplit(a);
        case "cat" -> cat(a);
        case "stat" -> stat(a);
        case "df" -> df(a);
        case "defrag" -> defrag(a);
        case "boot" -> boot(a);
        case "run" -> runPrg(a);
        case "reset" -> reset(a);
        case "mount" -> mount(a);
        case "peek" -> peek(a);
        case "poke" -> poke(a);
        case "petsciishot" -> petsciishot(a);
        case "tail" -> tail(a);
        case "cmd" -> cmd(a);
        case "mirror" -> mirror(a);
        case "flash" -> flash(a);
        case "rom" -> rom(a);
        case "listen" -> listen(a);
        case "iec" -> iec(a);
        default -> discover(a);
      };
      return Math.max(s, status);
    } catch (Failure e) {
      err.println(prog + ": " + e.getMessage());
      return 1;
    } catch (IOException | RuntimeException e) {
      err.println(prog + ": " + describe(e));
      return 1;
    }
  }

  private String describe(Exception e) {
    return switch (e) {
      case NoSuchFileException n -> "'" + n.getFile() + "': No such file or directory";
      case FileAlreadyExistsException f -> "'" + f.getFile() + "': File exists";
      case DirectoryNotEmptyException d -> "'" + d.getFile() + "': Directory not empty";
      case NotDirectoryException d -> "'" + d.getFile() + "': Not a directory";
      default -> e.getMessage() != null ? e.getMessage() : e.toString();
    };
  }

  /** Reports a per-operand error and continues (exit status 1 at the end), like coreutils. */
  /** Colours for PETSCII control codes in names and texts ({@link #colourOption}). */
  private boolean colour;

  /**
   * {@code --color} / {@code --no-color}: PETSCII colour codes and reverse on/off as ANSI colours
   * in what a command shows (names, disk headers, PETSCII text); by default on a terminal unless
   * {@code NO_COLOR} is set. Without colours control codes stay U+E000 + byte, so a name copied
   * from the output works as an argument again.
   */
  private boolean colourOption(List<String> a) {
    boolean on = System.console() != null && System.console().isTerminal() && env.get("NO_COLOR") == null;
    if (a.remove("--color")) {
      on = true;
    }
    if (a.remove("--no-color")) {
      on = false;
    }
    colour = on;
    return on;
  }

  /**
   * A name as shown: with {@link #colour} and control codes in it, its colours as ANSI escapes
   * ({@link Petscii#toAnsi}); else as it is. A path: each of its names so.
   */
  private String shown(String name) {
    if (!colour || !Petscii.hasControlCodes(name)) {
      return name;
    }
    if (name.contains("/")) {
      var parts = name.split("/", -1);
      for (int i = 0; i < parts.length; i++) {
        parts[i] = shown(parts[i]);
      }
      return String.join("/", parts);
    }
    for (var set : Petscii.Charset.values()) {
      var bytes = Petscii.fromName(name, set);
      if (bytes.isPresent()) {
        return Petscii.toAnsi(bytes.get(), set);
      }
    }
    return name;
  }

  /** {@code text} padded with spaces to {@code width} columns (ANSI escapes take none). */
  private static String padded(String text, int width) {
    return text + " ".repeat(Math.max(0, width - Petscii.displayWidth(text)));
  }

  private void warn(String message) {
    err.println(prog + ": " + message);
    status = 1;
  }

  // ------------------------------------------------------------------ file commands

  private int ls(List<String> a) throws IOException {
    colourOption(a);
    boolean dirLike = a.remove("--dir-like");  // in a disk image as DIR: header, directory order, blocks free
    Set<Character> f = flags(a, "lRd");
    List<String> paths = a.isEmpty() ? List.of(CARD_PREFIX + ".") : a; // alone: the card's working directory
    try (var fs = cardFor(paths, true); var images = disks(false)) {
      paths = glob(fs, paths, false);
      List<Path> files = new ArrayList<>();
      List<Path> dirs = new ArrayList<>();
      for (String s : paths) {
        Path p = resolve(fs, s, false);
        if (!Files.exists(p)) {
          warn("cannot access '" + s + "': No such file or directory");
        } else if (Files.isDirectory(p) && !f.contains('d')) {
          dirs.add(p);
        } else {
          files.add(p);
        }
      }
      for (Path p : files) {
        entry(p, shown(where(p)), f.contains('l'));
      }
      boolean headers = f.contains('R') || paths.size() > 1;
      boolean first = files.isEmpty();
      for (Path d : dirs) {
        first = listDir(d, f.contains('l'), f.contains('R'), headers, first, dirLike);
      }
      return 0;
    }
  }

  private boolean listDir(Path dir, boolean longFormat, boolean recursive, boolean header, boolean first,
      boolean dirLike) throws IOException {
    if (header) {
      if (!first) {
        out.println();
      }
      out.println(shown(where(dir)) + ":");
    }
    var disk = dirLike && dir.getFileSystem() instanceof CbmFileSystem d ? d.volume() : null;
    if (disk != null) {
      // --dir-like: as DIR shows it, the disk's header on top (lined up as m65.df), the entries in
      // directory order, its blocks free below
      out.println(padded(header(disk.diskName()), 16) + "  | " + padded(header(disk.diskId()), 2) + " | "
          + padded(header(disk.dosType()), 2));
    }
    List<Path> children;
    try (Stream<Path> s = Files.list(dir)) {
      children = disk != null ? s.toList()  // (m65fs lists an image's directory in its order)
          : s.sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT))).toList();
    }
    for (Path c : children) {
      entry(c, c.getFileName().toString(), longFormat);
    }
    if (disk != null) {
      out.println(disk.blocksFree() + " blocks free");
    }
    if (recursive) {
      for (Path c : children) {
        if (Files.isDirectory(c)) {
          listDir(c, longFormat, true, true, false, dirLike);
        }
      }
    }
    return false;
  }

  private void entry(Path p, String plainName, boolean longFormat) throws IOException {
    String name = shown(plainName);
    if (!longFormat) {
      out.println(name);
      return;
    }
    if (!(p.getFileSystem() instanceof Mega65FileSystem) && !(p.getFileSystem() instanceof CbmFileSystem)) {
      var at = Files.readAttributes(p, BasicFileAttributes.class); // on this computer
      String when = TIME.format(at.lastModifiedTime().toInstant().atZone(ZoneId.systemDefault()));
      out.printf("%s %10d  %s  %s%n", at.isDirectory() ? "d" : "-", at.isDirectory() ? 0 : at.size(), when, name);
      return;
    }
    if (p.getFileSystem() instanceof CbmFileSystem) {
      // in a disk image: size and the CBM type (no times: CBM DOS stores none), e.g. "-  3000  12  PRG<  name"
      var at = Files.readAttributes(p, CbmFileAttributes.class);
      String type = at.fileType() == null ? "" : at.fileType() + (at.isLocked() ? "<" : "") + (at.isClosed() ? "" : "*");
      String size = at.isDirectory() ? "0" : at.size() < 0 ? "?" : String.valueOf(at.size());
      out.printf("%s %10s %5d  %-4s  %s%n", at.isDirectory() ? "d" : "-", size, at.blocks(), type, name);
      if (!at.isDirectory() && at.size() < 0) {
        warn(name + ": broken sector chain (size unknown, can't be read)");
      }
      return;
    }
    var at = Files.readAttributes(p, Mega65FileAttributes.class);
    String when = TIME.format(at.lastModifiedTime().toInstant().atZone(ZoneId.systemDefault()));
    out.printf("%s %10d  %s  %s%s%n", at.isDirectory() ? "d" : "-", at.isDirectory() ? 0 : at.size(), when, name,
        at.isContiguous() || at.isDirectory() ? "" : "   [fragmented]");
  }

  /**
   * {@code cd [DIR]}: changes the working directory (the root without DIR; {@code m65:} optional,
   * as there is no local working directory to change). The MEGA65 keeps it,
   * so it is the same as {@code CHDIR "DIR",U12} in BASIC and holds for the following commands.
   */
  private int cd(List<String> a) throws IOException {
    // the working directory is the MEGA65's, so a plain DIR can only mean the card: m65: is optional here
    String dir = a.isEmpty() ? CARD_PREFIX + "/" : a.removeFirst();
    noOperands(a);
    try (var fs = openCard(true)) {
      if (!fs.isWorkingDirectoryShared()) {
        throw new Failure(fs.target().isEmpty()
            ? "an image file has no working directory (use absolute paths)"
            : "this MEGA65 core doesn't report its working directory; use absolute paths (m65.cd needs a core with "
                + "both the run-and-continue trap (branch 794) and https://github.com/MEGA65/mega65-core/pull/985)");
      }
      fs.setWorkingDirectory(fs.getPath(cardPath(dir)));
      return 0;
    }
  }

  /** {@code pwd}: prints the working directory that relative card paths start from. */
  private int pwd(List<String> a) throws IOException {
    noOperands(a);
    try (var fs = openCard(true)) {
      out.println(CARD_PREFIX + fs.workingDirectory());  // as a card path: ready to paste
      return 0;
    }
  }

  /**
   * A file or directory for {@code tree}, with the totals of everything read below it;
   * {@code complete}: the whole subtree was read (not cut off by {@code -L}), so the totals are
   * those of the directory.
   */
  private record Node(String name, boolean dir, long size, String date, boolean fragmented, List<Node> children,
      long totalSize, int files, int dirs, boolean complete) {}

  /**
   * {@code tree [-d] [-L LEVEL] [DIR]}: like tree(1), with sizes, dates and directory totals.
   * With {@code -L} only the levels shown are read (each directory costs a round trip to the
   * card), so directories whose content is cut off show no totals and the summary counts what
   * was read.
   */
  private int tree(List<String> a) throws IOException {
    String level = option(a, "-L");
    int maxDepth = level == null ? Integer.MAX_VALUE : Integer.parseInt(level);
    if (maxDepth < 1) {
      throw new Failure("-L needs a level of 1 or more");
    }
    Set<Character> f = flags(a, "d");
    boolean dirsOnly = f.contains('d');
    String dir = a.isEmpty() ? CARD_PREFIX + "." : a.removeFirst(); // alone: the card's working directory
    noOperands(a);
    try (var fs = cardFor(List.of(dir), true); var images = disks(false)) {
      Path root = resolve(fs, dir, false);
      if (!Files.isDirectory(root)) {
        throw new Failure("'" + dir + "': Not a directory");
      }
      Node top = node(root, "", 0, maxDepth);
      List<String[]> rows = new ArrayList<>();
      treeRows(top, "", 1, maxDepth, dirsOnly, rows);
      int width = Math.min(72, rows.stream().mapToInt(r -> r[0].length()).max().orElse(0)) + 2;
      out.println(where(root.toRealPath()));
      for (String[] r : rows) {
        out.println(r[1].isEmpty() ? r[0] : String.format("%-" + width + "s%s", r[0], r[1]));
      }
      out.println();
      String free = "";
      if (root.getFileSystem() instanceof Mega65FileSystem card && root.toAbsolutePath().normalize().getNameCount() == 0) {
        Mega65FileStore store = card.fileStore();
        free = String.format(", volume '%s' %s free of %s", store.name(), humanSize(store.getUnallocatedSpace()),
            humanSize(store.getTotalSpace()));
      }
      out.printf("%d director%s, %d file%s, %s%s%s%n", top.dirs(), top.dirs() == 1 ? "y" : "ies", top.files(),
          top.files() == 1 ? "" : "s", humanSize(top.totalSize()),
          top.complete() ? "" : " (to level " + maxDepth + ")", free);
      return 0;
    }
  }

  /** Reads {@code p} (at {@code depth}, the top is 0) and, above {@code maxDepth}, its content. */
  private Node node(Path p, String name, int depth, int maxDepth) throws IOException {
    var at = Files.readAttributes(p, BasicFileAttributes.class);
    String date = TIME.format(at.lastModifiedTime().toInstant().atZone(ZoneId.systemDefault()));
    if (!at.isDirectory()) {
      boolean fragmented = p.getFileSystem() instanceof Mega65FileSystem
          && !Files.readAttributes(p, Mega65FileAttributes.class).isContiguous();
      return new Node(name, false, at.size(), date, fragmented, List.of(), at.size(), 1, 0, true);
    }
    if (depth >= maxDepth) {
      return new Node(name, true, 0, date, false, List.of(), 0, 0, 0, false);
    }
    List<Path> list;
    try (Stream<Path> s = Files.list(p)) {
      list = s.toList();
    }
    List<Node> children = new ArrayList<>();
    long total = 0;
    int files = 0;
    int dirs = 0;
    boolean complete = true;
    for (Path c : list) {
      Node n = node(c, c.getFileName().toString(), depth + 1, maxDepth);
      complete &= n.complete();
      children.add(n);
      total += n.totalSize();
      files += n.files();
      dirs += n.dirs() + (n.dir() ? 1 : 0);
    }
    children.sort(Comparator.comparing((Node n) -> !n.dir()).thenComparing(n -> n.name().toLowerCase(Locale.ROOT)));
    return new Node(name, true, 0, date, false, children, total, files, dirs, complete);
  }

  private static void treeRows(Node dir, String prefix, int depth, int maxDepth, boolean dirsOnly,
      List<String[]> rows) {
    List<Node> shown = dir.children().stream().filter(n -> n.dir() || !dirsOnly).toList();
    for (int i = 0; i < shown.size(); i++) {
      Node n = shown.get(i);
      boolean last = i == shown.size() - 1;
      String label = prefix + (last ? "└── " : "├── ") + n.name() + (n.dir() ? "/" : "");
      String info = n.dir() && !n.complete() ? ""
          : n.dir() ? humanSize(n.totalSize()) + " in " + n.files() + " file" + (n.files() == 1 ? "" : "s")
          : humanSize(n.size()) + "   " + n.date() + (n.fragmented() ? "   [fragmented]" : "");
      rows.add(new String[] {label, info});
      if (n.dir() && depth < maxDepth) {
        treeRows(n, prefix + (last ? "    " : "│   "), depth + 1, maxDepth, dirsOnly, rows);
      }
    }
  }

  /** 1234567 -> "1.2 MiB". */
  static String humanSize(long bytes) {
    if (bytes < 1024) {
      return bytes + " B";
    }
    String[] units = {"KiB", "MiB", "GiB", "TiB"};
    double v = bytes;
    int u = -1;
    while (v >= 1024 && u < units.length - 1) {
      v /= 1024;
      u++;
    }
    return String.format(Locale.ROOT, "%.1f %s", v, units[u]);
  }

  /** {@code cp [-rRnfpv] SOURCE... DEST} with GNU cp semantics; card paths are m65:/... */
  private int cp(List<String> a) throws IOException {
    String basic = longValue(a, "--basic=");
    boolean lower = a.remove("--lower");
    BasicLister.Dialect dialect = basic == null ? null : dialect(basic);
    if (lower && dialect == null) {
      throw new Failure("--lower goes with --basic=N (BASIC text in the lower case set)");
    }
    Set<Character> f = flags(a, "rRnfpv");
    boolean recursive = f.contains('r') || f.contains('R');
    if (dialect != null && recursive) {
      throw new Failure("--basic tokenizes files, not directories (no -r)");
    }
    if (a.size() < 2) {
      throw new Failure(a.isEmpty() ? "missing file operand" : "missing destination file operand after '"
          + a.getFirst() + "'");
    }
    boolean needCard = a.stream().anyMatch(M65fs::isCard);
    boolean writeCard = isCard(a.getLast());
    try (var fs = needCard ? openCard(!writeCard) : null;
        var images = disks(ImageWord.of(a.getLast()).isPresent())) {
      Path dst = resolve(fs, a.getLast(), false);
      boolean dstIsDir = Files.isDirectory(dst);
      List<String> sources = glob(fs, a.subList(0, a.size() - 1), false);
      if (sources.size() > 1 && !dstIsDir) {
        throw new Failure("target '" + a.getLast() + "' is not a directory");
      }
      if (!dstIsDir && a.getLast().endsWith("/") && !Files.exists(dst)) {
        throw new Failure("cannot create regular file '" + a.getLast() + "': Not a directory");
      }
      for (String s : sources) {
        if (s.equals("-")) {
          // standard input: zcat hdd.img.gz | m65.cp - m65:/HDD.IMG
          if (dstIsDir) {
            warn("'-' (standard input) needs a file name as target, not the directory '" + a.getLast() + "'");
          } else if (stdinUsed) {
            warn("'-' (standard input) can only be read once");
          } else {
            stdinUsed = true;
            if (dialect != null) {
              tokenizeInto("-", new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8),
                  programTarget(dst), dialect, lower, f);
            } else {
              copyStdin(dst, f);
            }
          }
          continue;
        }
        Path src = resolve(fs, s, false);
        if (!Files.exists(src)) {
          warn("cannot stat '" + s + "': No such file or directory");
          continue;
        }
        Path target = dstIsDir ? into(dst, src) : dst;
        if (Files.isDirectory(src)) {
          if (!recursive) {
            warn("-r not specified; omitting directory '" + s + "'");
            continue;
          }
          if (src.getFileSystem() == target.getFileSystem()
              && target.toAbsolutePath().normalize().startsWith(src.toAbsolutePath().normalize())) {
            warn("cannot copy a directory, '" + s + "', into itself, '" + where(target) + "'");
            continue;
          }
          copyDir(src, target, f);
        } else if (dialect != null) {
          tokenizeInto(s, Files.readString(src), dstIsDir ? target : programTarget(target), dialect, lower, f);
        } else {
          copyOne(src, target, f);
        }
      }
      return 0;
    }
  }

  /**
   * {@code cp --basic=N}: BASIC text tokenized into a program file at {@code target} (see
   * {@link BasicTokenizer}); a syntax error names the line and writes nothing.
   */
  private void tokenizeInto(String src, String text, Path target, BasicLister.Dialect dialect, boolean lower,
      Set<Character> f) throws IOException {
    byte[] prg;
    try {
      prg = BasicTokenizer.tokenize(text, dialect, lower ? Petscii.Charset.LOWER : Petscii.Charset.UPPER);
    } catch (BasicTokenizer.SyntaxException e) {
      warn(src + ": " + e.getMessage() + " (nothing written)");
      return;
    }
    if (Files.isDirectory(target)) {
      warn("cannot overwrite directory '" + where(target) + "' with non-directory");
      return;
    }
    if (Files.exists(target) && f.contains('n')) {
      return;
    }
    if (f.contains('v')) {
      out.println("'" + src + "' -> '" + where(target) + "' (tokenized, " + prg.length + " bytes)");
    }
    try {
      writeTarget(new java.io.ByteArrayInputStream(prg), target);
      if (target.getFileSystem() instanceof CbmFileSystem) {
        Files.setAttribute(target, "cbm:fileType", FileType.PRG);
      }
    } catch (FileSystemException | DiskFullException e) {
      warn(describe(e));
    }
  }

  /**
   * The target of a tokenized program: inside a disk image an explicit name loses a {@code .prg}
   * at its end (the result is a PRG file anyway); on the card and locally the name stays.
   */
  private static Path programTarget(Path target) {
    String name = target.getFileName() == null ? "" : target.getFileName().toString();
    if (target.getFileSystem() instanceof CbmFileSystem && name.length() > 4
        && name.toLowerCase(Locale.ROOT).endsWith(".prg")) {
      return target.resolveSibling(name.substring(0, name.length() - 4));
    }
    return target;
  }

  /** {@code --basic=N}: 2, 4, 35, 7 or 65. */
  private static BasicLister.Dialect dialect(String n) {
    return switch (n) {
      case "2" -> BasicLister.Dialect.BASIC_2;
      case "4" -> BasicLister.Dialect.BASIC_4;
      case "35" -> BasicLister.Dialect.BASIC_35;
      case "7" -> BasicLister.Dialect.BASIC_7;
      case "65" -> BasicLister.Dialect.BASIC_65;
      default -> throw new Failure("--basic=2 (C64), --basic=4 (PET), --basic=35 (C16, Plus/4), --basic=7 (C128) "
          + "or --basic=65 (MEGA65): " + n);
    };
  }

  /** Removes {@code PREFIXvalue} (e.g. {@code --basic=65}) from {@code a}; its value, or null. */
  private static String longValue(List<String> a, String prefix) {
    String value = null;
    for (var it = a.iterator(); it.hasNext(); ) {
      String s = it.next();
      if (s.startsWith(prefix)) {
        value = s.substring(prefix.length());
        it.remove();
      }
    }
    return value;
  }

  /** Copies one file; a failure is reported and the copy goes on with the next one, as cp does. */
  private void copyOne(Path src, Path target, Set<Character> f) throws IOException {
    try {
      copyFile(src, target, f);
    } catch (FileSystemException | DiskFullException e) {
      warn(describe(e));
    }
  }

  private void copyDir(Path src, Path target, Set<Character> f) throws IOException {
    if (Files.exists(target) && !Files.isDirectory(target)) {
      warn("cannot overwrite non-directory '" + where(target) + "' with directory '" + where(src) + "'");
      return;
    }
    if (!Files.exists(target)) {
      Files.createDirectory(target);
    }
    List<Path> children;
    try (Stream<Path> s = Files.list(src)) {
      children = s.toList();
    }
    for (Path c : children) {
      Path t = into(target, c);
      if (Files.isDirectory(c)) {
        copyDir(c, t, f);
      } else {
        copyOne(c, t, f);
      }
    }
    if (f.contains('p')) {
      Files.setLastModifiedTime(target, Files.getLastModifiedTime(src));
    }
  }

  private void copyFile(Path src, Path target, Set<Character> f) throws IOException {
    if (Files.isDirectory(target)) {
      warn("cannot overwrite directory '" + where(target) + "' with non-directory");
      return;
    }
    boolean exists = Files.exists(target);
    if (exists && f.contains('n')) {
      return;
    }
    if (exists && Files.isSameFile(src, target)) {
      warn("'" + where(src) + "' and '" + where(target) + "' are the same file");
      return;
    }
    copyFile(src, target, f, f.contains('v') ? "'" + where(src) + "' -> '" + where(target) + "'" : null);
  }

  /**
   * Standard input to {@code target}. On the card the content is collected on the PC first (it
   * is written contiguously, which needs the size), then written; progress shows that part.
   */
  private void copyStdin(Path target, Set<Character> f) throws IOException {
    if (Files.isDirectory(target)) {
      warn("cannot overwrite directory '" + where(target) + "' with non-directory");
      return;
    }
    if (Files.exists(target) && f.contains('n')) {
      return;
    }
    Mega65FileSystem to = target.getFileSystem() instanceof Mega65FileSystem m ? m : null;
    long w0 = to == null ? 0 : to.bytesWritten();
    var counted = new CountingInputStream(in);
    CopyLine progress = !f.contains('v') ? null : new CopyLine(out, "'-' -> '" + where(target) + "'", liveProgress(),
        () -> to == null ? 0 : to.bytesWritten() - w0,
        () -> to != null && counted.eof ? counted.count : 0);
    copying(progress, "-", "-", target, to, () -> writeTarget(counted, target));
  }

  /** Counts what it reads; {@code eof} once the end was reached. */
  private static final class CountingInputStream extends java.io.FilterInputStream {
    volatile long count;
    volatile boolean eof;

    CountingInputStream(InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      int b = super.read();
      if (b < 0) {
        eof = true;
      } else {
        count++;
      }
      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int n = super.read(b, off, len);
      if (n < 0) {
        eof = true;
      } else {
        count += n;
      }
      return n;
    }

    @Override
    public void close() {
      // standard input stays open
    }
  }

  /**
   * Writes everything from {@code src} to {@code target} and closes {@code src}. On the card a
   * write-on-close channel: the new content goes to free clusters before the old ones are freed,
   * so if it does not fit or the copy is interrupted the old file stays as it was (a generic copy
   * would delete it first).
   */
  private static void writeTarget(InputStream src, Path target) throws IOException {
    OpenOption[] opts = {StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE};
    try (src; OutputStream o = Files.newOutputStream(target, opts)) {
      src.transferTo(o);
    }
  }

  /** As above; {@code line} (if not null) is printed first, with progress while copying. */
  private void copyFile(Path src, Path target, Set<Character> f, String line) throws IOException {
    CopyLine progress = line == null ? null : copyLine(src, target, line);
    Mega65FileSystem card = target.getFileSystem() instanceof Mega65FileSystem m ? m
        : src.getFileSystem() instanceof Mega65FileSystem m ? m : null;
    if (card != null) {
      var moved = moved(src, target);
      long total = toMove(src, target);
      card.showStatus(prog + " " + src.getFileName(), () -> total <= 0 ? ""
          : Math.clamp(moved.getAsLong() * 100 / total, 0, 100) + "%");
    }
    copying(progress, src.toString(), where(src), target, card, () -> {
      writeTarget(Files.newInputStream(src), target);
      if (f.contains('p')) {
        Files.setLastModifiedTime(target, Files.getLastModifiedTime(src));
      }
    });
  }

  private interface Copy {
    void run() throws IOException;
  }

  /**
   * Runs a copy and ends its line ({@code progress}, may be null): plain when done,
   * {@code failed} on an error (reported after it), {@code interrupted} on Ctrl-C; without a
   * line an interruption is reported on stderr, so it never looks like it completed.
   */
  private void copying(CopyLine progress, String src, String srcShown, Path target, Mega65FileSystem card,
      Copy copy) throws IOException {
    String text = "'" + srcShown + "' -> '" + where(target) + "'";
    Runnable report = () -> {
      err.println(prog + ": interrupted: " + text + " not completed");
      err.flush();
    };
    if (progress == null) {
      Interruption.running(report);
    }
    boolean ok = false;
    try {
      copy.run();
      ok = true;
    } finally {
      Interruption.done(report);
      if (progress != null) {
        progress.close(ok ? "" : " failed");
      }
    }
  }

  /**
   * The {@code -v} line of a copy. Progress counts what really moves to and from the card (for a
   * card target that happens when the file is closed, not while the stream is written).
   */
  private CopyLine copyLine(Path src, Path target, String text) throws IOException {
    return new CopyLine(out, text, liveProgress(), moved(src, target), toMove(src, target));
  }

  /** The bytes a copy has moved from and to the card, counted from now. */
  private static java.util.function.LongSupplier moved(Path src, Path target) {
    Mega65FileSystem from = src.getFileSystem() instanceof Mega65FileSystem m ? m : null;
    Mega65FileSystem to = target.getFileSystem() instanceof Mega65FileSystem m ? m : null;
    long r0 = from == null ? 0 : from.bytesRead();
    long w0 = to == null ? 0 : to.bytesWritten();
    return () -> (from == null ? 0 : from.bytesRead() - r0) + (to == null ? 0 : to.bytesWritten() - w0);
  }

  /** The bytes it has to move. */
  private static long toMove(Path src, Path target) throws IOException {
    return Files.size(src) * ((src.getFileSystem() instanceof Mega65FileSystem ? 1 : 0)
        + (target.getFileSystem() instanceof Mega65FileSystem ? 1 : 0));
  }

  private boolean liveProgress() {
    return CopyLine.live(env, out);
  }

  /** {@code mv [-nfv] SOURCE... DEST} on the card, GNU mv semantics (overwrites by default). */
  private int mv(List<String> a) throws IOException {
    Set<Character> f = flags(a, "nfv");
    if (a.size() < 2) {
      throw new Failure(a.isEmpty() ? "missing file operand" : "missing destination file operand after '"
          + a.getFirst() + "'");
    }
    try (var fs = cardFor(a, false); var images = disks(true)) {
      Path dst = resolve(fs, a.getLast(), false);
      boolean dstIsDir = Files.isDirectory(dst);
      List<String> sources = glob(fs, a.subList(0, a.size() - 1), false);
      if (sources.size() > 1 && !dstIsDir) {
        throw new Failure("target '" + a.getLast() + "' is not a directory");
      }
      for (String s : sources) {
        Path src = resolve(fs, s, false);
        if (!Files.exists(src)) {
          warn("cannot stat '" + s + "': No such file or directory");
          continue;
        }
        Path target = dstIsDir ? into(dst, src) : dst;
        if (Files.exists(target) && !Files.isSameFile(src, target)) {
          if (f.contains('n')) {
            continue;
          }
          if (Files.isDirectory(target) && !Files.isDirectory(src)) {
            warn("cannot overwrite directory '" + where(target) + "' with non-directory");
            continue;
          }
          Files.move(src, target, StandardCopyOption.REPLACE_EXISTING);
        } else {
          Files.move(src, target);
        }
        if (f.contains('v')) {
          out.println("renamed '" + where(src) + "' -> '" + where(target) + "'");
        }
      }
      return 0;
    }
  }

  /** Default of {@code m65.dsplit -m}: well below the C64 core's limit (about 300 to 600 entries). */
  static final int SPLIT_MAX = 250;

  /**
   * {@code dsplit [-rv] [-m MAX] [--dry-run] DIR...}: moves the files of each DIR with more than
   * MAX files into subdirectories by name ({@link Splitter}); with {@code -r} also every
   * directory below. Subdirectories that are there already stay. Only directory entries change
   * (one session), so it is quick. DIR is on the card ({@code m65:/DIR} or {@code /DIR}), or
   * local if a local directory of that name exists (no MEGA65 needed then).
   */
  private int dsplit(List<String> a) throws IOException {
    boolean dry = a.remove("--dry-run");
    String m = option(a, "-m");
    int max;
    try {
      max = m == null ? SPLIT_MAX : Integer.parseInt(m);
    } catch (NumberFormatException e) {
      throw new Failure("-m needs a number: '" + m + "'");
    }
    if (max < 2) {
      throw new Failure("-m needs 2 or more");
    }
    Set<Character> f = flags(a, "rv");
    if (a.isEmpty()) {
      throw new Failure("missing directory operand");
    }
    try (var fs = cardFor(a, dry)) {
      // all directories to look at first: the new subdirectories are not split again
      List<Path> dirs = new ArrayList<>();
      for (String d : a) {
        Path dir = isCard(d) ? fs.getPath(cardPath(d)) : Path.of(d);
        if (!Files.isDirectory(dir)) {
          warn("'" + d + "': " + (Files.exists(dir) ? "Not a directory" : "No such file or directory"));
          continue;
        }
        if (f.contains('r')) {
          addDirectories(dir, dirs);
        } else {
          dirs.add(dir);
        }
      }
      int split = 0;
      for (Path dir : dirs) {
        List<Path> entries;
        try (Stream<Path> l = Files.list(dir)) {
          entries = l.toList();
        }
        List<String> files = new ArrayList<>();
        Set<String> taken = new HashSet<>();
        for (Path e : entries) {
          String n = name(e);
          taken.add(n.toLowerCase(Locale.ROOT));
          if (Files.isRegularFile(e)) {
            files.add(n);
          }
        }
        if (files.size() <= max) {
          if (!f.contains('r')) {
            out.println(shown(dir) + ": " + files.size() + " files, nothing to split");
          }
          continue;
        }
        List<Splitter.Group> plan = Splitter.plan(files, max);
        for (Splitter.Group g : plan) {
          if (taken.contains(g.name().toLowerCase(Locale.ROOT))) {
            throw new Failure("'" + shown(dir.resolve(g.name())) + "' exists already; nothing moved in "
                + shown(dir));
          }
        }
        out.println(shown(dir) + ": " + files.size() + " files into " + plan.size() + " directories"
            + (dry ? " (dry run, nothing changed)" : ""));
        for (Splitter.Group g : plan) {
          out.printf("  %-8s %4d files  (%s ... %s)%n", g.name(), g.files().size(), g.files().getFirst(),
              g.files().getLast());
        }
        if (!dry) {
          splitInto(dir, plan, f.contains('v'));
        }
        split++;
      }
      if (f.contains('r') && split == 0) {
        out.println("no directory with more than " + max + " files");
      }
      return 0;
    }
  }

  /**
   * {@code dir} and every directory below it (with Files.list: Files.walk reads the attributes of
   * every entry in a way that takes minutes on a large card).
   */
  private static void addDirectories(Path dir, List<Path> dirs) throws IOException {
    dirs.add(dir);
    List<Path> children;
    try (Stream<Path> l = Files.list(dir)) {
      children = l.toList();
    }
    for (Path c : children) {
      if (Files.isDirectory(c)) {
        addDirectories(c, dirs);
      }
    }
  }

  /** {@code m65:/DIR} on the card, the absolute path for a local one (in an image: the image so). */
  private String shown(Path p) {
    return where(p.isAbsolute() ? p : p.toAbsolutePath().normalize());
  }

  /** Creates the plan's subdirectories and moves the files; Ctrl-C says how far it got. */
  private void splitInto(Path dir, List<Splitter.Group> plan, boolean verbose) throws IOException {
    Mega65FileSystem card = dir.getFileSystem() instanceof Mega65FileSystem m ? m : null;
    int total = plan.stream().mapToInt(g -> g.files().size()).sum();
    int[] moved = {0};
    Runnable report = () -> {
      err.println(prog + ": interrupted in " + shown(dir) + " after " + moved[0] + " of " + total
          + " files; the others are still in it");
      err.flush();
    };
    Interruption.running(report);
    try {
      for (Splitter.Group g : plan) {
        Path sub = dir.resolve(g.name());
        Files.createDirectory(sub);
        for (String n : g.files()) {
          Files.move(dir.resolve(n), sub.resolve(n));
          moved[0]++;
          if (verbose) {
            out.println("renamed '" + where(dir.resolve(n)) + "' -> '" + where(sub.resolve(n)) + "'");
          }
        }
      }
    } finally {
      Interruption.done(report);
    }
  }

  private int rm(List<String> a) throws IOException {
    Set<Character> f = flags(a, "rRfv");
    boolean recursive = f.contains('r') || f.contains('R');
    if (a.isEmpty()) {
      if (f.contains('f')) {
        return 0;
      }
      throw new Failure("missing operand");
    }
    try (var fs = cardFor(a, false); var images = disks(true)) {
      for (String s : glob(fs, a, false)) {
        Path p = resolve(fs, s, false);
        if (p.toAbsolutePath().normalize().getNameCount() == 0) {
          warn("it is dangerous to operate recursively on '/'; refusing");
          continue;
        }
        if (!Files.exists(p)) {
          if (!f.contains('f')) {
            warn("cannot remove '" + s + "': No such file or directory");
          }
          continue;
        }
        if (Files.isDirectory(p)) {
          if (!recursive) {
            warn("cannot remove '" + s + "': Is a directory");
            continue;
          }
          List<Path> all;
          try (Stream<Path> w = Files.walk(p)) {
            all = w.sorted(Comparator.reverseOrder()).toList();
          }
          for (Path q : all) {
            Files.delete(q);
            if (f.contains('v')) {
              out.println("removed '" + where(q) + "'");
            }
          }
        } else {
          Files.delete(p);
          if (f.contains('v')) {
            out.println("removed '" + where(p) + "'");
          }
        }
      }
      return 0;
    }
  }

  /** {@code -s BLOCKS}: a D81 subdirectory's size, in whole tracks of 40 blocks (at least 3). */
  private static FileAttribute<Integer> subdirectoryTracks(String blocks) {
    int n;
    try {
      n = Integer.parseInt(blocks);
    } catch (NumberFormatException e) {
      throw new Failure("-s needs a number of blocks: '" + blocks + "'");
    }
    int tracks = Math.max(3, (n + 39) / 40);
    return new FileAttribute<>() {
      @Override
      public String name() {
        return "cbm:tracks";
      }

      @Override
      public Integer value() {
        return tracks;
      }
    };
  }

  private int mkdir(List<String> a) throws IOException {
    String size = option(a, "-s");
    Set<Character> f = flags(a, "pv");
    FileAttribute<?>[] attrs = size == null ? new FileAttribute<?>[0] : new FileAttribute<?>[] {subdirectoryTracks(size)};
    if (a.isEmpty()) {
      throw new Failure("missing operand");
    }
    try (var fs = cardFor(a, false); var images = disks(true)) {
      for (String s : a) {
        Path p = resolve(fs, s, false);
        if (size != null && !(p.getFileSystem() instanceof CbmFileSystem)) {
          throw new Failure("-s (the size) is for subdirectories in D81 images: m65:/x.d81:/DIR");
        }
        try {
          if (f.contains('p')) {
            Files.createDirectories(p, attrs);
          } else {
            Files.createDirectory(p, attrs);
          }
          if (f.contains('v')) {
            out.println("created directory '" + where(p) + "'");
          }
        } catch (FileAlreadyExistsException e) {
          warn("cannot create directory '" + s + "': File exists");
        } catch (NoSuchFileException e) {
          warn("cannot create directory '" + s + "': No such file or directory");
        } catch (FileSystemException e) {
          warn("cannot create directory '" + s + "': " + e.getReason()); // e.g. a D64 has no directories
        }
      }
      return 0;
    }
  }

  /**
   * What {@code cat} does with a file: the bytes as stored, PETSCII text ({@code -p} /
   * {@code --petscii=lower}: lower/upper case set; {@code -P} / {@code --petscii=upper}: upper
   * case/graphics set), or a BASIC listing ({@code -b} / {@code --basic[=2|7|65]}; the dialect by
   * default from the load address; LIST-style capitals unless {@code -p}).
   *
   * @param charset the character set, or null for the bytes as stored
   * @param dialect the BASIC dialect, or null for automatic (only with {@code basic})
   */
  private record CatOptions(Petscii.Charset charset, boolean basic, BasicLister.Dialect dialect) {}

  private CatOptions catOptions(List<String> a) {
    Petscii.Charset set = null;
    boolean basic = false;
    BasicLister.Dialect dialect = null;
    for (var it = a.iterator(); it.hasNext(); ) {
      String s = it.next();
      if (s.equals("--")) {
        break;
      }
      if (s.startsWith("--petscii")) {
        set = switch (s) {
          case "--petscii=lower" -> Petscii.Charset.LOWER;
          case "--petscii=upper" -> Petscii.Charset.UPPER;
          default -> throw new Failure("'" + s + "': use --petscii=lower (-p, lower/upper case text) or "
              + "--petscii=upper (-P, upper case/graphics)");
        };
        it.remove();
      } else if (s.startsWith("--basic")) {
        basic = true;
        dialect = switch (s) {
          case "--basic" -> null;
          case "--basic=2" -> BasicLister.Dialect.BASIC_2;
          case "--basic=4" -> BasicLister.Dialect.BASIC_4;
          case "--basic=35" -> BasicLister.Dialect.BASIC_35;
          case "--basic=7" -> BasicLister.Dialect.BASIC_7;
          case "--basic=65" -> BasicLister.Dialect.BASIC_65;
          default -> throw new Failure("'" + s + "': use --basic (dialect from the load address) or "
              + "--basic=2 (C64), --basic=4 (PET), --basic=35 (C16, Plus/4), --basic=7 (C128), --basic=65 (MEGA65)");
        };
        it.remove();
      }
    }
    Set<Character> f = flags(a, "pPb");
    if (f.contains('p') && f.contains('P')) {
      throw new Failure("-p and -P exclude each other (lower/upper case or upper case/graphics)");
    }
    if (f.contains('p')) {
      set = Petscii.Charset.LOWER;
    } else if (f.contains('P')) {
      set = Petscii.Charset.UPPER;
    }
    basic |= f.contains('b');
    return new CatOptions(basic && set == null ? Petscii.Charset.UPPER : set, basic, dialect);
  }

  /**
   * {@code touch [-n DISKNAME] [-i ID] FILE...}: like touch(1), on the card ({@code m65:/PATH}) or
   * here. An existing file gets the current time; a new one is created empty, except that a new
   * {@code *.d64}, {@code *.d71}, {@code *.d81}, {@code *.d80} or {@code *.d82} becomes an empty disk image (disk name
   * "NEW DISK", ID "00", or -n/-i).
   */
  private int touch(List<String> a) throws IOException {
    String name = option(a, "-n");
    String id = option(a, "-i");
    flags(a, "");
    if (a.isEmpty()) {
      throw new Failure("missing file operand");
    }
    byte[] diskName = name == null ? EmptyImage.DEFAULT_NAME : petscii(name, "disk name");
    byte[] diskId = id == null ? EmptyImage.DEFAULT_ID : petscii(id, "disk ID");
    if (diskName.length > 16) {
      throw new Failure("a disk name has at most 16 characters: '" + name + "'");
    }
    if (diskId.length != 2) {
      throw new Failure("a disk ID has 2 characters: '" + id + "'");
    }
    boolean needCard = a.stream().anyMatch(M65fs::isCard);
    try (var fs = needCard ? openCard(false) : null; var images = disks(true)) {
      for (String s : a) {
        Path p = resolve(fs, s, false);
        if (Files.exists(p)) {
          Files.setLastModifiedTime(p, FileTime.from(Instant.now()));
          continue;
        }
        var format = EmptyImage.formatFor(p.getFileName().toString());
        if (format.isPresent()) {
          Files.write(p, EmptyImage.create(format.get(), diskName, diskId), StandardOpenOption.CREATE_NEW,
              StandardOpenOption.WRITE);
        } else {
          Files.createFile(p);
        }
      }
      return 0;
    }
  }

  /** A disk name or ID as the drive stores it (typed {@code games} is stored as {@code GAMES}, see Petscii). */
  private static byte[] petscii(String text, String what) {
    return Petscii.fromName(text, Petscii.Charset.LOWER)
        .orElseThrow(() -> new Failure("the " + what + " '" + text + "' has characters PETSCII doesn't have"));
  }

  private int cat(List<String> a) throws IOException {
    colourOption(a);
    CatOptions options = catOptions(a);
    if (a.isEmpty()) {
      throw new Failure("missing operand");
    }
    try (var fs = cardFor(a, true); var images = disks(false)) {
      for (String s : glob(fs, a, false)) {
        Path p = resolve(fs, s, false);
        if (Files.isDirectory(p)) {
          warn(s + ": Is a directory");
        } else if (!Files.exists(p)) {
          warn(s + ": No such file or directory");
        } else {
          if (options.basic()) {
            listBasic(s, Files.readAllBytes(p), options);
          } else if (options.charset() != null) {
            try (InputStream in = Files.newInputStream(p)) {
              if (colour) {
                Petscii.copyAnsi(in, out, options.charset());
              } else {
                Petscii.copy(in, out, options.charset());
              }
            }
          } else {
            Files.copy(p, out);
          }
        }
      }
      out.flush();
      return 0;
    }
  }

  /** {@code cat -b}: the listing of a BASIC program, or a warning if {@code prg} is none. */
  private void listBasic(String name, byte[] prg, CatOptions options) {
    int load = prg.length < 2 ? -1 : (prg[0] & 0xff) | (prg[1] & 0xff) << 8;
    var dialect = Optional.ofNullable(options.dialect()).or(() -> BasicLister.Dialect.forLoadAddress(load));
    if (dialect.isEmpty()) {
      warn(name + ": load address $" + Integer.toHexString(load) + " is no BASIC start ($0801 C64, $0401 PET,"
          + " $1001 C16/Plus/4, $1c01 C128, $2001 MEGA65); --basic=2, =4, =35, =7 or =65 lists it anyway");
      return;
    }
    try {
      BasicLister.list(prg, dialect.get(), options.charset()).forEach(out::println);
    } catch (BasicLister.NotBasicException e) {
      warn(name + ": not a BASIC program: " + e.getMessage());
    }
  }

  private int stat(List<String> a) throws IOException {
    colourOption(a);
    flags(a, "");
    if (a.isEmpty()) {
      throw new Failure("missing operand");
    }
    try (var fs = cardFor(a, true); var images = disks(false)) {
      for (String s : glob(fs, a, false)) {
        Path p0 = resolve(fs, s, false);
        if (!Files.exists(p0)) {
          warn("cannot stat '" + s + "': No such file or directory");
          continue;
        }
        Path p = p0.toRealPath();
        if (p.getFileSystem() instanceof CbmFileSystem disk) {
          statInImage(disk, p);
          continue;
        }
        if (!(p.getFileSystem() instanceof Mega65FileSystem)) {
          var basic = Files.readAttributes(p, BasicFileAttributes.class);
          out.println("  File: " + where(p));
          out.println("  Type: " + (basic.isDirectory() ? "directory" : basic.isRegularFile() ? "regular file" : "other"));
          out.println("  Size: " + basic.size());
          out.println("Modify: " + basic.lastModifiedTime());
          continue;
        }
        var at = Files.readAttributes(p, Mega65FileAttributes.class);
        out.println("  File: " + where(p));
        out.println("  Type: " + (at.isDirectory() ? "directory" : "regular file"));
        out.println("  Size: " + at.size());
        out.println("Modify: " + at.lastModifiedTime());
        out.println("Create: " + at.creationTime());
        out.println(" Short: " + at.shortName());
        out.println(" Attrs: " + String.join(" ", attrs(at)));
        out.println("Contig: " + (at.isContiguous() ? "yes" : "no (fragmented)"));
        out.println("Sector: " + at.startSector());
      }
      return 0;
    }
  }

  /** {@code stat} of a file (or D81 subdirectory) inside a disk image. */
  private void statInImage(CbmFileSystem disk, Path p) throws IOException {
    var at = Files.readAttributes(p, CbmFileAttributes.class);
    out.println("  File: " + shown(where(p)));
    out.println("  Disk: " + disk.volume().format().name() + " \"" + shown(disk.diskName()) + "\"");
    String type = at.fileType() != null ? at.fileType() + (at.isDirectory() ? " (subdirectory)" : "")
        : at.isDirectory() ? "directory" : "disk header (name, ID, DOS type; written to change them)";
    out.println("  Type: " + type
        + (at.isLocked() ? ", locked" : "") + (at.isClosed() ? "" : ", not closed (splat)"));
    out.println("  Size: " + at.size());
    out.println("Blocks: " + at.blocks());
    if (at.start() != null) {
      out.println(" Start: " + at.start());
    }
  }

  private static List<String> attrs(Mega65FileAttributes at) {
    List<String> l = new ArrayList<>();
    if (at.isReadOnly()) {
      l.add("read-only");
    }
    if (at.isHidden()) {
      l.add("hidden");
    }
    if (at.isSystem()) {
      l.add("system");
    }
    if (at.isArchive()) {
      l.add("archive");
    }
    return l.isEmpty() ? List.of("-") : l;
  }

  private int df(List<String> a) throws IOException {
    colourOption(a);
    boolean contiguous = a.remove("--contiguous");
    flags(a, "h");
    if (!a.isEmpty()) {
      if (contiguous) {
        throw new Failure("--contiguous is for the card, not for disk images");
      }
      return dfImages(a);
    }
    try (var fs = openCard(true)) {
      Mega65FileStore store = fs.fileStore();
      long total = store.getTotalSpace();
      long free = store.getUnallocatedSpace();
      out.printf("Volume        Size     Used    Avail%n%-11s %6d M %6d M %6d M%n", store.name(),
          total >> 20, (total - free) >> 20, free >> 20);
      if (contiguous) {
        out.printf("largest contiguous free space: %d M%n", store.getLargestContiguousSpace() >> 20);
      }
      return 0;
    }
  }

  /**
   * {@code m65.df IMAGE...}: a line per disk image, as {@code DIR} shows its header and blocks
   * free, lined up (a disk name has at most 16 characters):
   * {@code community disk 1  | 20 | 2a       28 blocks free   m65:/c64/a.d64}. Reads the header and
   * the BAM only (a few sectors per image). A PC disk image ({@code hdd.img}), a folder in one or
   * on the card: its volume's size, used and free space, as {@code m65.df} shows the card's.
   */
  private int dfImages(List<String> a) throws IOException {
    try (var fs = cardFor(a, true); var images = disks(false)) {
      for (String s : glob(fs, a, false)) {
        Path p;
        try {
          p = resolve(fs, s, false);
          if (Files.isRegularFile(p) && ImageWord.of(s + ":/").filter(ImageWord::fat).isPresent()) {
            p = resolve(fs, s + ":/", false);  // a PC disk image: its volume
          }
        } catch (Failure e) {
          warn(e.getMessage());
          continue;
        }
        if (Files.isDirectory(p) && p.getFileSystem() instanceof Mega65FileSystem volume) {
          dfVolume(volume.fileStore(), s);
        } else if (Files.isDirectory(p)) {
          warn(s + ": Is a directory");
        } else if (!Files.exists(p)) {
          warn(s + ": No such file or directory");
        } else {
          try (var v = io.github.paw.m65fs.cbm.CbmVolume.open(Files.newByteChannel(p))) {
            out.printf("%s  | %s | %s  %7d blocks free   %s%n",
                padded(header(v.diskName()), 16), padded(header(v.diskId()), 2), padded(header(v.dosType()), 2),
                v.blocksFree(), shown(s));
          } catch (IOException e) {
            warn(s + ": " + describe(e));
          }
        }
      }
      out.flush();
      return 0;
    }
  }

  /** One FAT volume's line (the card's or a PC disk image's), its header before the first. */
  private void dfVolume(Mega65FileStore store, String where) throws IOException {
    long total = store.getTotalSpace();
    long free = store.getUnallocatedSpace();
    if (!dfHeader) {
      out.printf("Volume        Type     Size     Used    Avail%n");
      dfHeader = true;
    }
    out.printf("%-12s  %-5s %8s %8s %8s   %s%n", store.name().isEmpty() ? "-" : store.name(), store.type(),
        size(total), size(total - free), size(free), shown(where));
  }

  private boolean dfHeader;

  /** A size for df: K below 10 MB (a floppy), else M. */
  private static String size(long bytes) {
    return bytes < 10L << 20 ? (bytes >> 10) + " K" : (bytes >> 20) + " M";
  }

  /** A header field (disk name, ID, DOS type) as shown: with {@link #colour} in ANSI colours. */
  private String header(byte[] field) {
    return colour ? Petscii.toAnsi(field, Petscii.Charset.LOWER) : Petscii.toName(field, Petscii.Charset.LOWER);
  }

  private int defrag(List<String> a) {
    List<String> args = new ArrayList<>();
    for (String arg : a) { // the directory is on the card: m65:/DIR
      if (arg.startsWith("-")) {
        args.add(arg);
      } else if (isCard(arg)) {
        args.add(cardPath(arg).isEmpty() ? "." : cardPath(arg));
      } else {
        err.println(prog + ": defragmenting works on the card: m65:" + arg + " (plain paths are on this computer)");
        return 2;
      }
    }
    String image = env.get("M65_IMAGE");
    if (image != null && !image.isBlank()) {
      args.addAll(0, List.of("--image", image));
    } else {
      try {
        args.addAll(0, List.of("--target", machine()));
      } catch (IOException e) {
        err.println(prog + ": " + describe(e));
        return 2;
      }
    }
    return Defrag.run(args.toArray(String[]::new), out, err, env);
  }

  // ------------------------------------------------------------------ machine commands

  /** {@code m65.boot SLOT}: the core in a flash slot. */
  private int boot(List<String> a) throws IOException {
    boolean listen = !a.remove("--no-listen");
    if (a.size() == 1 && !a.getFirst().matches("[0-9]") && a.stream().noneMatch(w -> w.startsWith("-"))
        || a.stream().anyMatch(M65fs::isDisk)) {
      throw new Failure("m65.boot starts the core in a flash slot (m65.boot 1); a disk is started with m65.run "
          + a.stream().filter(M65fs::isDisk).findFirst().orElse("IMAGE.d81"));
    }
    if (a.size() != 1 || !a.getFirst().matches("[0-9]")) {
      throw new Failure("usage: " + usageOf("boot"));
    }
    requireMachine();
    Target target = target();
    CoreSlot core;
    try (var s = HyppoSession.connect(target)) {     // no file system
      core = bootCore(s, Integer.parseInt(a.getFirst()));
    }
    return listen ? backOnline(target, core) : 0;
  }

  private CoreSlot bootCore(HyppoSession s, int slot) throws IOException {
    CoreSlot core = s.bootCore(slot);
    out.println("booting slot " + slot + ": " + core.name() + " " + core.version());
    return core;
  }

  /** Until the core has started and BASIC is there; a trigger before that may hang the MEGA65. */
  private static final long CORE_START_MS = 6000;

  /** After a core was booted: waits for it and switches remote mode on, which the boot ended. */
  private int backOnline(Target target, CoreSlot core) throws IOException {
    sleep(CORE_START_MS);
    if (RemoteMode.switchOn(target, 4) != RemoteMode.Result.OFF) {
      online();
      return 0;
    }
    if (!core.name().startsWith("MEGA65")) {         // a C64, an Amiga ...: no remote mode
      out.println("not online (remote mode is for MEGA65 cores)");
      return 0;
    }
    throw new Failure("the MEGA65 is not back online (" + LISTEN_HINT + ")");
  }

  private static final String LISTEN_HINT = "DIP switch 2 on? else press SHIFT+£ on the MEGA65 itself";

  /**
   * Remote mode is on: finds the MEGA65 (its address may be new). No trigger to see whether it
   * answers: on a core without the run-and-continue trap that replaces the running program.
   */
  private void online() throws IOException {
    Mega65Finder.discoverAndRemember(env);
    out.println("online");
  }

  /** {@code m65.listen}: remote mode on (SHIFT+£), if it is off. */
  private int listen(List<String> a) throws IOException {
    noOperands(a);
    requireMachine();
    Target target = Target.parse(Mega65Finder.known(env).orElseThrow(() -> new Failure(
        "no MEGA65 known yet: press SHIFT+£ on it, then m65.discover")));
    if (RemoteMode.switchOn(target, 3) == RemoteMode.Result.OFF) {
      throw new Failure("the MEGA65 doesn't switch remote mode on (" + LISTEN_HINT + ")");
    }
    online();
    return 0;
  }

  private static void sleep(long millis) throws IOException {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new java.io.InterruptedIOException("Interrupted");
    }
  }

  /** Whether {@code word} is a D81 image, or a program in one: what m65.run boots. */
  static boolean isDisk(String word) {
    String image = ImageWord.of(word).map(ImageWord::image).orElse(word);
    return !word.startsWith("-") && image.toLowerCase(Locale.ROOT).endsWith(".d81");
  }

  /** Whether the operand of m65.run (not the value of an option) is a disk. */
  private static boolean runsDisk(List<String> a) {
    for (int i = 0; i < a.size(); i++) {
      if (isDisk(a.get(i)) && (i == 0 || !RUN_VALUE_OPTIONS.contains(a.get(i - 1)))) {
        return true;
      }
    }
    return false;
  }

  private static final Set<String> RUN_VALUE_OPTIONS = Set.of("--mount", "--mode", "--jump", "-i", "--immediate");

  /** {@code m65.run IMAGE.d81[:/PROGRAM]}: mounts the image, resets and runs a program on it. */
  private int runDisk(List<String> a) throws IOException {
    for (String w : a) {
      if (w.startsWith("-") && !w.equals("--reset") && !w.equals("--mode") && !w.startsWith("--mode=")) {
        throw new Failure("'" + w + "' doesn't work with a disk image (only --reset and --mode do)");
      }
    }
    boolean reset = a.remove("--reset");
    MachineMode mode = mode(a, null);
    String source = oneOperand(a, "IMAGE.d81");
    byte[] program = null; // IMAGE.d81:/NAME: start that program instead of the first one
    var inImage = ImageWord.of(source);
    if (inImage.isPresent()) {
      String name = inImage.get().inner().replaceFirst("^/+", "").replaceFirst("_[pP]$", "");
      if (name.isEmpty() || name.contains("/")) {
        throw new Failure("'" + source + "': name the program in the image's root, e.g. m65:/GAME.D81:/intro");
      }
      program = petscii(name, "program name");
      source = inImage.get().image();
    }
    String cardSource = isCard(source) ? cardPath(source) : null;
    Path local = cardSource == null ? Path.of(source) : null;
    if (local != null && !Files.isRegularFile(local)) {
      throw new Failure("'" + source + "': No such file (card images are written m65:/NAME.D81)");
    }
    try (var fs = openCard(false)) {
      Path onCard;
      if (local != null) {
        onCard = imageToCard(fs, local);
      } else {
        onCard = fs.getPath(cardSource);
      }
      Path image = onCard;
      byte[] name = program;
      var boot = reset ? fs.closeAndBoot(image, mode, name) : atReady(() -> fs.closeAndBootAtReady(image, mode, name));
      out.println("booting " + where(onCard.toAbsolutePath().normalize()) + ": \"" + boot.programName() + "\" in "
          + boot.mode() + " mode" + (reset ? "" : ", without a reset"));
      return 0;
    }
  }

  private int runPrg(List<String> a) throws IOException {
    if (runsDisk(a)) {
      return runDisk(a);
    }
    boolean reset = a.remove("--reset");      // else: BASIC must wait at READY (AtReady)
    var options = Mega65Launcher.Options.defaults();
    List<String> immediate = immediateLines(a);  // -i: typed after the reset instead of RUN
    String mount = option(a, "--mount");
    // a local image is copied to the card root first, as for a disk (the MEGA65 attaches files
    // on its card only)
    Path localMount = mount == null || isCard(mount) ? null : Path.of(mount);
    if (localMount != null && !Files.isRegularFile(localMount)) {
      throw new Failure("'" + mount + "': No such file (an image on the card: --mount m65:/DIR/IMAGE)");
    }
    String jump = option(a, "--jump");
    if (jump != null) {
      options = options.withJump(Integer.parseInt(jump.replaceFirst("^(\\$|0x)", ""), 16));
    }
    MachineMode mode = mode(a, null);  // null: by the load address (with --jump: no reset)
    if (jump != null) {
      options = options.withMode(mode);
    }
    if (a.remove("--no-run")) {
      if (immediate != null) {
        throw new Failure("-i types its lines instead of RUN: not with --no-run");
      }
      options = options.withRun(false);
    }
    if (immediate != null && (jump != null || mode == MachineMode.C64)) {
      throw new Failure("-i types its lines in MEGA65 mode: not with --jump or --mode c64");
    }
    if (a.remove("--no-tail")) {
      if (immediate != null && reset) {
        throw new Failure("-i comes with the network printer (its code types the lines): not with --no-tail");
      }
      options = options.withNetprint(false);
    }
    Integer ticks = ticksOption(a);
    if (a.remove("--mirror") || ticks != null) {
      if (!options.netprint()) {
        throw new Failure("--mirror comes with the network printer: not with --no-tail");
      }
      options = options.withMirror(ticks != null ? ticks : Mirror.DEFAULT_TICKS);
    }
    String basic = longValue(a, "--basic=");                // as m65.cat and m65.cp take it
    boolean lower = a.remove("--lower");
    options = options.withVideo(video(a));
    if (!reset) {
      // what only the reset does
      String needs = options.video() != Video.UNCHANGED
          ? "--pal and --ntsc" : jump != null && mode != null ? "--jump with --mode" : null;
      if (needs != null) {
        throw new Failure(needs + " needs a reset: m65.run --reset ...");
      }
    }
    if (immediate != null) {
      if (a.size() > 1 || a.size() == 1 && a.getFirst().startsWith("-")) {
        oneOperand(a, "FILE");  // fails: before standard input is read
      }
      if (a.size() == 1 && (isCard(a.getFirst()) || !Files.isRegularFile(Path.of(a.getFirst())))) {
        throw new Failure("'" + a.getFirst() + "': No such file on this computer (m65.run loads a program from "
            + "this computer)");
      }
      immediate = readImmediate(immediate);
      try {
        byte[] keys = BasicTokenizer.keys(immediate, BasicLister.Dialect.BASIC_65,
            lower ? Petscii.Charset.LOWER : Petscii.Charset.UPPER);
        if (reset && keys.length > Mirror.MAX_KEYS) {   // the reset's typer keeps them in colour RAM
          throw new Failure("-i: " + keys.length + " characters to type, at most " + Mirror.MAX_KEYS
              + " with --reset");
        }
        options = options.withKeys(keys);
      } catch (BasicTokenizer.SyntaxException e) {
        throw new Failure("-i: " + e.getMessage());
      }
    }
    if (a.isEmpty() && (immediate != null || options.mirror() > 0)) {
      // no program: a reset into MEGA65 mode (BASIC at READY), then the lines, with the mirror
      if (basic != null) {
        throw new Failure("--basic is for .bas files (program text)");
      }
      if (jump != null || mode == MachineMode.C64) {
        throw new Failure("without a program m65.run resets into MEGA65 mode: not with --jump or --mode c64");
      }
      requireMachine();
      if (!reset) {
        var o = options;
        if (mount == null) {
          atReady(() -> Mega65Launcher.runAtReady(target(), null, o));
        } else {
          try (var fs = openCard(localMount == null)) {
            Path image = mountImage(fs, localMount, mount);
            atReady(() -> fs.closeAndRunAtReady(null, o, image));
          }
        }
        out.println((immediate != null ? "typed " + typed(immediate) : "BASIC at READY")
            + (options.mirror() > 0 ? ", screen mirror on" : "") + ", without a reset");
        return 0;
      }
      if (mount == null) {
        Mega65Launcher.runPrg(target(), null, options);
      } else {
        try (var fs = openCard(localMount == null)) {
          fs.closeAndRun(null, options, mountImage(fs, localMount, mount));
        }
      }
      out.println("reset into MEGA65 mode" + (immediate != null ? ", typing " + typed(immediate) : "")
          + (options.mirror() > 0 ? ", screen mirror on" : ""));
      return 0;
    }
    String file = oneOperand(a, "FILE.prg");
    if (isCard(file) || !Files.exists(Path.of(file))) {
      // m65.run takes a program file on this computer (--mount gives it a data disk, not a program)
      throw new Failure((isCard(file) ? "'" + file + "' is on the card" : "'" + file + "': No such file on this computer")
          + ": m65.run loads a program from this computer; a program in a D81 on the card: m65.run "
          + "m65:/DIR/IMAGE.D81:/PROGRAM");
    }
    byte[] prg;
    if (file.toLowerCase(Locale.ROOT).endsWith(".bas")) {
      // program text: tokenized here, BASIC 65 at $2001 (MEGA65 mode) or C64 BASIC at $0801
      var dialect = switch (basic == null ? "65" : basic) {
        case "65" -> BasicLister.Dialect.BASIC_65;
        case "2" -> BasicLister.Dialect.BASIC_2;
        default -> throw new Failure("--basic=2 (C64 mode) or --basic=65 (MEGA65 mode) for a .bas file to run");
      };
      try {
        prg = BasicTokenizer.tokenize(Files.readString(Path.of(file)), dialect,
            lower ? Petscii.Charset.LOWER : Petscii.Charset.UPPER);
      } catch (BasicTokenizer.SyntaxException e) {
        throw new Failure(file + ": " + e.getMessage());
      }
    } else {
      if (basic != null || lower && immediate == null) {
        throw new Failure("--basic and --lower are for .bas files (program text) and -i");
      }
      prg = Files.readAllBytes(Path.of(file));
    }
    String moved = "";
    if (jump == null) {  // before anything goes to the MEGA65
      int load = prg.length < 2 ? -1 : (prg[0] & 0xff) | (prg[1] & 0xff) << 8;
      prg = runnable(file, prg, mode);
      int now = (prg[0] & 0xff) | (prg[1] & 0xff) << 8;
      moved = now == load ? "" : String.format(" (moved from $%04X to $%04X, as LOAD does)", load, now);
      if (immediate != null && now != 0x2001) {
        throw new Failure("-i types its lines in MEGA65 mode: '" + file + "' is a C64 mode program ($0801)");
      }
      if (options.mirror() > 0 && now != 0x2001) {
        throw new Failure("--mirror sends BASIC 65's screen: '" + file + "' is a C64 mode program ($0801)");
      }
    }
    requireMachine();
    MachineMode m;
    if (!reset && jump == null) {
      byte[] program = prg;
      var o = options;
      if (mount == null) {
        m = atReady(() -> Mega65Launcher.runAtReady(target(), program, o));
      } else {
        try (var fs = openCard(localMount == null)) {
          Path image = mountImage(fs, localMount, mount);
          m = atReady(() -> fs.closeAndRunAtReady(program, o, image));
        }
      }
      out.println((options.run() && options.keys() == null ? "started " : "loaded ") + file + " in " + m + " mode"
          + moved + (options.keys() != null ? ", typed " + typed(immediate) : "")
          + (options.mirror() > 0 ? ", screen mirror on" : "") + ", without a reset");
      return 0;
    }
    if (mount == null) {
      m = Mega65Launcher.runPrg(target(), prg, options);
    } else {
      // checked before the reset; the working directory becomes the image's (as when a disk is run)
      try (var fs = openCard(localMount == null)) {
        m = fs.closeAndRun(prg, options, mountImage(fs, localMount, mount));
      }
    }
    out.println((immediate != null ? "loaded " : "started ") + file + (m == null ? " (jump)" : " in " + m + " mode")
        + moved + (immediate != null ? ", typing " + typed(immediate) : ""));
    return 0;
  }

  private interface AtReadyRun<T> {
    T run() throws IOException;
  }

  /** A run without a reset: when BASIC doesn't wait at READY, says how to reset. */
  private static <T> T atReady(AtReadyRun<T> r) throws IOException {
    try {
      return r.run();
    } catch (AtReady.NeedsResetException e) {
      throw new Failure(e.getMessage() + "; with a reset: m65.run --reset ...");
    }
  }

  /** m65.run --mount, m65.mount: the image on the card, a local one copied there first ({@link #imageToCard}). */
  private Path mountImage(Mega65FileSystem fs, Path localMount, String mount) throws IOException {
    return localMount == null ? fs.getPath(cardPath(mount)) : imageToCard(fs, localMount);
  }

  /** The name a local disk image is copied to for mounting: {@code /M65MOUNT.D81} and so on. */
  static final String MOUNT_COPY = "M65MOUNT";

  /**
   * A local disk image copied to the card to be mounted (the MEGA65 attaches files on its card
   * only): always to the same file in the root, {@link #MOUNT_COPY} with the image's extension,
   * which the next one overwrites. Temporary, so the root keeps one at most; what the MEGA65
   * writes to it stays there, not in the local image.
   */
  private Path imageToCard(Mega65FileSystem fs, Path local) throws IOException {
    Path onCard = fs.getPath("/" + mountCopyName(local.getFileName().toString()));
    copyFile(local, onCard, Set.of(), "'" + local + "' -> '" + CARD_PREFIX + onCard + "'");
    return onCard;
  }

  /** {@link #MOUNT_COPY} with the extension of {@code local} (upper case; .D81 if it has none). */
  static String mountCopyName(String local) {
    var m = java.util.regex.Pattern.compile(".*(\\.[A-Za-z0-9]{1,3})").matcher(local);
    return MOUNT_COPY + (m.matches() ? m.group(1).toUpperCase(java.util.Locale.ROOT) : ".D81");
  }

  /**
   * m65.run's {@code -i LINES}, {@code --immediate LINES} and {@code --immediate=LINES}
   * (repeatable; a value may hold several lines; {@code -}: standard input), removed from
   * {@code a}: the values as given, or null if there are none; see {@link #readImmediate}.
   */
  private List<String> immediateLines(List<String> a) throws IOException {
    List<String> lines = null;
    for (int i = 0; i < a.size(); ) {
      String s = a.get(i);
      String value;
      if (s.equals("-i") || s.equals("--immediate")) {
        if (i + 1 >= a.size()) {
          throw new Failure(s + " needs the lines to type (-: standard input)");
        }
        a.remove(i);
        value = a.remove(i);
      } else if (s.startsWith("--immediate=")) {
        a.remove(i);
        value = s.substring("--immediate=".length());
      } else {
        i++;
        continue;
      }
      if (value.equals("-") && lines != null && lines.contains("-")) {
        throw new Failure("'-' (standard input) can only be read once");
      }
      if (lines == null) {
        lines = new ArrayList<>();
      }
      lines.add(value);  // as given: readImmediate reads "-" after the other options are checked
    }
    return lines;
  }

  /** The lines of {@link #immediateLines}' values, standard input read for "-". */
  private List<String> readImmediate(List<String> values) throws IOException {
    List<String> lines = new ArrayList<>();
    for (String v : values) {
      if (!v.equals("-")) {
        lines.addAll(v.lines().toList());
        continue;
      }
      if (stdinUsed) {
        throw new Failure("'-' (standard input) can only be read once");
      }
      stdinUsed = true;
      if (in == System.in && System.console() != null && System.console().isTerminal()) {
        err.println(prog + ": type the lines, then Ctrl+D: the MEGA65 gets them all after that");
        err.flush();
      }
      lines.addAll(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines().toList());
    }
    return lines;
  }

  private static String typed(List<String> lines) {
    long n = lines.stream().filter(l -> !l.isBlank()).count();
    return n == 1 ? "1 line" : n + " lines";
  }

  /**
   * The program as {@code m65.run} starts it: $0801 (C64 mode) and $2001 (MEGA65 mode) programs
   * as they are; BASIC programs of other machines moved as {@code LOAD} does (C128 and C16/Plus/4
   * BASIC to $2001, MEGA65 mode, which runs much of BASIC 7 and 3.5; PET BASIC to $0801, C64
   * mode); anything else fails (machine code needs {@code --jump}). With {@code mode} every BASIC
   * program goes to that mode's BASIC start ($0801 C64, $2001 MEGA65).
   */
  private static byte[] runnable(String file, byte[] prg, MachineMode mode) {
    int load = prg.length < 2 ? -1 : (prg[0] & 0xff) | (prg[1] & 0xff) << 8;
    var dialect = BasicLister.Dialect.forLoadAddress(load);
    int to;
    if (mode != null && dialect.isPresent()) {
      to = mode == MachineMode.C64 ? 0x0801 : 0x2001;
    } else if (load == 0x0801 || load == 0x2001) {
      return prg;
    } else {
      to = dialect.map(d -> switch (d) {
        case BASIC_7, BASIC_35 -> 0x2001;  // as LOAD in MEGA65 mode
        case BASIC_4 -> 0x0801;            // as LOAD in C64 mode
        default -> -1;
      }).orElse(-1);
    }
    if (to == load) {
      return prg;
    }
    String at = String.format("$%04X", load);
    if (to < 0) {
      throw new Failure("'" + file + "' loads at " + at + ": m65.run starts BASIC programs ($0801 C64, $2001 MEGA65,"
          + " and moves C128, C16/Plus/4 and PET ones as LOAD does); machine code: --jump ADDRESS (with --mode: after"
          + " a reset into that mode)");
    }
    try {
      return BasicLister.relocate(prg, to);
    } catch (BasicLister.NotBasicException e) {
      throw new Failure("'" + file + "' loads at " + at + " but is no BASIC program (" + e.getMessage()
          + "); machine code: --jump ADDRESS");
    }
  }

  private int reset(List<String> a) throws IOException {
    MachineMode mode = mode(a, MachineMode.MEGA65);
    Video v = video(a);
    String romName = longValue(a, "--rom=");          // --rom=FILE, or --rom: the card's own
    if (a.remove("--rom")) {
      romName = DEFAULT_ROM;
    }
    if (romName != null && romName.isEmpty()) {
      throw new Failure("--rom=ROMFILE needs a file (--rom alone: " + DEFAULT_ROM + ")");
    }
    noOperands(a);
    requireMachine();
    if (romName != null) {
      byte[] rom = readRom(romName);
      RomInfo info = RomInfo.of(rom);
      // m65fs' own reset (start.a) hooks into BASIC 65 and a page that only MEGA65 ROMs leave free
      boolean ownReset = info.kind() == RomInfo.Kind.MEGA65;
      if (!ownReset && (mode != MachineMode.MEGA65 || v != Video.UNCHANGED)) {
        throw new Failure("--mode, --pal and --ntsc need a MEGA65 ROM; " + romName + " is " + info.name());
      }
      try (var s = HyppoSession.connect(target())) {   // memory only: no file system
        s.resetIntoRom(rom);
      }
      out.println(info.name() + " loaded from " + romName + " (until power-on or the reset button)");
      if (!ownReset) {
        out.println("reset through its own reset vector (m65.reset and m65.run refuse to reset with it:"
            + " m65.reset --rom brings the card's MEGA65.ROM back)");
        return 0;
      }
    }
    if (mode == MachineMode.MEGA65 && portTaken(Mirror.PORT)) {
      // an m65.mirror listens here: keep its screen coming (the reset clears the mirror code)
      Mega65Launcher.runPrg(target(), null,
          Mega65Launcher.Options.defaults().withVideo(v).withMirror(Mirror.DEFAULT_TICKS));
      out.println("reset to MEGA65 mode (drive 0 detached), screen mirror on (m65.mirror listens)");
      return 0;
    }
    Mega65Launcher.reset(target(), mode, null, v);
    out.println("reset to " + mode + " mode" + (mode == MachineMode.MEGA65 ? " (drive 0 detached)" : ""));
    return 0;
  }

  /** The ROM the hypervisor loads at power-on: {@code m65.reset --rom} goes back to it. */
  static final String DEFAULT_ROM = "m65:/MEGA65.ROM";

  /**
   * {@code m65.rom}: the ROM the MEGA65 runs (in RAM at $20000), or with FILEs what each of them
   * is: kind, version and CRC32, from the bytes, not the name.
   */
  /**
   * {@code m65.iec --renumber OLD NEW}: gives the drive that answers at unit OLD the number NEW,
   * as {@code SET DISK} does, also in C64 mode: {@code "U0>"+CHR$(NEW)} on its command channel
   * (1571, 1581, the internal DOS), and if it doesn't answer at NEW then, the 1541's
   * {@code M-W} 119 (what {@code SET DISK} sends; the internal DOS takes it too). The KERNAL asks
   * the internal DOS first, so OLD is its drive 0 or 1 if one has that number (mounted or not),
   * else a drive on the bus. NEW must be free: a drive must not answer there yet. Logical file
   * 126 (closed first): a program's 15 may be open.
   */
  private int iec(List<String> a) throws IOException {
    if (a.size() != 3 || !a.getFirst().equals("--renumber")) {
      throw new Failure("usage: " + usageOf("iec"));
    }
    int old = driveUnit(a.get(1));
    int neu = driveUnit(a.get(2));
    if (old == neu) {
      throw new Failure("OLD and NEW are the same unit (" + old + ")");
    }
    requireMachine();
    Target target = target();
    if (cmdSocket != null) {                          // .iec in m65.cmd: its port
      return renumber(cmdSocket, target, old, neu);
    }
    java.net.DatagramSocket socket;
    try {
      socket = new java.net.DatagramSocket(new java.net.InetSocketAddress(NetPrint.PORT));
    } catch (java.net.BindException e) {
      throw new Failure("UDP port " + NetPrint.PORT + " is in use (an m65.tail or m65.cmd running? In m65.cmd: .iec)");
    }
    try (socket) {
      return renumber(socket, target, old, neu);
    }
  }

  /** m65.cmd's socket while it runs (.iec uses it). */
  private java.net.DatagramSocket cmdSocket;

  private int renumber(java.net.DatagramSocket socket, Target target, int old, int neu) throws IOException {
    boolean done = false;
    try {
      int s = renumberSteps(socket, target, old, neu);
      done = true;
      return s;
    } finally {
      if (!done) {                                  // (a failed OPEN leaves the file open)
        try {
          typedErrors(socket, target, "CLOSE 126");
        } catch (IOException | RuntimeException e) {
          // the failure itself counts
        }
      }
    }
  }

  private int renumberSteps(java.net.DatagramSocket socket, Target target, int old, int neu) throws IOException {
    {
      if (answers(socket, target, neu)) {
        throw new Failure("unit " + neu + " is taken: a drive answers there already");
      }
      byte[] before = internalUnits(target);
      String r = neu == 13 ? "" : channel(socket, target, // (13 in U0> would end the command: M-W)
          "OPEN 126," + old + ",15,\"U0>\"+CHR$(" + neu + "):CLOSE 126");
      if (notPresent(r)) {
        throw new Failure("no drive answers at unit " + old);
      }
      if (!answers(socket, target, neu)) {
        r = channel(socket, target, "OPEN 126," + old + ",15,\"M-W\"+CHR$(119)+CHR$(0)+CHR$(2)+CHR$("
            + (neu + 32) + ")+CHR$(" + (neu + 64) + "):CLOSE 126");
        if (notPresent(r)) {
          throw new Failure("no drive answers at unit " + old);
        }
        if (!answers(socket, target, neu)) {
          throw new Failure("the drive at unit " + old + " didn't take the number " + neu
              + " (neither \"U0>\" nor M-W 119)" + (r.isBlank() ? "" : ": " + r.strip()));
        }
      }
      byte[] after = internalUnits(target);
      String who = "a drive on the IEC bus";
      for (int d = 0; d < 2; d++) {
        if (before[d] == old && after[d] == neu) {
          who = "internal drive " + d;
        }
      }
      out.println("unit " + old + " is " + neu + " now (" + who + ")");
      return 0;
    }
  }

  /** The internal DOS's unit numbers, drives 0 and 1 (dos.src {@code cbdosunit}, $10113). */
  private static final int INTERNAL_UNITS = 0x10113;

  private byte[] internalUnits(Target target) throws IOException {
    try (var s = HyppoSession.connect(target)) {
      return s.peek(INTERNAL_UNITS, 2);
    }
  }

  private static int driveUnit(String w) {
    int u;
    try {
      u = Integer.parseInt(w);
    } catch (NumberFormatException e) {
      throw new Failure("not a unit number: '" + w + "'");
    }
    if (u < 8 || u > 30) {
      throw new Failure("unit " + u + ": drives are 8-30");
    }
    return u;
  }

  /** Whether a drive answers at {@code unit}: a memory read of one byte ($0000), harmless for all. */
  private boolean answers(java.net.DatagramSocket socket, Target target, int unit) throws IOException {
    String r = channel(socket, target, "OPEN 126," + unit + ",15,\"M-R\"+CHR$(0)+CHR$(0):CLOSE 126");
    if (!r.isBlank() && !notPresent(r)) {
      throw new Failure("unit " + unit + ": " + r.strip());
    }
    return !notPresent(r);
  }

  /**
   * {@link #typedErrors} for a line that opens logical file 126 (and closes it), after a line
   * {@code CLOSE 126}: an OPEN that fails (DEVICE NOT PRESENT) leaves the file in the KERNAL's
   * table, and the CLOSE behind it in the line doesn't run (the line is too long for both, too).
   */
  private String channel(java.net.DatagramSocket socket, Target target, String line) throws IOException {
    typedErrors(socket, target, "CLOSE 126");
    return typedErrors(socket, target, line);
  }

  private static boolean notPresent(String errors) {
    return errors.toUpperCase(Locale.ROOT).contains("DEVICE NOT PRESENT");
  }

  /** Types {@code line} as m65.cmd does; returns BASIC's error messages (none: empty). */
  private String typedErrors(java.net.DatagramSocket socket, Target target, String line) throws IOException {
    var o = new java.io.ByteArrayOutputStream();
    var e = new java.io.ByteArrayOutputStream();
    var inner = new M65fs(env, InputStream.nullInputStream(), new PrintStream(o, true, java.nio.charset.StandardCharsets.UTF_8),
        new PrintStream(e, true, java.nio.charset.StandardCharsets.UTF_8));
    HyppoSession.setNoticeHandler(m -> err.println(prog + ": note: " + m));   // (the inner one set its own)
    inner.prog = prog;
    inner.command(socket, target, line, null, false, null);
    return e.toString(java.nio.charset.StandardCharsets.UTF_8);
  }

  private int rom(List<String> a) throws IOException {
    if (a.stream().anyMatch(w -> w.startsWith("-") && !w.equals("-"))) {
      throw new Failure("usage: " + usageOf("rom"));
    }
    if (a.isEmpty()) {
      requireMachine();
      byte[] image;
      try (var s = HyppoSession.connect(target())) {   // memory only: no file system
        image = s.rom();
      }
      out.println(RomInfo.of(image).describe() + "  (running)");
      return 0;
    }
    try (var fs = cardFor(a, true); var images = disks(false)) {
      List<String> names = glob(fs, a, false);
      int width = names.stream().mapToInt(String::length).max().orElse(0);
      for (String n : names) {
        Path p = resolve(fs, n, false);
        if (Files.isDirectory(p)) {
          warn(n + ": Is a directory");
        } else if (!Files.exists(p)) {
          warn(n + ": No such file or directory");
        } else {
          out.printf("%-" + width + "s  %s%n", n, RomInfo.of(Files.readAllBytes(p)).describe());
        }
      }
      return 0;
    }
  }

  /** A 128 KiB ROM file, on this computer or (m65:PATH) on the card. */
  private byte[] readRom(String name) throws IOException {
    byte[] rom;
    if (isCard(name)) {
      try (var fs = openCard(true)) {
        rom = Files.readAllBytes(fs.getPath(cardPath(name)));
      }
    } else {
      rom = Files.readAllBytes(Path.of(name));
    }
    if (rom.length != HyppoSession.ROM_SIZE) {
      throw new Failure("'" + name + "': not a MEGA65 ROM (" + rom.length + " bytes, a ROM has 131072)");
    }
    return rom;
  }

  /** {@code --ticks=N}: the screen mirror's ticks a second (1-60), or null without it. */
  private static Integer ticksOption(List<String> a) {
    String v = longValue(a, "--ticks=");
    if (v == null) {
      return null;
    }
    int t;
    try {
      t = Integer.parseInt(v);
    } catch (NumberFormatException e) {
      t = -1;
    }
    if (t < 1 || t > Mirror.MAX_TICKS) {
      throw new Failure("--ticks=N: the screen mirror's ticks a second, 1-" + Mirror.MAX_TICKS
          + " (rounded to every n-th interrupt: 50 a second PAL, 60 NTSC): " + v);
    }
    return t;
  }

  /** Whether a program on this computer has UDP {@code port} (m65.mirror: {@link Mirror#PORT}). */
  static boolean portTaken(int port) {
    try (var s = new java.net.DatagramSocket(port)) {
      return false;
    } catch (java.net.BindException e) {
      return true;
    } catch (java.net.SocketException e) {
      return false;
    }
  }

  private int mount(List<String> a) throws IOException {
    if (a.remove("-u")) {
      return unmount(a);
    }
    String name = oneOperand(a, "IMAGE");
    // a local image is copied to the card root first, as for m65.run --mount (the MEGA65 attaches
    // files on its card only)
    Path local = isCard(name) ? null : Path.of(name);
    if (local != null && !Files.isRegularFile(local)) {
      throw new Failure("'" + name + "': No such file (an image on the card: m65:/DIR/IMAGE)");
    }
    requireMachine();
    try (var fs = openCard(false)) {
      Path image = mountImage(fs, local, name);
      boolean ok = fs.mountD81(image);
      if (!ok) {
        throw new Failure("the hypervisor refused to mount " + (local != null ? CARD_PREFIX + image : name));
      }
      out.println("mounted " + where(image.toAbsolutePath().normalize()) + " as drive 0");
      return 0;
    }
  }

  /**
   * {@code m65.mount -u}: detaches the disk images (both drives, as MOUNT without arguments does),
   * then deletes the temporary copies of local images ({@link #MOUNT_COPY}) from the card root.
   */
  private int unmount(List<String> a) throws IOException {
    noOperands(a);
    requireMachine();
    try (var fs = openCard(false)) {
      if (!fs.detach()) {
        throw new Failure("the hypervisor refused to detach the disk images");
      }
      out.println("detached the disk images (drives 0 and 1)");
      forgetStickyMounts(fs);
      List<Path> copies;
      try (Stream<Path> s = Files.list(fs.getPath("/"))) {
        copies = s.filter(p -> p.getFileName().toString().matches("(?i)" + MOUNT_COPY + "\\.[a-z0-9]{1,3}")
            && Files.isRegularFile(p)).toList();
      }
      for (Path p : copies) {
        Files.delete(p);
        out.println("removed " + CARD_PREFIX + p);
      }
      return 0;
    }
  }

  /**
   * BASIC 65's "sticky mount": the names of the images last mounted with MOUNT, which the ROM
   * mounts again at a hard reset (a missing one: ?FILE NOT FOUND ERROR after every reset); a
   * length byte (5-12) and the name, for unit 8 and unit 9. Addresses of ROM 920423.
   */
  static final int[] STICKY_MOUNTS_920423 = {0x11b1, 0x11c1};

  /**
   * Clears the sticky mounts as MOUNT without arguments does ({@code remount_clear}): only with
   * ROM 920423 in MEGA65 mode (in C64 mode that memory is the C64's).
   */
  private void forgetStickyMounts(Mega65FileSystem fs) throws IOException {
    RomInfo rom = RomInfo.ofHeader(fs.peek(0x20000, RomInfo.HEADER));
    byte[] c64Vectors = {(byte) 0x8b, (byte) 0xe3, (byte) 0x83, (byte) 0xa4};   // IERROR, IMAIN: C64 mode
    if (rom.kind() != RomInfo.Kind.MEGA65 || !"920423".equals(rom.version())
        || Arrays.equals(fs.peek(0x300, 4), c64Vectors)) {
      err.println(prog + ": note: an image BASIC 65 mounts again at a reset (MOUNT \"...\") is still "
          + "remembered: m65fs knows where only with ROM 920423 in MEGA65 mode; MOUNT at the MEGA65 forgets it");
      return;
    }
    for (int i = 0; i < STICKY_MOUNTS_920423.length; i++) {
      int at = STICKY_MOUNTS_920423[i];
      byte[] b = fs.peek(at, 13);
      int n = b[0] & 0xff;
      if (n >= 5 && n <= 12) {                      // (as the ROM checks it)
        fs.poke(at, new byte[] {0});
        out.println("BASIC won't mount " + new String(b, 1, n, java.nio.charset.StandardCharsets.ISO_8859_1)
            + " again at a reset (unit " + (8 + i) + ")");
      }
    }
  }

  private int peek(List<String> a) throws IOException {
    if (a.isEmpty() || a.size() > 2) {
      throw new Failure("usage: " + usageOf("peek"));
    }
    int addr = hex(a.get(0), 0x0fffffff, "address");
    int count = a.size() == 2 ? count(a.get(1), 0x10000000 - addr) : 16;
    requireMachine();
    try (var fs = HyppoSession.connect(target())) {   // memory only: no file system
      for (int off = 0; off < count; off += 256) {
        int n = Math.min(256, count - off);
        byte[] b = fs.peek(addr + off, n);
        for (int i = 0; i < n; i += 16) {
          out.printf("%07X  %s%n", addr + off + i, HexFormat.ofDelimiter(" ").formatHex(b, i, Math.min(n, i + 16)));
        }
      }
      return 0;
    }
  }

  private int poke(List<String> a) throws IOException {
    if (a.size() < 2) {
      throw new Failure("usage: " + usageOf("poke"));
    }
    int addr = hex(a.get(0), 0x0fffffff, "address");
    byte[] data = new byte[a.size() - 1];
    for (int i = 1; i < a.size(); i++) {
      data[i - 1] = (byte) hex(a.get(i), 0xff, "byte");
    }
    if ((long) addr + data.length > 1L << 28) {
      throw new Failure("beyond the 28-bit address range");
    }
    requireMachine();
    try (var fs = HyppoSession.connect(target())) {   // memory only: no file system
      fs.poke(addr, data);
      return 0;
    }
  }

  /** A byte count: decimal, or hex with {@code $} or {@code 0x} (as {@code 256}, {@code $100}, {@code 0x100}). */
  static int count(String s, int max) {
    long v;
    try {
      boolean hex = s.matches("^(\\$|0x|0X).*");
      v = hex ? Long.parseLong(s.replaceFirst("^(\\$|0x|0X)", ""), 16) : Long.parseLong(s);
    } catch (NumberFormatException e) {
      throw new Failure("not a count (decimal, or hex as $100 or 0x100): " + s);
    }
    if (v < 1 || v > max) {
      throw new Failure("count out of range (1 to $" + Integer.toHexString(max).toUpperCase(Locale.ROOT) + "): " + s);
    }
    return (int) v;
  }

  private static int hex(String s, int max, String what) {
    try {
      int v = Integer.parseUnsignedInt(s.replaceFirst("^(\\$|0x|0X)", ""), 16);
      if (v < 0 || v > max) {
        throw new NumberFormatException();
      }
      return v;
    } catch (NumberFormatException e) {
      throw new Failure("not a hex " + what + " (at most " + Integer.toHexString(max).toUpperCase(Locale.ROOT) + "): " + s);
    }
  }

  /** {@code m65.flash --list}: the core slots. */
  private int flash(List<String> a) throws IOException {
    if (a.remove("--erase")) {
      return flashErase(a);
    }
    for (String op : List.of("--save", "--copy")) {
      if (a.remove(op)) {
        return flashSlots(op, a);
      }
    }
    if (!a.remove("--list")) {
      return flashCore(a);
    }
    noOperands(a);
    requireMachine();
    List<CoreSlot> slots;
    try (var s = HyppoSession.connect(target())) {   // flash only: no file system
      slots = s.coreSlots();
    }
    out.printf("%-4s  %-32s  %-32s  %s%n", "SLOT", "CORE", "VERSION", "BOOTS FOR");
    for (CoreSlot s : slots) {
      String name = switch (s.state()) {
        case CORE -> s.name();
        case EMPTY -> "(empty)";
        case UNKNOWN -> "(unknown content)";
      };
      String line = String.format("%-4d  %-32s  %-32s  %s", s.number(), name, s.version(),
          bootsFor(s.bootFlags()));
      out.println(line.stripTrailing());
    }
    return 0;
  }

  private int flashCore(List<String> a) throws IOException {
    boolean boot = a.remove("--boot");
    boolean listen = !a.remove("--no-listen");
    if (a.size() != 2 || a.get(0).startsWith("-") || !a.get(1).matches("[0-9]")) {
      throw new Failure("usage: " + usageOf("flash"));
    }
    String name = a.get(0);
    int slot = Integer.parseInt(a.get(1));
    if (slot == 0) {
      throw new Failure("slot 0 is the factory core, the MEGA65 needs it to start: m65.flash doesn't write to it");
    }
    if (isCard(name)) {
      throw new Failure("only core files on this computer: m65.cp " + name + " . first");
    }
    byte[] file = Files.readAllBytes(Path.of(name));
    CoreSlot core = file.length < 512 ? null : CoreSlot.of(slot, file);
    if (core == null || core.state() != CoreSlot.State.CORE) {
      throw new Failure("'" + name + "': not a core file (.cor)");
    }
    requireMachine();
    var done = new java.util.concurrent.atomic.AtomicLong();
    long total = core.length();
    Target target = target();
    CoreSlot booted = null;
    try (var s = HyppoSession.connect(target)) {     // flash only: no file system
      s.showStatus(prog + " " + Path.of(name).getFileName(), () -> done.get() * 100 / Math.max(1, total) + "%");
      var line = new CopyLine(out, "'" + core.name() + " " + core.version() + "' -> slot " + slot, liveProgress(),
          done::get, total);
      String end = " failed";
      try {
        end = s.flashCore(slot, file, done::set) ? "" : " (already there)";
      } finally {
        line.close(end);
      }
      if (boot) {
        booted = bootCore(s, slot);
      }
    }
    return booted != null && listen ? backOnline(target, booted) : 0;
  }

  /** A file name for the core in a slot, from its name and version: "C64 for MEGA65 V6.cor". */
  static String coreFileName(CoreSlot core) {
    return (core.name() + " " + core.version()).strip().replaceAll("[\\\\/:*?\"<>|]", "_") + ".cor";
  }

  /**
   * {@code --save SLOT m65:PATH}: the MEGA65 copies the core from the flash into the file on its
   * card itself; the data never crosses the network.
   */
  private int saveCoreToCard(int slot, String dest) throws IOException {
    requireMachine();
    try (var fs = openCard(false)) {
      CoreSlot core = fs.coreSlots().stream().filter(c -> c.number() == slot).findFirst()
          .orElseThrow(() -> new Failure("there is no slot " + slot));
      if (core.state() != CoreSlot.State.CORE) {
        throw new Failure("slot " + slot + " holds no core");
      }
      Path p = fs.getPath(cardPath(dest));
      if (dest.endsWith("/") || Files.isDirectory(p)) {
        p = p.resolve(coreFileName(core));
      }
      var done = new java.util.concurrent.atomic.AtomicLong();
      fs.showStatus(prog + " slot " + slot + " -> card", () -> done.get() * 100 / Math.max(1, core.length()) + "%");
      var line = new CopyLine(out, "slot " + slot + " '" + core.name() + " " + core.version() + "' -> m65:"
          + p.toAbsolutePath(), liveProgress(), done::get, core.length());
      String end = " failed";
      try {
        fs.saveCore(slot, p, true, done::set);
        end = "";
      } finally {
        line.close(end);
      }
    }
    return 0;
  }

  /** {@code --erase SLOT}: the slot holds no core any more. */
  private int flashErase(List<String> a) throws IOException {
    if (a.size() != 1 || !a.getFirst().matches("[0-9]")) {
      throw new Failure("usage: " + usageOf("flash"));
    }
    int slot = Integer.parseInt(a.getFirst());
    if (slot == 0) {
      throw new Failure("slot 0 is the factory core, the MEGA65 needs it to start: m65.flash doesn't erase it");
    }
    requireMachine();
    try (var s = HyppoSession.connect(target())) {     // flash only: no file system
      CoreSlot core = s.coreSlots().stream().filter(c -> c.number() == slot).findFirst()
          .orElseThrow(() -> new Failure("there is no slot " + slot));
      if (core.state() == CoreSlot.State.EMPTY) {
        out.println("slot " + slot + " is empty already");
        return 0;
      }
      s.eraseCore(slot);
      out.println("slot " + slot + " erased"
          + (core.state() == CoreSlot.State.CORE ? " (was '" + core.name() + " " + core.version() + "')" : ""));
    }
    return 0;
  }

  /** {@code --save SLOT FILE.cor}, {@code --copy FROM TO}. */
  private int flashSlots(String op, List<String> a) throws IOException {
    boolean save = op.equals("--save");
    if (a.size() != 2 || !a.get(0).matches("[0-9]") || !save && !a.get(1).matches("[0-9]")
        || a.stream().anyMatch(w -> w.startsWith("-"))) {
      throw new Failure("usage: " + usageOf("flash"));
    }
    int from = Integer.parseInt(a.get(0));
    int to = save ? -1 : Integer.parseInt(a.get(1));
    if (save && isCard(a.get(1))) {
      return saveCoreToCard(from, a.get(1));
    }
    if (!save && from == to) {
      throw new Failure("FROM and TO are the same slot");
    }
    if (to == 0) {
      throw new Failure("slot 0 is the factory core, the MEGA65 needs it to start: m65.flash doesn't write to it");
    }
    requireMachine();
    try (var s = HyppoSession.connect(target())) {     // flash only: no file system
      CoreSlot core = s.coreSlots().stream().filter(c -> c.number() == from).findFirst()
          .orElseThrow(() -> new Failure("there is no slot " + from));
      if (core.state() != CoreSlot.State.CORE) {
        throw new Failure("slot " + from + " holds no core");
      }
      String label = "'" + core.name() + " " + core.version() + "'";
      var done = new java.util.concurrent.atomic.AtomicLong();
      s.showStatus(prog + " read slot " + from, () -> done.get() * 100 / Math.max(1, core.length()) + "%");
      byte[] file;
      var line = new CopyLine(out, "slot " + from + " " + label + (save ? " -> " + a.get(1) : " read"),
          liveProgress(), done::get, core.length());
      String end = " failed";
      try {
        file = s.readCore(from, done::set);
        end = "";
      } finally {
        line.close(end);
      }
      if (save) {
        Path dest = Path.of(a.get(1));
        Files.write(Files.isDirectory(dest) ? dest.resolve(coreFileName(core)) : dest, file);
        return 0;
      }
      done.set(0);
      s.showStatus(prog + " slot " + from + " -> " + to, () -> done.get() * 100 / Math.max(1, core.length()) + "%");
      line = new CopyLine(out, label + " -> slot " + to, liveProgress(), done::get, core.length());
      end = " failed";
      try {
        end = s.flashCore(to, file, done::set) ? "" : " (already there)";
      } finally {
        line.close(end);
      }
    }
    return 0;
  }

  private static String bootsFor(int flags) {
    var l = new ArrayList<String>();
    if ((flags & CoreSlot.BOOT_DEFAULT) != 0) {
      l.add("default");
    }
    if ((flags & CoreSlot.BOOT_MEGA65_CARTRIDGE) != 0) {
      l.add("MEGA65 cartridges");
    }
    if ((flags & CoreSlot.BOOT_C64_CARTRIDGE) != 0) {
      l.add("C64 cartridges");
    }
    if ((flags & CoreSlot.BOOT_C128_CARTRIDGE) != 0) {
      l.add("C128 cartridges");
    }
    return String.join(", ", l);
  }

  private int petsciishot(List<String> a) throws IOException {
    boolean colour = colourOption(a);
    Petscii.Charset charset = null;
    if (a.remove("--upper")) {
      charset = Petscii.Charset.UPPER;
    }
    if (a.remove("--lower")) {
      charset = Petscii.Charset.LOWER;
    }
    noOperands(a);
    requireMachine();
    try (var fs = HyppoSession.connect(target())) {   // memory only: no file system
      out.print(PetsciiShot.shoot(fs::peek, colour, charset));
      return 0;
    }
  }

  /**
   * {@code m65.tail}: what programs started by m65.run (MEGA65 or C64 mode) print on device 4 (the network
   * printer, {@link NetPrint}: {@code OPEN 4,4:CMD 4} or {@code PRINT#4}), as it arrives, until
   * interrupted. Only listens: the MEGA65 sends without being asked.
   */
  private int tail(List<String> a) throws IOException {
    boolean colour = colourOption(a);
    Petscii.Charset charset = Petscii.Charset.UPPER;  // as BASIC 65 starts
    if (a.remove("--lower")) {
      charset = Petscii.Charset.LOWER;
    }
    a.remove("--upper");
    noOperands(a);
    java.net.DatagramSocket socket;
    try {
      socket = new java.net.DatagramSocket(new java.net.InetSocketAddress(NetPrint.PORT));
    } catch (java.net.BindException e) {
      throw new Failure("UDP port " + NetPrint.PORT + " is in use (is another m65.tail running?)");
    }
    var ansi = new Petscii.AnsiStream(out, charset, colour, true);
    Thread reset = new Thread(ansi::finish);
    Runtime.getRuntime().addShutdownHook(reset);  // Ctrl+C: colours back to normal
    try (socket) {
      byte[] buf = new byte[2048];
      var packet = new java.net.DatagramPacket(buf, buf.length);
      int expected = -1;
      while (true) {
        socket.receive(packet);
        int n = packet.getLength();
        boolean signal = Arrays.equals(buf, 0, 4, NetPrint.SIGNAL_MAGIC, 0, 4);   // (m65.cmd's: counted only)
        if (n < NetPrint.HEADER || !signal && !Arrays.equals(buf, 0, 4, NetPrint.MAGIC, 0, 4)) {
          continue;
        }
        int seq = (buf[4] & 0xff) << 8 | (buf[5] & 0xff);
        if (expected >= 0 && seq != expected && seq != 0) {  // 0: installed again (m65.run)
          ansi.finish();
          err.println("[m65.tail: " + ((seq - expected) & 0xffff) + " datagram(s) lost]");
        }
        expected = (seq + 1) & 0xffff;
        if (signal) {
          continue;
        }
        ansi.write(buf, NetPrint.HEADER, n - NetPrint.HEADER);
      }
    } finally {
      ansi.finish();
      try {
        Runtime.getRuntime().removeShutdownHook(reset);
      } catch (IllegalStateException e) {
        // shutting down
      }
    }
  }

  /**
   * {@code m65.cmd}: runs BASIC 65 commands in the BASIC that waits at READY (MEGA65 mode, no
   * reset) and prints their output: each command is typed in the network printer's CMD 4
   * ({@link BasicCmd}), its output comes as datagrams (as for m65.tail), and when BASIC waits at
   * READY again, what the screen shows besides goes to standard output, BASIC's error messages to
   * standard error (exit status 1). Without COMMAND: one command per line of standard input (a
   * prompt on a terminal), until its end.
   */
  private int cmd(List<String> a) throws IOException {
    boolean colour = colourOption(a);
    Petscii.Charset charset = null;                   // the machine's, read before each command
    if (a.remove("--lower")) {
      charset = Petscii.Charset.LOWER;
    }
    if (a.remove("--upper")) {
      charset = Petscii.Charset.UPPER;
    }
    String script = null;                             // -f FILE: the commands in FILE (#!... -f)
    int f = a.indexOf("-f");
    if (f >= 0) {
      if (f + 1 >= a.size()) {
        throw new Failure("-f needs the FILE with the commands");
      }
      a.remove(f);
      script = a.remove(f);
      if (!a.isEmpty()) {
        throw new Failure("-f FILE takes its commands from FILE only: '" + a.getFirst() + "'");
      }
    }
    for (String s : a) {
      if (s.startsWith("-") && s.length() > 1) {
        throw new Failure("unknown option '" + s + "'");
      }
    }
    String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
    Path historyFile = History.file(env, os.startsWith("windows"), os.contains("mac"),
        Path.of(System.getProperty("user.home")));
    History history = historyFile != null ? History.of(historyFile) : History.none();
    if (!a.isEmpty() && a.stream().allMatch(M65fs::isDotCommand)) {   // (no MEGA65 needed)
      int status = 0;
      for (String command : a) {
        status |= dotCommand(command, history);
      }
      return status;
    }
    requireMachine();
    Target target = target();
    java.net.DatagramSocket socket;
    try {
      socket = new java.net.DatagramSocket(new java.net.InetSocketAddress(NetPrint.PORT));
    } catch (java.net.BindException e) {
      throw new Failure("UDP port " + NetPrint.PORT + " is in use (an m65.tail or m65.cmd running?)");
    }
    try (socket) {
      cmdSocket = socket;
      int status = 0;
      if (script != null) {
        try (var r = Files.newBufferedReader(Path.of(script), java.nio.charset.StandardCharsets.UTF_8)) {
          return repl(socket, target, charset, colour, false, null, r, history, true);
        } catch (java.nio.file.NoSuchFileException e) {
          throw new Failure("'" + script + "': No such file");
        }
      }
      if (!a.isEmpty()) {
        for (String command : a) {
          status |= isDotCommand(command) ? dotCommand(command, history)
              : command(socket, target, command, charset, colour, null);
        }
        return status;
      }
      boolean tty = System.console() != null && System.console().isTerminal();
      stdinUsed = true;
      LineEditor editor = tty ? LineEditor.open(in, out) : null;
      if (editor != null) {
        editor.history(history);                     // (commands from a pipe aren't kept, as in bash)
      }
      var r = editor != null ? null
          : new java.io.BufferedReader(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
      try {
        return repl(socket, target, charset, colour, tty, editor, r, history, false);
      } finally {
        if (editor != null) {
          editor.close();
        }
      }
    }
  }

  private BasicHelp help;

  /** The strings in quotes in the last command's output: what Tab completes in a string. */
  private List<String> outputStrings = List.of();

  /** A line in the prompt: as the MEGA65 will show it; a dot command as typed (it isn't the MEGA65's). */
  static String shown(String line, BasicLister.Dialect dialect, Petscii.Charset charset) {
    return isDotCommand(line) ? line : BasicTokenizer.shownAsTyped(line, dialect, charset);
  }

  /**
   * The m65 tools m65.cmd runs as dot commands ({@code .ls}, {@code .mount ...}): all but those
   * that take over the terminal or m65.cmd's UDP port (cmd, tail, mirror).
   */
  static final List<String> REPL_TOOLS = COMMANDS.stream()
      .filter(c -> !List.of("cmd", "tail", "mirror").contains(c)).toList();

  /** The names of the dot commands, for Tab. */
  static final List<String> DOT_NAMES = java.util.stream.Stream.concat(Stream.of("history", "sleep"),
      REPL_TOOLS.stream()).sorted().toList();

  /**
   * Tab on a dot command: its name ({@code .his}: {@code .history}), a tool's arguments as bash
   * completes them ({@code card} lists the card); elsewhere {@code basic} (or nothing if null).
   */
  static LineEditor.Completer dotCommands(LineEditor.Completer basic, Completion.Card card, Path home) {
    return new LineEditor.Completer() {
      @Override
      public LineEditor.Completion complete(String line, int cursor) {
        String typed = line.substring(0, cursor);
        var m = java.util.regex.Pattern.compile("\\s*\\.(\\S*)").matcher(typed);
        if (m.matches()) {
          String word = m.group(1);
          return new LineEditor.Completion(m.start(1), DOT_NAMES.stream().filter(n -> n.startsWith(word)).toList(),
              " ");
        }
        if (isDotCommand(line)) {
          String text = typed.stripLeading().substring(1);
          String tool = text.split("\\s", 2)[0];
          if (!REPL_TOOLS.contains(tool) || card == null) {
            return null;
          }
          try {
            return DotLine.complete(new Completion(card, Completion.WORDBREAKS, false).complete("m65." + text), typed,
                home);
          } catch (RuntimeException e) {
            return null;
          }
        }
        return basic != null ? basic.complete(line, cursor) : null;
      }

      @Override
      public List<String> help(String word, int width) {
        return basic != null ? basic.help(word, width) : null;
      }
    };
  }

  /** The card for Tab: listed quietly (its program frozen for a moment), as for bash. */
  private Completion.Card completionCard() {
    return new Completion.Card() {
      @Override
      public List<Completion.Entry> list(String dir) throws IOException {
        return listQuietly(dir);
      }

      @Override
      public List<Completion.Entry> listImage(String image, boolean plainIsCard, String dir) throws IOException {
        return listImageQuietly(image, plainIsCard, dir);
      }
    };
  }

  /** The help's Format lines for completion (none without the help). */
  private List<String> formats() {
    if (formats == null) {
      try {
        if (help == null) {
          help = BasicHelp.load();
        }
        formats = help.formats();
        helpWords = help.words();
      } catch (IOException e) {
        formats = List.of();                        // (keywords as before)
      }
    }
    return formats;
  }

  private List<String> formats;
  /** The help's one-word entries, for completion (none without the help; set with {@link #formats}). */
  private List<String> helpWords = List.of();

  /** The prompt's Tab in BASIC 65: keywords, and (a second Tab after a whole one) its help. */
  private LineEditor.Completer keywords(boolean bold) {
    return new LineEditor.Completer() {
      @Override
      public LineEditor.Completion complete(String line, int cursor) {
        var s = BasicCmd.completeString(line, cursor, outputStrings);
        return s != null ? s : BasicCmd.completeKeyword(line, cursor, formats(), helpWords);
      }

      @Override
      public List<String> help(String word, int width) {
        try {
          if (help == null) {
            help = BasicHelp.load();
          }
        } catch (IOException e) {
          return List.of("[m65.cmd: no BASIC 65 help: " + e.getMessage() + "]");
        }
        return help.show(word, width, bold);
      }
    };
  }

  /** The mode BASIC waits in and the case set its editor shows, as m65.cmd last read them (null: not yet). */
  private MachineMode machineMode;
  private Petscii.Charset machineCharset;

  /** Reads {@link #machineMode} and {@link #machineCharset} (the mode also when BASIC isn't at READY). */
  private void readMachine(HyppoSession s) throws IOException {
    byte[] regs = s.programRegisters();
    MachineMode mode;
    try {
      mode = AtReady.mode(regs, Mega65Launcher.memory(s));
    } catch (AtReady.NeedsResetException e) {
      mode = AtReady.probableMode(regs);
    }
    machineMode = mode;
    machineCharset = BasicCmd.charset(mode, s.peek(BasicCmd.charsetRegister(mode), 1)[0]);
  }

  private void readMachine(Target target) throws IOException {
    try (var s = HyppoSession.connect(target)) {
      readMachine(s);
    }
  }

  /** Whether a dot tool ran since the machine was read. */
  private boolean toolRan;

  /** How long m65.cmd waits for READY after a dot tool (a reset: the ROM still starting). */
  private static final long TOOL_READY_MS = 3000;

  /**
   * After a dot tool: the mode and case set once BASIC waits at READY (a reset returns while
   * the ROM still starts, and the case set read then may not be BASIC's yet), else as they are.
   */
  private void readMachineAfterTool(Target target) throws IOException {
    long until = System.currentTimeMillis() + TOOL_READY_MS;
    while (true) {
      try (var s = HyppoSession.connect(target)) {
        byte[] regs = s.programRegisters();
        try {
          AtReady.mode(regs, Mega65Launcher.memory(s));
          readMachine(s);
          return;
        } catch (AtReady.NeedsResetException e) {
          if (System.currentTimeMillis() > until) {
            readMachine(s);
            return;
          }
        }
      }
      try {
        Thread.sleep(CMD_POLL_MS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private int repl(java.net.DatagramSocket socket, Target target, Petscii.Charset charset, boolean colour,
      boolean tty, LineEditor editor, java.io.BufferedReader r, History history, boolean script) throws IOException {
    int status = 0;
    atPrompt = tty;
    while (true) {
      String line;
      if (editor != null) {
        if (machineMode == null && toolRan) {
          toolRan = false;
          readMachineAfterTool(target);
        } else if (machineMode == null) {
          readMachine(target);
        }
        Petscii.Charset cs = charset != null ? charset : machineCharset;
        var dialect = BasicCmd.dialect(machineMode);
        line = editor.readLine(machineMode == MachineMode.C64 ? "64> " : "65> ",
            l -> shown(l, dialect, cs),
            dotCommands(machineMode == MachineMode.C64 ? null : keywords(colour), completionCard(), home()));   // (C64 mode: no
                                                                                  // BASIC completion, no help)
      } else {
        if (tty) {
          out.print("> ");
          out.flush();
        }
        line = r.readLine();
      }
      if (line == null) {
        break;
      }
      if (line.isBlank() || line.stripLeading().startsWith("#")) {
        continue;                                   // (# : a comment, and a script's #! line)
      }
      if (script && status != 0) {
        break;                                      // a script stops at its first error
      }
      if (isDotCommand(line)) {
        status |= dotCommand(line, history);
        if (script && status != 0) {
          break;
        }
        continue;
      }
      try {
        status |= command(socket, target, line, charset, colour, editor);
      } catch (Failure e) {
        if (!tty) {
          throw e;
        }
        err.println(prog + ": " + e.getMessage());
      }
      if (quitDuringCommand) {
        break;
      }
    }
    if (tty && editor == null) {
      out.println();
    }
    return status;
  }

  /**
   * A command m65.cmd answers itself: it starts with a dot, which no BASIC command does (a
   * statement starts with a keyword, a letter, {@code ?} or {@code :}, a program line with a digit).
   */
  static boolean isDotCommand(String line) {
    return line.stripLeading().startsWith(".");
  }

  /** The dot commands: name, arguments and what they do (for the usage). */
  private static final String DOT_COMMANDS = ".history [N] lists the commands entered (the last N), "
      + ".history -c deletes them;\n       .sleep SECONDS waits here (0.5: half a second), the MEGA65 runs on;\n       .TOOL ARGS runs m65.TOOL (ls, cp, mount, run, reset, peek, ...: all but cmd, tail, mirror)";

  /**
   * Runs a dot command ({@link #isDotCommand}): {@code .history}, {@code .sleep}, or a tool
   * ({@link #REPL_TOOLS}).
   *
   * @return its exit status; 1 for an unknown one or wrong arguments
   */
  int dotCommand(String line, History history) {
    List<String> words;
    try {
      words = DotLine.words(line.strip().substring(1), home());
    } catch (DotLine.Unsupported e) {
      err.println(prog + ": '" + line.strip() + "': " + e.getMessage());
      return 1;
    }
    String[] w = words.toArray(String[]::new);
    String name = w.length == 0 ? "" : w[0];
    if (name.equals("iec") && cmdSocket != null) {   // (in this process: it needs the printer's port)
      machineMode = null;
      try {
        return iec(new ArrayList<>(words.subList(1, words.size())));
      } catch (Failure e) {
        err.println("m65.iec: " + e.getMessage());
        return 1;
      } catch (IOException | RuntimeException e) {
        err.println("m65.iec: " + describe(e));
        return 1;
      }
    }
    if (REPL_TOOLS.contains(name)) {
      machineMode = null;                           // (a tool may change the mode: read it again,
      toolRan = true;                               // once BASIC is at READY)
      return runTool(words);
    }
    if (List.of("cmd", "tail", "mirror").contains(name)) {
      err.println(prog + ": ." + name + " doesn't run inside m65.cmd (it would take over the terminal or the "
          + "printer's port): m65." + name + " in a shell");
      return 1;
    }
    if (name.equals("sleep")) {
      return dotSleep(w);
    }
    if (name.equals("history") && w.length == 2 && w[1].equals("-c")) {
      try {
        history.clear();
        return 0;
      } catch (IOException e) {
        err.println(prog + ": .history -c: " + e.getMessage());
        return 1;
      }
    }
    if (name.equals("history") && w.length <= 2) {
      List<String> lines = history.lines();
      int from = 0;
      if (w.length == 2) {
        try {
          from = Math.max(0, lines.size() - Integer.parseInt(w[1]));
        } catch (NumberFormatException e) {
          err.println(prog + ": .history N: N is a number");
          return 1;
        }
      }
      for (int i = from; i < lines.size(); i++) {
        out.printf("%5d  %s%n", i + 1, lines.get(i));
      }
      out.flush();
      return 0;
    }
    err.println(prog + ": unknown command '" + line.strip() + "' (a line starting with a dot is m65.cmd's own: "
        + ".history [N], .history -c, .sleep SECONDS, .TOOL ARGS for the m65 tools; Tab after the dot lists them)");
    return 1;
  }

  /** Whether m65.cmd's commands come from its prompt: Ctrl+C ends {@code .sleep}, not m65.cmd. */
  private boolean atPrompt;

  /**
   * {@code .sleep SECONDS}: waits on this computer, the MEGA65 isn't asked anything. Ctrl+C ends
   * the wait at the prompt, elsewhere (a script) m65.cmd.
   */
  private int dotSleep(String[] w) {
    if (w.length != 2 || !w[1].matches("[0-9]+(\\.[0-9]*)?|\\.[0-9]+")) {
      err.println(prog + ": .sleep SECONDS: SECONDS is a number such as 2 or 0.5");
      return 1;
    }
    long nanos = (long) (Double.parseDouble(w[1]) * 1e9);   // (too large: Long.MAX_VALUE)
    out.flush();
    var interrupted = new java.util.concurrent.CountDownLatch(1);
    var interrupt = new sun.misc.Signal("INT");
    sun.misc.SignalHandler before = null;
    if (atPrompt) {
      try {
        before = sun.misc.Signal.handle(interrupt, sig -> interrupted.countDown());
      } catch (IllegalArgumentException e) {
        // no SIGINT here (Windows): Ctrl+C ends m65.cmd too
      }
    }
    try {
      return interrupted.await(nanos, java.util.concurrent.TimeUnit.NANOSECONDS) ? 130 : 0;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return 1;
    } finally {
      if (before != null) {
        sun.misc.Signal.handle(interrupt, before);
      }
    }
  }

  private Path home() {
    return Path.of(System.getProperty("user.home"));
  }

  /**
   * Runs {@code m65 TOOL ARGS} as a process of its own on this terminal (the same binary, or the
   * same jar): its output and errors as in a shell, Ctrl+C ends it (m65.cmd ignores SIGINT
   * meanwhile).
   */
  private int runTool(List<String> words) {
    var command = new ArrayList<String>();
    if ("runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode"))) {
      command.add(ProcessHandle.current().info().command().orElse("m65"));
    } else {
      command.addAll(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
          System.getProperty("java.class.path"), M65fs.class.getName()));
    }
    command.addAll(words);
    out.flush();
    err.flush();
    var interrupt = new sun.misc.Signal("INT");
    sun.misc.SignalHandler before = null;
    try {
      before = sun.misc.Signal.handle(interrupt, sig -> { });   // (Ctrl+C is the tool's)
    } catch (IllegalArgumentException e) {
      // no SIGINT here (Windows): Ctrl+C ends m65.cmd too
    }
    try {
      Process p = new ProcessBuilder(command).inheritIO().start();
      return p.waitFor();
    } catch (IOException e) {
      err.println(prog + ": ." + words.getFirst() + ": " + e.getMessage());
      return 1;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return 1;
    } finally {
      if (before != null) {
        sun.misc.Signal.handle(interrupt, before);
      }
    }
  }

  /** How often m65.cmd looks whether BASIC waits at READY again. */
  private static final long CMD_POLL_MS = 150;
  /**
   * Before READY comes in the output, m65.cmd looks only after this long without a datagram: the
   * hypervisor trap behind a look can catch the printer while it copies a frame into the TX
   * buffer, and that frame is lost.
   */
  private static final long CMD_QUIET_MS = 200;
  /** How long m65.cmd waits for datagrams still on their way once BASIC is at READY. */
  private static final int CMD_LAST_MS = 150;

  /**
   * Types {@code command} into the BASIC waiting at READY with the printer's screen capture on
   * ({@link NetPrint#CAPTURE}), prints the lines as they come ({@link BasicCmd.Lines}) and returns
   * once BASIC waits at READY again, the capture off.
   *
   * @return 1 if BASIC printed an error message, else 0
   */
  /** How often m65.cmd's prompt looks for Ctrl+C while a command runs. */
  private static final int CMD_KEYS_MS = 50;

  /**
   * @param editor the prompt's line editor (REPL on a terminal): Ctrl+C presses RUN/STOP and the
   *     prompt comes back; null: Ctrl+C ends m65.cmd (pressing RUN/STOP)
   */
  private int command(java.net.DatagramSocket socket, Target target, String command, Petscii.Charset fixed,
      boolean colour, LineEditor editor) throws IOException {
    readMachine(target);
    MachineMode mode = machineMode;
    Petscii.Charset charset = fixed != null ? fixed : machineCharset;
    NetPrint.Driver driver = NetPrint.Driver.of(mode);
    byte[] keys;
    try {
      keys = BasicCmd.keys(command, charset, BasicCmd.dialect(mode));
    } catch (BasicTokenizer.SyntaxException e) {
      throw new Failure("'" + command.strip() + "': " + e.getMessage().replaceFirst("^line 1: ", "")
          .replaceFirst("(characters\\)): .*$", "$1"));        // (the line once is enough)
    }
    if (BasicCmd.noWait(command)) {                 // ...: REM NOWAIT: typed, not waited for
      try {
        Mega65Launcher.runAtReady(target, null, Mega65Launcher.Options.defaults().withMode(mode).withKeys(keys));
      } catch (AtReady.NeedsResetException e) {
        throw new Failure(e.getMessage() + "; m65.cmd types into the BASIC waiting at READY (MEGA65 or C64 mode)");
      }
      return 0;
    }
    byte[] buf = new byte[2048];
    var packet = new java.net.DatagramPacket(buf, buf.length);
    socket.setSoTimeout(1);
    try {
      while (true) {                                // left over from before
        socket.receive(packet);
      }
    } catch (java.net.SocketTimeoutException e) {
      // none (left)
    }
    var stdout = new Petscii.AnsiStream(out, charset, colour, true);
    var stderr = new Petscii.AnsiStream(err, charset, colour, true);
    byte[] cr = {0x0d};
    var strings = new ArrayList<String>();
    outputStrings = strings;
    var lines = new BasicCmd.Lines(new BasicCmd.Sink() {
      @Override
      public void output(byte[] line) {
        var shown = new StringBuilder();
        for (byte b : line) {
          int cp = Petscii.toUnicode(b, charset);
          if (cp >= 0) {
            shown.appendCodePoint(cp);
          }
        }
        strings.addAll(BasicCmd.quotedStrings(shown.toString()));
        stdout.write(line, 0, line.length);
        stdout.write(cr, 0, 1);
        out.flush();
      }

      @Override
      public void control(byte[] codes) {
        stdout.write(codes, 0, codes.length);
      }

      @Override
      public void partial(byte[] start) {          // a question: before BASIC reads the answer
        stdout.write(start, 0, start.length);
        out.flush();
      }

      @Override
      public void error(byte[] line) {
        stdout.finish();
        stderr.write(line, 0, line.length);
        stderr.write(cr, 0, 1);
        stderr.finish();
        err.flush();
      }
    });
    boolean[] capturing = {false};
    Thread stop = new Thread(() -> {                // Ctrl+C: the command stops too
      stdout.finish();
      try {
        Keyboard.pressRunStop(target);
        err.println("[m65.cmd: RUN/STOP pressed on the MEGA65]");
        captureOff(target, driver);
      } catch (IOException | RuntimeException e) {
        err.println("[m65.cmd: couldn't press RUN/STOP: " + e.getMessage() + "]");
      }
    });
    try {
      Mega65Launcher.runAtReady(target, null, Mega65Launcher.Options.defaults().withMode(mode).withKeys(keys), s -> {
        byte[] mark = s.peek(driver.versionMark, 4);
        if (!NetPrint.canCapture(mark)) {
          throw new Failure("The network printer on the MEGA65 is an older version (m65.cmd needs its screen "
              + "capture): after a reset m65.cmd loads the current one");
        }
        if (!NetPrint.signals(mark) && !olderPrinterNoted) {
          olderPrinterNoted = true;
          err.println("[m65.cmd: the network printer on the MEGA65 is an older version: "
              + (NetPrint.sendsQuestions(mark) ? "" : "a question without RETURN (INPUT's) shows only with the next "
              + "line, and ") + "disk access on the IEC bus can hang (m65.cmd doesn't know when to keep still); "
              + "after a reset m65.cmd loads the current one]");
        }
        if (mode == MachineMode.MEGA65) {
          byte colourNow = s.peek(NetPrint.TEXT_COLOUR, 1)[0];   // (changes of it come as colour codes)
          s.poke(NetPrint.LAST_COLOUR, new byte[] {colourNow});
          stdout.normalColour(colourNow & 0x0f);
        } else {
          stdout.normalColour(s.peek(C64_TEXT_COLOUR, 1)[0] & 0x0f);
        }
        if (NetPrint.signals(mark)) {
          s.poke(driver.signal, new byte[] {0});    // (so that the next one goes out)
        }
        s.poke(driver.capture, new byte[] {(byte) 0x80});
        capturing[0] = true;
        Runtime.getRuntime().addShutdownHook(stop);
      });
    } catch (AtReady.NeedsResetException e) {
      throw new Failure(e.getMessage() + "; m65.cmd types into the BASIC waiting at READY (MEGA65 or C64 mode)");
    } catch (IOException | RuntimeException e) {
      if (capturing[0]) {                           // (keys not typed after all)
        Runtime.getRuntime().removeShutdownHook(stop);
        captureOff(target, driver);
      }
      throw e;
    }
    int expected = -1;
    boolean ready = false;
    long nextPoll = System.currentTimeMillis() + CMD_QUIET_MS;
    long lastUntil = 0;
    if (editor != null) {
      editor.commandStarts();
    }
    boolean busy = false;                             // between the printer's BUSY and WAITING: no traps
    Keyboard.Sender typing = null;                    // what is typed meanwhile: to the program
    int echoed = 0;
    var decoder = new Keyboard.Decoder();
    try {
      while (true) {
        LineEditor.Typed typed = editor != null && !ready ? editor.typed() : null;
        if (typed != null && typed.interrupted()) { // Ctrl+C: RUN/STOP, then on to READY
          stdout.finish();
          out.flush();
          Keyboard.pressRunStop(target);
          err.println("[m65.cmd: RUN/STOP pressed on the MEGA65]");
          nextPoll = Math.max(nextPoll, System.currentTimeMillis() + CMD_QUIET_MS);
        }
        boolean quit = false;
        if (typed != null && typed.keys().length > 0) {
          for (Keyboard.Stroke k : decoder.decode(typed.keys(), typed.keys().length)) {
            if (k == Keyboard.Decoder.QUIT) {           // Ctrl+D: m65.cmd ends, the MEGA65 goes on
              quit = true;
              break;
            }
            if (target.networkInterface() != null) {
              if (typing == null) {
                typing = new Keyboard.Sender(target);   // (as m65.mirror -i types: the keyboard)
              }
              typing.type(k);
            }
          }
          if (quit) {
            stdout.finish();
            out.flush();
            err.println("[m65.cmd: quit; the command goes on on the MEGA65]");
            quitDuringCommand = true;
            break;
          }
          if (lines.partialShown()) {               // the answer to a question: shown here, as
            echoed = echo(typed.keys(), echoed, stdout, out);   // the MEGA65's editor shows it (not
          }                                         // through CHROUT, so the printer can't send it)
        }
        long now = System.currentTimeMillis();
        if (!ready && now >= nextPoll && (busy || lines.partialShown())) {   // disk access on the bus, or
          nextPoll = now + CMD_POLL_MS;             // a question waits for its answer (which looks like
                                                    // READY: the editor waits)
        } else if (!ready && now >= nextPoll) {
          try (var s = HyppoSession.connect(target)) {
            MachineMode atReady = AtReady.mode(s.programRegisters(), Mega65Launcher.memory(s));   // (GO64: the other)
            if (atReady == mode) {                  // (else that memory is the other mode's now)
              s.poke(driver.capture, new byte[] {0});
            }
            capturing[0] = false;
            readMachine(s);                         // (the command may switch the case set or mode)
            ready = true;
            lastUntil = System.currentTimeMillis() + CMD_LAST_MS;
          } catch (AtReady.NeedsResetException e) {
            // not yet
          }
          nextPoll = System.currentTimeMillis() + CMD_POLL_MS;
          continue;
        }
        long wait = ready ? lastUntil - now : nextPoll - now;
        if (wait <= 0) {
          if (ready) {
            break;
          }
          continue;
        }
        if (editor != null) {
          wait = Math.min(wait, CMD_KEYS_MS);
        }
        socket.setSoTimeout((int) wait);
        try {
          socket.receive(packet);
        } catch (java.net.SocketTimeoutException e) {
          continue;
        }
        int n = packet.getLength();
        boolean signal = Arrays.equals(buf, 0, 4, NetPrint.SIGNAL_MAGIC, 0, 4);
        if (n < NetPrint.HEADER || !signal && !Arrays.equals(buf, 0, 4, NetPrint.MAGIC, 0, 4)) {
          continue;
        }
        int seq = (buf[4] & 0xff) << 8 | (buf[5] & 0xff);
        if (expected >= 0 && seq != expected && seq != 0) {
          stdout.finish();
          err.println("[m65.cmd: " + ((seq - expected) & 0xffff) + " datagram(s) lost]");
        }
        expected = (seq + 1) & 0xffff;
        if (signal) {
          if (n > NetPrint.HEADER && buf[NetPrint.HEADER] == NetPrint.BUSY) {
            busy = true;                            // (the drive doesn't wait for a trapped CPU)
          } else if (n > NetPrint.HEADER && buf[NetPrint.HEADER] == NetPrint.WAITING) {
            busy = false;
            if (!ready) {
              nextPoll = System.currentTimeMillis();   // READY (or INPUT's question): look now
            }
          }
          continue;
        }
        lines.take(buf, NetPrint.HEADER, n - NetPrint.HEADER);
        lines.flushPartial();
        if (!ready) {
          nextPoll = lines.ready() ? System.currentTimeMillis()   // READY printed: look now
              : Math.max(nextPoll, System.currentTimeMillis() + CMD_QUIET_MS);
        }
      }
    } finally {
      if (typing != null) {
        typing.close();                               // (releases what it pressed)
      }
      if (editor != null) {
        editor.commandEnded();
      }
      lines.finish();
      stdout.finish();
      out.flush();
      try {
        Runtime.getRuntime().removeShutdownHook(stop);
      } catch (IllegalStateException e) {
        // shutting down: the hook runs
      }
      if (capturing[0]) {
        captureOff(target, driver);
      }
    }
    return lines.errors() ? 1 : 0;
  }

  /**
   * Shows what was typed as the answer to a question (printable characters as PETSCII, so that
   * they look as on the MEGA65's screen; Backspace takes the last one back; nothing for cursor
   * keys and the like). Returns how many characters are shown now.
   */
  static int echo(byte[] typed, int echoed, Petscii.AnsiStream stdout, PrintStream out) {
    for (int i = 0; i < typed.length; i++) {
      int c = typed[i] & 0xff;
      if (c == 0x1b) {                              // an escape sequence: the rest isn't text
        break;
      }
      if (c == 0x0d) {
        echoed = 0;
      } else if ((c == 0x7f || c == 0x08) && echoed > 0) {
        out.print("\b \b");
        out.flush();
        echoed--;
      } else if (c >= 0x20 && c < 0x7f) {
        int p = c >= 'a' && c <= 'z' ? c - 0x20 : c >= 'A' && c <= 'Z' ? c + 0x80 : c;
        stdout.write(new byte[] {(byte) p}, 0, 1);
        echoed++;
      }
    }
    return echoed;
  }

  /** Ctrl+D while a command ran: m65.cmd ends. */
  private boolean quitDuringCommand;

  /** Whether m65.cmd said once that the printer is too old to send questions at once. */
  private boolean olderPrinterNoted;

  /** The C64 KERNAL's text colour (COLOR). */
  private static final int C64_TEXT_COLOUR = 0x286;

  /** Switches the printer's screen capture off (after m65.cmd stopped before READY). */
  private static void captureOff(Target target, NetPrint.Driver driver) {
    try (var s = HyppoSession.connect(target)) {
      s.poke(driver.capture, new byte[] {0});
    } catch (IOException | RuntimeException e) {
      // the next m65.cmd switches it off at its end
    }
  }

  /**
   * {@code m65.mirror}: the text screen of a program started by {@code m65.run --mirror} (MEGA65
   * mode), kept up to date from the datagrams the screen mirror sends ({@link Mirror}), until
   * interrupted. Only listens. On a terminal it redraws the screen in place (at most 25 times a
   * second) below what it printed before: the rows that scroll off the top of the MEGA65's screen
   * go into the terminal's scrollback, above the live screen and a line that separates the two
   * (redrawn with the screen, so that it never goes into the scrollback; {@code --no-scrollback}: a screen
   * of its own instead, as a full-screen program, and nothing left behind). Otherwise it prints
   * the screen as plain text whenever it changed, at most once a second.
   */
  private int mirror(List<String> a) throws IOException {
    boolean colour = colourOption(a);
    Petscii.Charset charset = Petscii.Charset.UPPER;  // as BASIC 65 starts
    if (a.remove("--lower")) {
      charset = Petscii.Charset.LOWER;
    }
    a.remove("--upper");
    boolean scrollback = !a.remove("--no-scrollback");
    a.remove("--scrollback");
    boolean interactive = a.remove("-i") | a.remove("--interactive");
    Integer ticks = ticksOption(a);
    noOperands(a);
    boolean live = System.console() != null && System.console().isTerminal();
    if (interactive && !live) {
      throw new Failure("-i (typing on the MEGA65) needs a terminal");
    }
    Keyboard.Sender keys = null;
    Target keysTarget = null;
    String terminalMode = null;  // stty -g before -i changed it
    if (interactive || ticks != null) {
      requireMachine();
      // the address without asking the MEGA65: a check would freeze a running program,
      // so checking it would fall back to waiting for a beacon
      String known = Mega65Finder.known(env).orElse(null);
      Target t = known != null ? Target.parse(known) : target();
      keysTarget = t;
      if (t.networkInterface() == null) {
        throw new Failure((interactive ? "-i" : "--ticks") + " needs the MEGA65 on this computer's network ("
            + t.address() + ")");
      }
    } else {
      // only for asking the mirror for every row (a start, a lost datagram): if it's known
      try {
        String known = Mega65Finder.known(env).orElse(null);
        Target t = known != null ? Target.parse(known) : null;
        keysTarget = t != null && t.networkInterface() != null ? t : null;
      } catch (IOException | RuntimeException e) {
        keysTarget = null;  // only listening then
      }
    }
    if (interactive) {
      Target t = keysTarget;
      terminalMode = stty("-g");
      if (terminalMode == null) {
        throw new Failure("-i: can't set the terminal up (stty)");
      }
      stty("-icanon", "-echo", "-isig", "-ixon", "-icrnl", "min", "1", "time", "0");
      try {
        keys = new Keyboard.Sender(t);
      } catch (IOException | RuntimeException e) {
        stty(terminalMode);
        throw e;
      }
    }
    Keyboard.Sender sender = keys;
    Target mega65 = keysTarget;
    String savedMode = terminalMode;
    // -i without a screen: after 2 s RETURN offers a reset into BASIC with the mirror on
    var resetOffered = new java.util.concurrent.atomic.AtomicBoolean();
    var resetWanted = new java.util.concurrent.atomic.AtomicBoolean();
    var quit = new java.util.concurrent.atomic.AtomicBoolean();
    java.net.DatagramSocket socket;
    try {
      socket = new java.net.DatagramSocket(new java.net.InetSocketAddress(Mirror.PORT));
    } catch (java.net.BindException e) {
      throw new Failure("UDP port " + Mirror.PORT + " is in use (is another m65.mirror running?)");
    }
    int[] palette = colour ? Petscii.palette() : null;
    boolean ownScreen = live && !scrollback;
    long interval = live ? 40 : 1000;  // ms between redraws
    var screen = new Mirror.Screen(live && scrollback ? 10_000 : 0);
    int[] viewRows = {0};  // lines of the last view above its status line (where the cursor is)
    Petscii.Charset cs = charset;
    var restored = new java.util.concurrent.atomic.AtomicBoolean();
    Thread restore = new Thread(() -> {
      if (!live || restored.getAndSet(true)) {
        return;
      }
      if (sender != null) {
        sender.close();  // releases every key still down
        stty(savedMode);
      }
      synchronized (out) {
        var o = new StringBuilder();
        if (!ownScreen && screen.rows() > 0) {  // the whole screen at last, also what didn't fit
          o.append('\r');
          if (viewRows[0] > 0) {
            o.append("\u001b[").append(viewRows[0]).append('A');
          }
          o.append(mirrorSeparator(screen.step(), colour));
          o.append(mirrorRows(screen.chars(), screen.colours(), 0, screen.rows(), screen.step(), palette, cs));
          o.append("\u001b[J").append(mirrorStatus(screen.datagrams() + " datagrams", null, screen, colour,
              terminalSize()[1]));
        }
        // colours, cursor; the screen before, or a new line below the last view
        out.print(o + "\u001b[0m\u001b[?25h" + (ownScreen ? "\u001b[?1049l" : "\n"));
        out.flush();
      }
    });
    Runtime.getRuntime().addShutdownHook(restore);  // Ctrl+C
    if (live) {
      out.print((ownScreen ? "\u001b[?1049h\u001b[2J\u001b[H" : "") + "\u001b[?25l"
          + (interactive  // one line, under 80 columns: the first redraw starts over it
              ? "m65.mirror -i: waiting for the screen (m65.run --mirror); keys go there, Ctrl+D quits"
              : "m65.mirror: waiting for the MEGA65 (m65.run --mirror PROGRAM, MEGA65 mode) ..."));
      out.flush();
    }
    if (interactive) {
      Thread reader = new Thread(() -> {
        var decoder = new Keyboard.Decoder();
        byte[] b = new byte[256];
        try {
          int n;
          while (!quit.get() && (n = in.read(b)) > 0) {
            for (var stroke : decoder.decode(b, n)) {
              if (stroke == Keyboard.Decoder.QUIT) {
                quit.set(true);
                break;
              }
              if (resetOffered.get() && stroke.equals(Keyboard.Stroke.of(Keyboard.RETURN))) {
                resetWanted.set(true);  // done by the main loop
                continue;
              }
              sender.type(stroke);
            }
          }
        } catch (IOException e) {
          // the terminal or the network is gone: stop
        }
        quit.set(true);
      }, "m65.mirror keys");
      reader.setDaemon(true);
      reader.start();
    }
    try (socket) {
      socket.setSoTimeout((int) interval);
      byte[] buf = new byte[2048];
      var packet = new java.net.DatagramPacket(buf, buf.length);
      int terminalRows = Integer.MAX_VALUE;
      int terminalColumns = Integer.MAX_VALUE;
      long sized = Long.MIN_VALUE;
      boolean changed = false;
      long drawn = 0;
      long waitingSince = System.nanoTime() / 1_000_000;
      var samples = new java.util.ArrayDeque<long[]>();  // {ms, datagrams}, once a second, the last 5 s
      String rate = "… datagrams/s";
      long ticksSent = Long.MIN_VALUE;  // --ticks: when the control datagram went out last
      long allAsked = Long.MIN_VALUE;   // when the mirror was last asked for every row
      long lostSeen = 0;
      String ticksNote = null;
      while (!quit.get()) {
        try {
          socket.receive(packet);
          changed |= screen.apply(buf, packet.getLength());
        } catch (java.net.SocketTimeoutException e) {
          // time to draw what came
        }
        long now = System.nanoTime() / 1_000_000;
        if (interactive && screen.rows() > 0) {
          resetOffered.set(false);
        } else if (interactive && !resetOffered.get() && now - waitingSince >= 2000) {
          resetOffered.set(true);
          mirrorWaiting("m65.mirror -i: no screen. RETURN resets the MEGA65 into BASIC, mirror on");
        }
        if (resetWanted.getAndSet(false) && screen.rows() == 0) {
          mirrorWaiting("m65.mirror -i: resetting the MEGA65 into BASIC with the mirror on ...");
          try {
            Mega65Launcher.runPrg(mega65, null,
                Mega65Launcher.Options.defaults().withMirror(ticks != null ? ticks : Mirror.DEFAULT_TICKS));
            mirrorWaiting("m65.mirror -i: reset; waiting for the screen ...");
            resetOffered.set(false);
            waitingSince = System.nanoTime() / 1_000_000;  // offered again if still nothing comes
          } catch (IOException | RuntimeException e) {
            mirrorWaiting("m65.mirror -i: reset failed (RETURN: again): " + e.getMessage());
          }
          continue;
        }
        // every row at the next tick instead of one a tick: after the start (blank rows) and a loss
        if (mega65 != null && screen.rows() > 0 && (!screen.complete() || screen.lost() > lostSeen)
            && (allAsked == Long.MIN_VALUE || now - allAsked >= 2000)) {
          allAsked = now;
          lostSeen = screen.lost();
          try {
            Mirror.sendAll(mega65);
          } catch (IOException e) {
            // the next try in 2 s; the rows also come one a tick
          }
        }
        if (ticks != null && screen.rows() > 0) {  // keep the mirror at --ticks (also after a reset)
          if (screen.fps() == 0) {
            ticksNote = "--ticks: an older mirror runs, m65.run --mirror again";
          } else if (screen.every() != Mirror.every(ticks, screen.fps())
              && (ticksSent == Long.MIN_VALUE || now - ticksSent >= 500)) {
            ticksSent = now;
            try {
              Mirror.sendTicks(mega65, ticks);
              ticksNote = null;
            } catch (IOException e) {
              ticksNote = "--ticks: " + e.getMessage();
            }
          }
        }
        if (live && (samples.isEmpty() || now - samples.getLast()[0] >= 1000)) {
          samples.addLast(new long[] {now, screen.datagrams()});
          while (now - samples.getFirst()[0] > 5000) {
            samples.removeFirst();
          }
          long[] first = samples.getFirst();
          if (now > first[0]) {
            String r = (screen.ticks() > 0 ? roundTwoDigits(screen.ticks()) + " ticks/s ─ " : "")
                + roundTwoDigits((screen.datagrams() - first[1]) * 1000.0 / (now - first[0])) + " datagrams/s";
            changed |= !r.equals(rate) && screen.rows() > 0;
            rate = r;
          }
        }
        if (!changed || now - drawn < interval) {
          continue;
        }
        if (!screen.settled() && now - screen.unsettledSince() < 100) {
          continue;  // a scroll came, its new rows not yet (at most 100 ms, as one may be lost)
        }
        changed = false;
        drawn = now;
        int step = screen.step();
        if (!live) {
          out.println(PetsciiShot.render(new PetsciiShot.Layout(false, 0, step, screen.rows(), step, MIRROR_BACKGROUND),
              screen.chars(), screen.colours(), null, charset));
          out.flush();
          continue;
        }
        if (sized == Long.MIN_VALUE || now - sized >= 1000) {  // (MIN_VALUE: now - sized overflows)
          int[] size = terminalSize();
          terminalRows = size[0];
          terminalColumns = size[1];
          sized = now;
        }
        // a terminal with fewer lines shows the bottom of the screen (the cursor is mostly there)
        int above = ownScreen ? 0 : 1;  // the separator
        int first = Math.max(0, screen.rows() - Math.max(1, terminalRows - 1 - above));
        int count = screen.rows() - first;
        var o = new StringBuilder("\r");
        if (ownScreen) {
          o.append("\u001b[H");
        } else if (viewRows[0] > 0) {
          o.append("\u001b[").append(viewRows[0]).append('A');
        }
        for (byte[][] row : screen.takeScrolledOff()) {  // into the scrollback, above the view
          o.append(mirrorRows(row[0], row[1], 0, 1, step, palette, charset));
        }
        if (!ownScreen) {
          o.append(mirrorSeparator(step, colour));
        }
        o.append(mirrorRows(screen.chars(), screen.colours(), first, count, step, palette, charset));
        String keysNote = ticksNote;
        if (sender != null && ticksNote == null) {
          int queued = sender.queued();
          keysNote = queued > 0 ? queued + " keys to type" : null;
        }
        o.append("\u001b[J").append(mirrorStatus(rate, keysNote, screen, colour, terminalColumns));
        synchronized (out) {
          if (restored.get()) {
            break;
          }
          viewRows[0] = above + count;
          out.print(o);
          out.flush();
        }
      }
      return 0;  // Ctrl+C came while drawing, or with -i
    } finally {
      restore.run();
      try {
        Runtime.getRuntime().removeShutdownHook(restore);
      } catch (IllegalStateException e) {
        // shutting down
      }
    }
  }

  /**
   * The line between m65.mirror's scrollback and the screen below it, as wide as the screen:
   * {@code ── ▲ scrollback ─ screen ▼ ──...}, faint with colours.
   */
  private static String mirrorSeparator(int width, boolean colour) {
    String label = "── ▲ scrollback ─ screen ▼ ";
    String line = label + "─".repeat(Math.max(0, width - label.length()));
    return (colour ? "\u001b[0;2m" + line + "\u001b[0m" : line) + "\u001b[K\n";
  }

  /**
   * m65.mirror's status line below the screen, in the style of {@link #mirrorSeparator}:
   * {@code ── 25 ticks/s ─ 25 datagrams/s ─ 0 lost ─ 5 scrolls ─ NOTE ─ 80×25 ──...}, as wide as
   * the screen, or wider for a label that doesn't fit it (40 columns), up to the terminal's width
   * (cut to it, so that it never wraps), no line end. The
   * cursor then waits in the last column (the terminal wraps only with the next character), so
   * the rest of the screen is cleared before the line, not after it: an erase there would take
   * the last column with it.
   */
  private static String mirrorStatus(String datagrams, String note, Mirror.Screen s, boolean colour,
      int terminalColumns) {
    String label = "── " + datagrams + " ─ " + s.lost() + " lost ─ " + s.scrolls() + " scrolls "
        + (note == null ? "" : "─ " + note + " ") + "─ " + s.step() + "×" + s.rows() + " ";
    // as wide as the screen; wider for what doesn't fit (40 columns), as far as the terminal goes,
    // and then also ending in "──" as it starts
    int width = Math.max(s.step(), Math.min(label.codePointCount(0, label.length()) + 2, terminalColumns));
    if (label.codePointCount(0, label.length()) > width) {
      label = label.substring(0, label.offsetByCodePoints(0, width));
    }
    String line = label + "─".repeat(Math.max(0, width - label.codePointCount(0, label.length())));
    return colour ? "\u001b[0;2m" + line + "\u001b[0m" : line;
  }

  /** {@code v} rounded to two significant digits (below 10: to a whole number), so that it doesn't flicker. */
  static long roundTwoDigits(double v) {
    if (v < 10) {
      return Math.round(v);
    }
    long unit = (long) Math.pow(10, Math.floor(Math.log10(v)) - 1);
    return Math.round(v / unit) * unit;
  }

  /** Rows {@code first .. first+count-1} of a mirrored screen, each line ending in erase-to-end and a newline. */
  private static String mirrorRows(byte[] chars, byte[] colours, int first, int count, int step, int[] palette,
      Petscii.Charset charset) {
    int from = first * step;
    int to = (first + count) * step;
    var layout = new PetsciiShot.Layout(false, 0, step, count, step, MIRROR_BACKGROUND);
    String text = PetsciiShot.render(layout, Arrays.copyOfRange(chars, from, to), Arrays.copyOfRange(colours, from, to),
        palette, charset);
    return text.replace("\n", "\u001b[K\n");
  }

  /** Replaces m65.mirror's waiting line (cut to 79 columns, so that it never wraps). */
  private void mirrorWaiting(String text) {
    synchronized (out) {
      int n = text.codePointCount(0, text.length());
      out.print("\r" + (n <= 79 ? text : text.substring(0, text.offsetByCodePoints(0, 79))) + "\u001b[K");
      out.flush();
    }
  }

  /** Runs {@code stty} on the controlling terminal; its output, or null if it failed. */
  private static String stty(String... args) {
    try {
      var cmd = new ArrayList<String>();
      cmd.add("stty");
      cmd.addAll(Arrays.asList(args));
      Process p = new ProcessBuilder(cmd).redirectInput(new java.io.File("/dev/tty"))
          .redirectError(ProcessBuilder.Redirect.DISCARD).start();
      String output = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII).trim();
      return p.waitFor() == 0 ? output : null;
    } catch (IOException e) {
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    }
  }

  /**
   * Lines and columns of the controlling terminal ({@code stty size}), each "unlimited"
   * ({@link Integer#MAX_VALUE}) when it can't be told.
   */
  private static int[] terminalSize() {
    try {
      Process p = new ProcessBuilder("stty", "size").redirectInput(new java.io.File("/dev/tty"))
          .redirectError(ProcessBuilder.Redirect.DISCARD).start();
      String size = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII).trim();
      if (p.waitFor() == 0 && size.matches("\\d+ \\d+")) {
        int rows = Integer.parseInt(size.substring(0, size.indexOf(' ')));
        int columns = Integer.parseInt(size.substring(size.indexOf(' ') + 1));
        return new int[] {rows > 0 ? rows : Integer.MAX_VALUE, columns > 0 ? columns : Integer.MAX_VALUE};
      }
    } catch (IOException e) {
      // no stty (Windows) or no terminal
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return new int[] {Integer.MAX_VALUE, Integer.MAX_VALUE};
  }

  /** The background m65.mirror shows: BASIC 65's (blue); the datagrams don't carry it. */
  private static final int MIRROR_BACKGROUND = 6;

  private int discover(List<String> a) throws IOException {
    noOperands(a);
    var target = Mega65Finder.discoverAndRemember(env);
    String mac;
    try {
      mac = Mega65Finder.macOf(target);
    } catch (IllegalArgumentException e) {
      mac = "-";
    }
    out.println(target + "  " + mac);  // the address first: $(m65.discover | cut -d' ' -f1)
    return 0;
  }

  // ------------------------------------------------------------------ completion

  /**
   * {@code __complete LINE [WORDBREAKS [on|off]]} (hidden, called by the completion script): prints the
   * completions of LINE's last word, see {@link Completion}. Never fails: no answer is "none".
   */
  private int complete(List<String> a) {
    String line = a.size() > 1 ? a.get(1) : "";
    String breaks = a.size() > 2 ? a.get(2) : Completion.WORDBREAKS;
    boolean ignoreCase = a.size() > 3 && a.get(3).equals("on");
    Completion.Answer answer;
    try {
      answer = new Completion(completionCard(), breaks, ignoreCase).complete(line);
    } catch (RuntimeException e) {
      answer = Completion.Answer.NONE;
    }
    out.print(answer.text());
    out.flush();
    return 0;
  }

  /**
   * {@code completion bash}: prints the bash completion script; {@code completion install} /
   * {@code uninstall}: puts it in place for new shells, or takes it away.
   */
  private int completion(List<String> a) {
    if (a.equals(List.of("completion", "bash"))) {
      out.print(Completion.bashScript(version()));
      out.flush();
      return 0;
    }
    if (a.equals(List.of("completion", "install")) || a.equals(List.of("completion", "uninstall"))) {
      try {
        Installer i = installer();
        return a.get(1).equals("install") ? i.completionInstall(self()) : i.completionUninstall();
      } catch (IOException | RuntimeException e) {
        err.println("m65: " + describe(e));
        return 1;
      }
    }
    err.println("usage: m65 completion bash|install|uninstall");
    return 1;
  }

  /** {@code install [--no-completion] [DIR]}, {@code uninstall [DIR]}: see {@link Installer}. */
  private int install(List<String> a) {
    String what = a.removeFirst();
    boolean completion = !a.remove("--no-completion") || what.equals("uninstall");
    if (a.size() > 1 || a.stream().anyMatch(x -> x.startsWith("-"))) {
      err.println("usage: m65 install [--no-completion] [DIR]   |   m65 uninstall [DIR]");
      return 1;
    }
    try {
      Installer i = installer();
      Path dir = a.isEmpty() ? i.defaultDir() : Path.of(a.getFirst());
      return what.equals("install") ? i.install(dir, completion) : i.uninstall(dir);
    } catch (IOException | RuntimeException e) {
      err.println("m65: " + describe(e));
      return 1;
    }
  }

  private Installer installer() throws IOException {
    return Installer.forThisComputer(self(), env, out, err);
  }

  /** The running native binary (install copies it); not available on the JVM. */
  private static Path self() throws IOException {
    if (!"runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode"))) {
      throw new IOException("install needs the native m65 binary (a release, or tools/build-native.sh); "
          + "for the jar: tools/install.sh --jvm");
    }
    return Path.of(ProcessHandle.current().info().command()
        .orElseThrow(() -> new IOException("cannot tell where the running m65 binary is"))).toRealPath();
  }

  /**
   * A card directory for completion: an image (M65_IMAGE) or the MEGA65 at M65_TARGET or the
   * remembered address (no discovery); its program is frozen for a moment.
   */
  private List<Completion.Entry> listQuietly(String dir) throws IOException {
    try (var fs = cardQuietly(); Stream<Path> s = Files.list(fs.getPath(dir.isEmpty() ? "." : dir))) {
      return entries(s);
    }
  }

  /**
   * A directory inside a disk image for completion (a Commodore disk or a PC hard disk image,
   * nested too): the image on the card (quietly, as above) or here.
   */
  private List<Completion.Entry> listImageQuietly(String image, boolean plainIsCard, String dir) throws IOException {
    Mega65FileSystem card = isCard(image) ? cardQuietly() : null;
    try (card; var opened = disks(false);
         Stream<Path> s = Files.list(resolve(card, image + ":" + (dir.isEmpty() ? "/" : dir), plainIsCard))) {
      return entries(s);
    }
  }

  private static List<Completion.Entry> entries(Stream<Path> paths) {
    List<Completion.Entry> entries = new ArrayList<>();
    for (Path p : paths.toList()) {
      entries.add(new Completion.Entry(p.getFileName().toString(), Files.isDirectory(p)));
    }
    return entries;
  }

  /**
   * The card for completion: an image (M65_IMAGE) or the MEGA65 at the remembered address (no
   * discovery).
   */
  private Mega65FileSystem cardQuietly() throws IOException {
    Map<String, Object> e = new HashMap<>();
    e.put("readOnly", true);
    Mega65FileSystem fs;
    String image = env.get("M65_IMAGE");
    if (image != null && !image.isBlank()) {
      fs = Mega65FileSystem.openImage(Path.of(image), e);
    } else {
      e.put("target", Mega65Finder.known(env).orElseThrow(() -> new IOException("no known MEGA65 address")));
      fs = (Mega65FileSystem) FileSystems.newFileSystem(URI.create("mega65://auto/"), e);
    }
    return fs;
  }

  // ------------------------------------------------------------------ wildcards

  /**
   * The operands with wildcards in card paths expanded, as bash does for local paths (which it
   * cannot do for card paths): {@code *}, {@code ?} and {@code [...]} in any path component,
   * case-sensitive, sorted; an operand that matches nothing stays as it is (the tool then reports
   * it as missing). {@code plainIsCard}: plain operands are card paths too (card-only tools).
   */
  List<String> glob(Mega65FileSystem fs, List<String> operands, boolean plainIsCard) throws IOException {
    List<String> out = new ArrayList<>();
    for (String s : operands) {
      var image = ImageWord.of(s);
      if (image.isPresent()) {
        out.addAll(globImage(fs, image.get(), plainIsCard, s));
        continue;
      }
      if (fs == null || !(isCard(s) || plainIsCard) || !hasWildcard(s)) {
        out.add(s);
        continue;
      }
      String pre = isCard(s) ? CARD_PREFIX : "";
      List<String> found = globCard(fs, cardPath(s));
      if (found.isEmpty()) {
        out.add(s);
      } else {
        found.forEach(f -> out.add(pre + f));
      }
    }
    return out;
  }

  /** Wildcards inside an image ({@code x.d81:/*.seq}), expanded in the image (case-sensitive). */
  private List<String> globImage(Mega65FileSystem fs, ImageWord word, boolean plainIsCard, String original)
      throws IOException {
    if (!hasWildcard(word.inner())) {
      return List.of(original);
    }
    CbmFileSystem disk = disk(resolve(fs, word.image(), plainIsCard), word.image());
    List<String> found = globIn(disk, word.inner());
    return found.isEmpty() ? List.of(original) : found.stream().map(f -> word.image() + ":" + f).toList();
  }

  static boolean hasWildcard(String s) {
    return s.indexOf('*') >= 0 || s.indexOf('?') >= 0 || s.indexOf('[') >= 0;
  }

  /** The card paths that {@code pattern} matches (relative ones relative to the working directory). */
  static List<String> globCard(Mega65FileSystem fs, String pattern) throws IOException {
    return globIn(fs, pattern);
  }

  /** The paths in {@code fs} that {@code pattern} matches (relative ones relative to its working directory). */
  static List<String> globIn(java.nio.file.FileSystem fs, String pattern) throws IOException {
    boolean dirOnly = pattern.endsWith("/");
    List<String> found = List.of(pattern.startsWith("/") ? "/" : "");
    String[] parts = pattern.split("/");
    for (int i = 0; i < parts.length; i++) {
      String part = parts[i];
      if (part.isEmpty()) {
        continue;
      }
      boolean last = i == parts.length - 1;
      List<String> next = new ArrayList<>();
      for (String base : found) {
        if (!hasWildcard(part)) {
          next.add(join(base, part));
          continue;
        }
        Path dir = fs.getPath(base.isEmpty() ? "." : base);
        if (!Files.isDirectory(dir)) {
          continue;
        }
        java.util.regex.Pattern re = globRegex(part);
        if (re == null) {
          next.add(join(base, part)); // broken pattern: a literal name
          continue;
        }
        List<String> names;
        try (Stream<Path> l = Files.list(dir)) {
          names = l.filter(p -> !last || !dirOnly || Files.isDirectory(p)).filter(p -> last || Files.isDirectory(p))
              .map(p -> p.getFileName().toString())
              .filter(n -> !n.equals(".") && !n.equals("..") && re.matcher(n).matches()).sorted(NAME_ORDER).toList();
        }
        names.forEach(n -> next.add(join(base, n)));
      }
      found = next;
    }
    List<String> out = new ArrayList<>();
    for (String f : found) {
      if (!f.isEmpty() && !f.equals("/") && Files.exists(fs.getPath(f))) {
        out.add(dirOnly ? f + "/" : f);
      }
    }
    return out;
  }

  /** As ls sorts: by name regardless of case, then by case. */
  private static final Comparator<String> NAME_ORDER =
      Comparator.comparing((String n) -> n.toLowerCase(Locale.ROOT)).thenComparing(Comparator.naturalOrder());

  private static String join(String base, String name) {
    return base.isEmpty() ? name : base.endsWith("/") ? base + name : base + "/" + name;
  }

  /** A shell wildcard for one name ({@code * ? [abc] [!a-z] [^a-z]}), case-sensitive; null if broken. */
  static java.util.regex.Pattern globRegex(String glob) {
    try {
      return java.util.regex.Pattern.compile(Globs.toRegex(glob, true), java.util.regex.Pattern.DOTALL);
    } catch (java.util.regex.PatternSyntaxException e) {
      return null; // e.g. "[abc": taken literally, as bash does
    }
  }

  // ------------------------------------------------------------------ helpers

  static boolean isCard(String s) {
    return s.startsWith(CARD_PREFIX);
  }

  /**
   * "m65:/x" or "/x" -> "/x"; "m65:x" or "x" -> "x" (relative to the working directory, see
   * m65.cd); "m65:" -> "" (the working directory).
   */
  static String cardPath(String s) {
    return isCard(s) ? s.substring(CARD_PREFIX.length()) : s;
  }

  private static Path path(Mega65FileSystem fs, String s) {
    return isCard(s) ? fs.getPath(cardPath(s)) : Path.of(s);
  }

  // ------------------------------------------------------------------ disk images (x.d81:/PATH)

  /**
   * {@code IMAGE.d81:INNER}: a path into a disk image (the library's {@link ImagePath} rule), or
   * {@code IMAGE.img:INNER} / {@code IMAGE.hdd:INNER} into a FAT32, FAT16 or FAT12 disk image (a PC hard
   * disk image, opened in place: {@link Mega65FileSystem#openImage(Path, boolean)}). Images nest
   * ({@code m65:/z486/hdd.img:/GAMES/X.D81:/FILE}): the last boundary splits, and the image part
   * is a word of its own again.
   *
   * @param fat a FAT image ({@code .img}, {@code .hdd}), not a CBM one
   */
  record ImageWord(String image, String inner, boolean fat) {
    private static final java.util.regex.Pattern FAT =
        java.util.regex.Pattern.compile("(?i)^(.*\\.(?:img|hdd)):(.*)$", java.util.regex.Pattern.DOTALL);

    static Optional<ImageWord> of(String word) {
      var cbm = ImagePath.of(word).map(p -> new ImageWord(p.image(), p.inner(), false));
      var m = FAT.matcher(word);
      if (m.matches() && (cbm.isEmpty() || m.group(1).length() > cbm.get().image().length())) {
        return Optional.of(new ImageWord(m.group(1), m.group(2), true));
      }
      return cbm;
    }
  }

  /**
   * The disk images a command has opened, by image file, in the order opened (closed in reverse,
   * an image inside an image first, all before the card: see {@link #disks}).
   */
  private final Map<Path, java.nio.file.FileSystem> disks = new LinkedHashMap<>();
  private boolean disksWritable;

  /**
   * Lets a command use disk images; closing it closes them (and writes their changes). List it
   * after the card in try-with-resources, so the images close before the card does.
   */
  private Closeable disks(boolean writable) {
    disksWritable = writable;
    return () -> {
      IOException failure = null;
      var opened = new ArrayList<>(disks.values());
      java.util.Collections.reverse(opened);
      for (var disk : opened) {
        try {
          disk.close();
        } catch (IOException e) {
          failure = failure == null ? e : failure;
        }
      }
      disks.clear();
      diskFiles.clear();
      if (failure != null) {
        throw failure;
      }
    };
  }

  /**
   * The path {@code word} names: on the card ({@code m65:}, or plain if {@code plainIsCard}),
   * here, or inside a disk image ({@code ...x.d81:/PATH}, the image itself on the card or here).
   */
  private Path resolve(Mega65FileSystem card, String word, boolean plainIsCard) throws IOException {
    var image = ImageWord.of(word);
    if (image.isEmpty()) {
      if (isCard(word) || plainIsCard) {
        if (card == null) {
          throw new Failure("'" + word + "': a card path, but no card was opened");
        }
        return card.getPath(cardPath(word));
      }
      return Path.of(word);
    }
    Path imageFile = resolve(card, image.get().image(), plainIsCard);
    String inner = image.get().inner();
    var disk = image.get().fat() ? fatDisk(imageFile, image.get().image()) : disk(imageFile, image.get().image());
    return disk.getPath(inner.isEmpty() ? "/" : inner);
  }

  /** The image file of each disk image a command opened ({@link #where}). */
  private final Map<java.nio.file.FileSystem, Path> diskFiles = new HashMap<>();

  /**
   * A path as the tools write it, so that it can be pasted into their arguments again: on the
   * card {@code m65:/DIR/FILE}, inside a disk image {@code IMAGE:/FILE} (the image written so
   * too: {@code m65:/DIR/X.D81:/FILE}), a local one as it is.
   */
  String where(Path p) {
    Path image = diskFiles.get(p.getFileSystem());
    if (image != null) {
      return where(image) + ":" + p;
    }
    if (p.getFileSystem() instanceof Mega65FileSystem) {
      return CARD_PREFIX + p;
    }
    return p.toString();
  }

  /**
   * A FAT32, FAT16 or FAT12 disk image (a PC hard disk or floppy image) as a file system, opened in place: on the
   * card (or inside another such image) through the card's sectors, here as the local file.
   */
  private Mega65FileSystem fatDisk(Path image, String word) throws IOException {
    Path key = image.toAbsolutePath().normalize();
    if (disks.get(key) instanceof Mega65FileSystem open) {
      return open;
    }
    if (!Files.isRegularFile(image)) {
      throw new Failure("'" + word + "': " + (Files.exists(image) ? "not a disk image" : "No such file"));
    }
    boolean readOnly = !disksWritable || image.getFileSystem().isReadOnly();
    Mega65FileSystem disk;
    try {
      disk = image.getFileSystem() instanceof Mega65FileSystem card
          ? card.openImage(image, readOnly)
          : Mega65FileSystem.openImage(image, Map.of("readOnly", readOnly));
    } catch (java.nio.file.FileSystemException e) {
      throw new Failure("'" + word + "': " + (e.getReason() != null ? e.getReason() : e.getMessage()));
    }
    disks.put(key, disk);
    diskFiles.put(disk, image);
    return disk;
  }

  /**
   * Whether Commodore disk images on the card are opened in place ({@link
   * Mega65FileSystem#openInPlace}), else as a copy in memory written back whole on close (all
   * or nothing, the way before). {@code M65_IN_PLACE=0} chooses the copy; meant to become a
   * setting.
   */
  private boolean imagesInPlace() {
    return !"0".equals(env.get("M65_IN_PLACE"));
  }

  private CbmFileSystem disk(Path image, String word) throws IOException {
    Path key = image.toAbsolutePath().normalize();
    var disk = (CbmFileSystem) disks.get(key);
    if (disk == null) {
      if (!Files.isRegularFile(image)) {
        throw new Failure("'" + word + "': " + (Files.exists(image) ? "not a disk image" : "No such file"));
      }
      boolean writable = disksWritable && !image.getFileSystem().isReadOnly();
      // on the card (or in a PC disk image there): in place, a change writes only the blocks it
      // touches (1.6 s for any write into a D81 before: the whole image read and written back);
      // an empty file, which becomes a formatted image, the usual way
      var channel = imagesInPlace() && image.getFileSystem() instanceof Mega65FileSystem card && Files.size(image) > 0
          ? card.openInPlace(image, !writable)
          : writable ? Files.newByteChannel(image, StandardOpenOption.READ, StandardOpenOption.WRITE)
          : Files.newByteChannel(image, StandardOpenOption.READ);
      try {
        disk = CbmFileSystemProvider.newFileSystem(channel, Map.of("readOnly", !disksWritable));
      } catch (IOException e) {
        channel.close();
        throw new Failure("'" + word + "': " + e.getMessage());
      }
      disks.put(key, disk);
      diskFiles.put(disk, image);
    }
    return disk;
  }

  /**
   * dst/NAME, where NAME is the source's name as stored (card) or as given (local); in a disk
   * image's directory a CBM name derived from it ({@link #cbmTarget}).
   */
  private Path into(Path dir, Path src) throws IOException {
    String n = name(src);
    if (n.isEmpty()) {
      return dir;
    }
    if (dir.getFileSystem() instanceof CbmFileSystem) {
      if (src.getFileSystem() instanceof CbmFileSystem) {
        // from another image: the name is a CBM name already; the type goes along as a suffix
        var type = Files.readAttributes(src, CbmFileAttributes.class).fileType();
        String suffix = type == null || type == FileType.PRG || type == FileType.CBM ? ""
            : "_" + type.name().toLowerCase(Locale.ROOT).charAt(0);
        return dir.resolve(n + suffix);
      }
      return cbmTarget(dir, n);
    }
    return dir.resolve(n);
  }

  /** The CBM names this command has derived, per image directory (for the #2 of a collision). */
  private final Map<Path, Set<String>> derivedNames = new HashMap<>();

  /**
   * The path in a disk image's directory for a file named {@code name} on the PC or the card
   * (copied into the directory, without a name of its own): a {@code .prg}, {@code .seq},
   * {@code .usr} or {@code .del} extension becomes the type; lower case (shown as capitals by a
   * C64 after power-on); {@code _} becomes {@code ←} (its classic PETSCII equivalent), what
   * PETSCII lacks becomes {@code -}; at most 16 characters; a name this command has used in the
   * directory already gets {@code #2}, {@code #3} ... at the end (as DOS did with {@code ~2};
   * PETSCII has no {@code ~}).
   */
  private Path cbmTarget(Path dir, String name) {
    var derived = ((CbmFileSystem) dir.getFileSystem()).deriveName(name);
    Set<String> used = derivedNames.computeIfAbsent(dir.toAbsolutePath().normalize(), k -> new HashSet<>());
    String candidate = derived.name();
    for (int k = 2; !used.add(candidate); k++) {
      candidate = derived.withTail("#" + k);
    }
    return dir.resolve(candidate);
  }

  private static String name(Path p) throws IOException {
    Path real = p.getFileSystem() == FileSystems.getDefault() ? p.toAbsolutePath().normalize() : p.toRealPath();
    return real.getFileName() == null ? "" : real.getFileName().toString();
  }

  /**
   * The card, if one of {@code words} is a card path ({@code m65:}); null otherwise, so work on
   * this computer never touches the MEGA65.
   */
  private Mega65FileSystem cardFor(List<String> words, boolean readOnly) throws IOException {
    return words.stream().anyMatch(M65fs::isCard) ? openCard(readOnly) : null;
  }

  /** Opens the card (the MEGA65's program is frozen until the file system is closed). */
  private Mega65FileSystem openCard(boolean readOnly) throws IOException {
    Map<String, Object> e = new HashMap<>();
    e.put("readOnly", readOnly);
    String image = env.get("M65_IMAGE");
    if (image != null && !image.isBlank()) {
      return Mega65FileSystem.openImage(Path.of(image), e);
    }
    e.put("target", machine());
    var fs = (Mega65FileSystem) FileSystems.newFileSystem(URI.create("mega65://auto/"), e);
    fs.showStatus(commandLine, null);
    return fs;
  }

  private void requireMachine() {
    String image = env.get("M65_IMAGE");
    if (image != null && !image.isBlank()) {
      throw new Failure("needs a MEGA65, not an image file (M65_IMAGE is set)");
    }
  }

  private Target target() throws IOException {
    return Target.parse(machine());
  }


  /** The MEGA65's address ({@code fe80::…%if}), as {@link Mega65Finder#find} finds it. */
  private String machine() throws IOException {
    return Mega65Finder.find(env);
  }

  /** The release version (from the build), e.g. {@code 0.1.0}. */
  static String version() {
    try (var in = M65fs.class.getResourceAsStream("/io/github/paw/m65fs/version.properties")) {
      var p = new java.util.Properties();
      if (in != null) {
        p.load(in);
      }
      return p.getProperty("version", "unknown");
    } catch (IOException e) {
      return "unknown";
    }
  }

  /**
   * Removes and returns the short flags (clusters like {@code -rp} allowed) from the arguments;
   * {@code --} ends option parsing.
   */
  private Set<Character> flags(List<String> a, String allowed) {
    Set<Character> f = new HashSet<>();
    List<String> operands = new ArrayList<>();
    boolean done = false;
    for (String s : a) {
      if (!done && s.equals("--")) {
        done = true;
      } else if (!done && s.length() > 1 && s.startsWith("-")) {
        for (char c : s.substring(1).toCharArray()) {
          if (allowed.indexOf(c) < 0) {
            throw new Failure("invalid option -- '" + c + "'\nusage: " + usageOf(prog.substring(4)));
          }
          f.add(c);
        }
      } else {
        operands.add(s);
      }
    }
    a.clear();
    a.addAll(operands);
    return f;
  }

  private static MachineMode mode(List<String> a, MachineMode def) {
    String m = option(a, "--mode");
    if (m == null || m.equals("auto")) {
      return def;
    }
    return switch (m.toLowerCase(Locale.ROOT)) {
      case "c64", "go64" -> MachineMode.C64;
      case "mega65", "m65", "c65" -> MachineMode.MEGA65;
      default -> throw new Failure("--mode must be c64, mega65 or auto");
    };
  }

  private static Video video(List<String> a) {
    boolean pal = a.remove("--pal");
    boolean ntsc = a.remove("--ntsc");
    if (pal && ntsc) {
      throw new Failure("--pal and --ntsc exclude each other");
    }
    return pal ? Video.PAL : ntsc ? Video.NTSC : Video.UNCHANGED;
  }

  private static String option(List<String> a, String name) {
    int i = a.indexOf(name);
    if (i < 0) {
      return null;
    }
    if (i + 1 >= a.size()) {
      throw new Failure(name + " needs a value");
    }
    a.remove(i);
    return a.remove(i);
  }

  private String oneOperand(List<String> a, String what) {
    if (a.size() != 1 || a.getFirst().startsWith("-")) {
      throw new Failure((a.isEmpty() ? "missing " + what : "unexpected arguments") + "\nusage: "
          + usageOf(prog.substring(4)));
    }
    return a.removeFirst();
  }

  private void noOperands(List<String> a) {
    if (!a.isEmpty()) {
      throw new Failure("unexpected argument '" + a.getFirst() + "'");
    }
  }

  static String usageOf(String cmd) {
    return switch (cmd) {
      case "ls" -> "m65.ls [-lRd] [--dir-like] [--color|--no-color] [PATH...]";
      case "tree" -> "m65.tree [-d] [-L LEVEL] [DIR]";
      case "cd" -> "m65.cd [DIR]";
      case "pwd" -> "m65.pwd";
      case "cp" -> "m65.cp [-rRnfpv] [--basic=2|4|35|7|65 [--lower]] SOURCE... DEST\n"
          + "       (card paths: m65:/PATH; SOURCE - = standard input; --basic: tokenize BASIC text)";
      case "mv" -> "m65.mv [-nfv] SOURCE... DEST";
      case "rm" -> "m65.rm [-rRfv] PATH...";
      case "mkdir" -> "m65.mkdir [-pv] [-s BLOCKS] DIR...";
      case "dsplit" -> "m65.dsplit [-rv] [-m MAX] [--dry-run] DIR...";
      case "cat" -> "m65.cat [-pPb] [--petscii=lower|upper] [--basic[=2|4|35|7|65]] [--color|--no-color] FILE...";
      case "stat" -> "m65.stat [--color|--no-color] PATH...";
      case "df" -> "m65.df [--contiguous] | m65.df [--color|--no-color] IMAGE|DIR...";
      case "defrag" -> "m65.defrag [--fix] [DIR]";
      case "boot" -> "m65.boot [--no-listen] SLOT\n       (starts the core in that flash slot, see m65.flash --list; ends what is\n"
          + "       running; a power cycle starts the default core again; then switches\n"
          + "       remote mode on as m65.listen does, --no-listen: not)";
      case "listen" -> "m65.listen   (switches the MEGA65's remote mode on, as SHIFT+£ on it does; needs DIP\n"
          + "       switch 2 on, and is needed after every reset: the switch alone doesn't do it.\n"
          + "       It reaches every MEGA65 on the network: one already listening is switched off)";
      case "run" -> "m65.run [--reset] [--mount IMAGE] [--mode c64|mega65] [--pal|--ntsc] [--no-run]"
          + " [--no-tail|--mirror|--ticks=N] [--jump HEX] FILE.prg\n"
          + "       m65.run [--reset] [--mode c64|mega65] IMAGE.d81[:/PROGRAM]   (a disk, also on the card:"
          + " m65:/IMAGE.D81)\n"
          + "       m65.run [--basic=65|2] [--lower] [...] FILE.bas\n"
          + "       m65.run -i LINES|- [--lower] [...] [FILE]\n"
          + "       m65.run --mirror|--ticks=N [...]   (no FILE: BASIC at READY with the screen mirror on)\n"
          + "       (FILE: a program on this computer; --mount: a disk image as drive 8 for its data,\n"
          + "       on the card (m65:/DIR/IMAGE) or here (copied to m65:/" + MOUNT_COPY + ".D81 first, as by\n"
          + "       m65.mount); --mode: the mode instead of by the load address (a BASIC program is moved\n"
          + "       as LOAD does; with --jump a reset first, then SYS); a program in a D81: m65.run\n"
          + "       m65:/DIR/IMAGE.D81:/PROGRAM; device 4 prints to m65.tail (both modes), --no-tail:\n"
          + "       not; --mirror: MEGA65 mode sends its screen to m65.mirror, --ticks=N: N times a\n"
          + "       second (1-60, default 25; implies --mirror); -i/--immediate: MEGA65 mode types LINES, BASIC in immediate mode, instead\n"
          + "       of RUN, without FILE at READY; repeatable, -: standard input;\n"
          + "       no reset unless --reset: BASIC must wait at READY in the program's mode, which gets\n"
          + "       the program; mounts, working directory and ROM stay, the printer and --mirror\n"
          + "       are installed into it; --reset: a reset first, needed by --pal, --ntsc and\n"
          + "       --jump with --mode)";
      case "reset" -> "m65.reset [--mode mega65|c64] [--pal|--ntsc] [--rom[=ROMFILE]]";
      case "mount" -> "m65.mount IMAGE | m65.mount -u   (an image on the card, m65:/DIR/IMAGE, or here:\n"
          + "       copied to m65:/" + MOUNT_COPY + ".D81 (.D64, ...) first, which the next local image overwrites;\n"
          + "       -u detaches the images of both drives, as MOUNT without arguments does, removes those\n"
          + "       copies and makes BASIC 65 forget the images it mounts again at a reset (ROM 920423))";
      case "touch" -> "m65.touch [-n DISKNAME] [-i ID] FILE...   (card paths: m65:/PATH)";
      case "peek" -> "m65.peek ADDRESS_HEX [COUNT]\n"
          + "       (COUNT: bytes, default 16; decimal, or hex as $100 or 0x100)";
      case "poke" -> "m65.poke ADDRESS_HEX BYTE_HEX...";
      case "petsciishot" -> "m65.petsciishot [--color|--no-color] [--upper|--lower]";
      case "tail" -> "m65.tail [--color|--no-color] [--upper|--lower]   (what a program started by m65.run\n"
          + "       prints on device 4: OPEN 4,4:CMD 4 or PRINT#4; until Ctrl+C)";
      case "cmd" -> "m65.cmd [--color|--no-color] [--upper|--lower] [COMMAND...|-f FILE]   (runs BASIC commands in\n"
          + "       the BASIC that waits at READY (BASIC 65, or BASIC 2 in C64 mode), without a reset, and\n"
          + "       prints their output: what BASIC prints to the screen, as it is printed (also a program's\n"
          + "       after RUN); errors (?... ERROR) on standard error, exit status 1; without COMMAND one\n"
          + "       command per line of standard input (on a terminal with line editing, history kept in\n"
          + "       ~/.local/state/m65fs/cmd_history or $M65_CMD_HISTORY (empty: none), Tab\n"
          + "       completion of keywords); at most " + BasicTokenizer.MAX_TYPED_LINE + " characters a command (C64 mode 80);\n"
          + "       letters in the current case set unless --upper/--lower; Ctrl+C while a command runs\n"
          + "       presses RUN/STOP on the MEGA65; a command ending in : REM NOWAIT is typed, not waited\n"
          + "       for (a program that starts and runs on); a line starting with a dot is m65.cmd's\n"
          + "       own, never typed (no BASIC command starts so), shown as typed, Tab completes it:\n       "
          + DOT_COMMANDS
          + ";\n       -f FILE: the commands in FILE, which stop at the first error; lines starting with #\n"
          + "       are comments (a script: #!/usr/bin/env -S m65.cmd -f))";
      case "mirror" -> "m65.mirror [-i] [--ticks=N] [--color|--no-color] [--upper|--lower] [--no-scrollback]\n"
          + "       (the screen of a program started by m65.run --mirror in MEGA65 mode, live; rows scrolled\n"
          + "       off its top go to the terminal's scrollback (--no-scrollback: a screen of its own);\n"
          + "       -i/--interactive: what you type goes to the MEGA65's keyboard (any program, any mode);\n"
          + "       --ticks=N: the mirror on the MEGA65 sends N times a second (1-60; kept while it runs,\n"
          + "       also after a reset); until Ctrl+C, with -i Ctrl+D (Ctrl+C, Esc: RUN/STOP))";
      case "flash" -> "m65.flash --list | m65.flash [--boot [--no-listen]] CORE.cor SLOT |\n"
          + "       m65.flash --copy FROM TO | m65.flash --erase SLOT | m65.flash --save SLOT CORE.cor\n"
          + "       (--list: the cores in the flash slots; CORE.cor: a core file on this computer, replaces\n"
          + "       what is in SLOT, any but 0, the factory core; --boot: then starts it; --copy: the core in\n"
          + "       slot FROM into slot TO, replacing what is there; --erase: SLOT holds no core any more,\n"
          + "       any but 0; --save: the core in SLOT into a core file, on this computer or m65:PATH on the\n"
          + "       card (copied on the MEGA65, the core never crosses the network); a directory: the file\n"
          + "       is named after the core)";
      case "rom" -> "m65.rom [FILE...]\n"
          + "       (without FILE: the ROM the MEGA65 runs; FILE: what a ROM file is, on this computer or\n"
          + "       m65:PATH on the card; kind, version and CRC32 from the file's content)";
      case "iec" -> "m65.iec --renumber OLD NEW\n"
          + "       (the drive at unit OLD answers at NEW from now on (8-30): internal drive 0 or 1, or one on\n"
          + "       the IEC bus, whichever answers at OLD (the internal ones first); with \"U0>\", else the\n"
          + "       1541's M-W 119; typed into the BASIC waiting at READY, MEGA65 or C64 mode. Lasts until\n"
          + "       the drive is switched off; the internal drives' numbers until a reset or GO64)";
      case "discover" -> "m65.discover";
      default -> "m65 COMMAND [ARGS]";
    };
  }

  private static void usage(PrintStream s) {
    s.println("""
        m65 tools: the MEGA65's SD card and machine over Ethernet, in the style of the Unix
        core utilities. Each tool is m65.COMMAND (or: m65 COMMAND).

        files (card paths always start with m65: m65:/PATH, or m65:PATH relative to the
        working directory; plain paths are on this computer, in every tool; wildcards * ? [...] work in
        card paths: m65.cp m65:/roms/* .; inside D64/D71/D81/D80/D82 images: IMAGE.d81:/PATH, on the
        card or here: m65.cp notes.txt m65:/x.d81:/notes_s, m65.ls m65:/x.d81:/; a name ending
        in _s _p _u _d gets that type: SEQ PRG USR DEL, default PRG; inside PC hard disk and
        floppy images (FAT32/16/12, e.g. the z486 core's, written in place): m65:/z486/hdd.img:/DOS/X.TXT
        (.img, .hdd; images nest: hdd.img:/GAMES/X.D81:/FILE); ls, cat, stat and df show
        PETSCII colour codes as colours on a terminal: --color / --no-color to choose)
          m65.ls [-lRd] [PATH...]             list; -l sizes/times/[fragmented], -R recursive;
                                              --dir-like in a disk image: as DIR, header,
                                              directory order, blocks free
          m65.tree [-d] [-L LEVEL] [DIR]      tree view with sizes, dates, directory totals;
                                              -d directories only, -L depth
          m65.cd [DIR]                        change the working directory (root without DIR);
                                              the MEGA65 keeps it: same as CHDIR "DIR",U12
          m65.pwd                             print the working directory (m65:/DIR)
          m65.cp [-rRnfpv] SOURCE... DEST     copy like cp: computer <-> card, card -> card;
                                              -r directories, -n keep existing, -p keep times;
                                              card files are always written contiguously; --basic=N:
                                              tokenize BASIC text into a program file
          m65.mv [-nfv] SOURCE... DEST        move/rename on the card (overwrites unless -n)
          m65.rm [-rRfv] PATH...              delete (-r directories, -f ignore missing)
          m65.mkdir [-pv] [-s BLOCKS] DIR...  create directories; in a D81 image a subdirectory
                                              (a partition: 400 blocks, or -s, whole tracks)
          m65.touch [-n NAME] FILE...         create empty files or set their time, like touch;
                                              a new *.d64/d71/d81/d80/d82 becomes an empty disk
                                              image (disk name NAME, default "new disk")
          m65.cat [-pPb] FILE...              print files; PETSCII text (as TYPE shows it)
                                              as readable text: -p lower/upper case set
                                              (text files), -P upper case/graphics set;
                                              -b BASIC programs as LIST shows them (C64,
                                              PET, C16, C128, MEGA65 by load address;
                                              --basic=2|4|35|7|65)
          m65.stat PATH...                    details: 8.3 name, start sector, contiguous
          m65.df [--contiguous]               size and free space (+ largest free run, slow)
          m65.df IMAGE...                     disk name, ID, DOS type and blocks free of disk
                                              images, a line each
          m65.dsplit [-rv] [-m MAX] [--dry-run] DIR...
                                              files of DIR into subdirectories of at most
                                              MAX (250) by name: 0-C, D-G, R, Sa-Sd ... (for
                                              cores that load only so many entries); -r
                                              every directory below DIR with more than MAX;
                                              on the card (m65:/DIR, /DIR) or a local
                                              directory (one that exists here)
          m65.defrag [--fix] [DIR]            list fragmented files; --fix defragments them

        machine
          m65.run [--mode c64|mega65] IMAGE.d81[:/PROGRAM]
                                              copy a local .d81 to the card (as m65.mount
                                              does), mount it, reset, run its first
                                              program; or m65:/DIR/IMAGE.D81 from the card
          m65.run [--mount IMAGE] [--mode c64|mega65] [--jump HEX] FILE.prg
                                              load a program from this computer into memory
                                              and start it ($0801 -> C64 mode, $2001 ->
                                              MEGA65 mode); --mount: a disk image as drive 8
                                              for the program's data, on the card or here
                                              (copied to the card first, as m65.mount
                                              does); --mode: instead of by load address
                                              (BASIC moved as LOAD does; with --jump: reset
                                              first, then SYS); a program in a D81: m65.run
                                              IMAGE.D81:/PROGRAM; --pal/--ntsc, --no-run;
                                              FILE.bas: BASIC text, tokenized first
                                              (--basic=65 default, --basic=2 C64 mode);
                                              device 4 is a printer whose output
                                              m65.tail shows (--no-tail: not);
                                              --mirror: m65.mirror shows the screen
                                              (--ticks=N: N times a second, default 25);
                                              -i LINES (-: stdin): type them in immediate
                                              mode instead of RUN (FILE optional)
          m65.reset [--mode mega65|c64]       reset; MEGA65 mode also detaches drive 0, and
                                              keeps the screen mirror when m65.mirror runs;
                                              --rom=FILE: with that ROM (until power-on),
                                              --rom: with the card's MEGA65.ROM again
          m65.rom [FILE...]                   the ROM the MEGA65 runs, or what ROM files are
                                              (MEGA65/C65/OpenROMs, version, CRC32)
          m65.mount IMAGE                     attach a disk image as drive 0, from the card
                                              or from here (copied to m65:/M65MOUNT.D81 or
                                              .D64 first, overwriting the last such copy)
          m65.mount -u                        detach the disk images (as MOUNT does) and
                                              remove the copies of local ones
          m65.peek ADDRESS_HEX [COUNT]        hex dump of the running program's memory
                                              (28-bit addresses)
          m65.poke ADDRESS_HEX BYTE_HEX...    write bytes into it
          m65.petsciishot [--color|--no-color] [--upper|--lower]
                                              the text screen as Unicode (colours on a
                                              terminal)
          m65.tail [--color|--no-color] [--upper|--lower]
                                              live output of a program started by m65.run:
                                              what it prints on device 4 (OPEN 4,4:CMD 4,
                                              PRINT#4), sent as it is printed, the program
                                              doesn't stop; until Ctrl+C
          m65.cmd [--color|--no-color] [--upper|--lower] [COMMAND...]
                                              BASIC 65 commands typed into the BASIC
                                              waiting at READY, what they print here as it
                                              comes (errors on stderr, exit 1); no COMMAND:
                                              one per line of standard input
          m65.mirror [-i] [--ticks=N] [--color|--no-color] [--upper|--lower] [--no-scrollback]
                                              live copy of the text screen of a program
                                              started by m65.run --mirror (MEGA65 mode):
                                              only what changes is sent; rows scrolled off
                                              its top go to the terminal's scrollback;
                                              -i: typing goes to the MEGA65; --ticks=N:
                                              N updates a second (1-60); until Ctrl+C
          m65.flash --list                    the cores in the flash slots: name, version, what
                                              each is booted for
          m65.flash CORE.cor SLOT             write a core file from this computer into a slot
                                              and verify it (any slot but 0); --boot: then
                                              start it
          m65.boot [--no-listen] SLOT         start the core in a flash slot (power cycle: back
                                              to the default core), then as m65.listen
          m65.listen                          switch remote mode on, as SHIFT+£ on the MEGA65
                                              (needs DIP switch 2 on; after every reset)
          m65.discover                        print the MEGA65's address and MAC address

        setup
          m65 install [DIR]                   install m65, the m65.* commands and bash
                                              completion (default ~/.local/bin; Windows:
                                              %LOCALAPPDATA%\\Programs\\m65); --no-completion
          m65 uninstall [DIR]                 remove exactly that again
          m65 completion bash|install|uninstall
                                              bash tab completion only, also for card paths

        environment
          M65_TARGET=fe80::...%eth0           MEGA65 address (default: found automatically
                                              and remembered in ~/.cache/m65fs/target)
          M65_IMAGE=card.img                  use an SD card image instead of a MEGA65

        exit status: 0 ok, 1 error (m65.defrag: 1 fragmented files remain, 2 error)""");
  }
}
