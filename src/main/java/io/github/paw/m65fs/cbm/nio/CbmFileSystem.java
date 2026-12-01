package io.github.paw.m65fs.cbm.nio;

import io.github.paw.m65fs.cbm.CbmVolume;
import io.github.paw.m65fs.cbm.DirEntry;
import io.github.paw.m65fs.cbm.Directory;
import io.github.paw.m65fs.cbm.FileType;
import io.github.paw.m65fs.cbm.Petscii;
import io.github.paw.m65fs.nio.Globs;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.FileSystemException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.WatchService;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A D64, D71 or D81 image as a file system: the files of the disk, and on a D81 its
 * subdirectories. Writing works everywhere, including creating and deleting D81 subdirectories
 * (partitions); every change is written to the image when it is complete (a file: when its
 * channel is closed). File names are PETSCII shown as Unicode in the lower/upper
 * case set by default (as VICE's {@code c1541}: {@code GAME} on the disk is {@code game} here),
 * or the upper case/graphics set (env {@code "charset": "upper"}).
 *
 * <p>{@code /__HEADER__} is the disk's header as a text file of three lines: the disk name, the
 * disk ID and the DOS type, as {@code DIR} shows them ({@code NEW DISK}, {@code 00}, {@code 3D}),
 * in the file system's character set. Writing it changes them (a name longer than 16 characters
 * is cut); deleting it does nothing (a disk
 * always has a header). It is not listed unless the env
 * says {@code "listHeader": true} (so copying a disk's files doesn't copy it); {@code _} is in no
 * CBM name, so it can't collide with a file.
 *
 * <p>{@code __ENTRY_SEQUENCE__} in every directory (never listed) is the order of its entries:
 * their names, one per line, in directory order. Writing the same names in another order puts
 * the entries in that order on the disk (as a directory editor does; the files stay where they
 * are).
 */
public final class CbmFileSystem extends FileSystem {

  /** What a path leads to: a directory (the root, or a D81 subdirectory) or a file. */
  sealed interface Node permits DirectoryNode, FileNode, PseudoNode {}

  /** A text file that isn't a file of the disk: {@code /__HEADER__}, {@code __ENTRY_SEQUENCE__}. */
  sealed interface PseudoNode extends Node permits HeaderNode, SequenceNode {}

  /** A directory; {@code entry} is null for the root. */
  record DirectoryNode(Directory directory, DirEntry entry) implements Node {}

  record FileNode(DirEntry entry) implements Node {}

  /** {@code /__HEADER__}: the disk name, ID and DOS type as text. */
  record HeaderNode() implements PseudoNode {}

  /** {@code DIR/__ENTRY_SEQUENCE__}: the names of {@code dir}'s entries in directory order. */
  record SequenceNode(DirectoryNode dir) implements PseudoNode {}

  /** The name of the header pseudo-file in the root directory. */
  public static final String HEADER = "__HEADER__";

  /** The name of the entry order pseudo-file in every directory. */
  public static final String ENTRY_SEQUENCE = "__ENTRY_SEQUENCE__";

  private final CbmFileSystemProvider provider;
  private final boolean listHeader;
  private final CbmVolume volume;
  private final URI image;
  private final FileTime time;
  private final Petscii.Charset charset;
  private final Runnable onClose;
  private volatile boolean open = true;

  CbmFileSystem(CbmFileSystemProvider provider, CbmVolume volume, URI image, FileTime time, Petscii.Charset charset,
      boolean listHeader, Runnable onClose) {
    this.listHeader = listHeader;
    this.provider = provider;
    this.volume = volume;
    this.image = image;
    this.time = time;
    this.charset = charset;
    this.onClose = onClose;
  }

  /** The disk image as a volume (its format, disk name, BAM). */
  public CbmVolume volume() {
    return volume;
  }

  /** The character set of names in this file system. */
  public Petscii.Charset charset() {
    return charset;
  }

  /** The disk name as shown in this file system's character set. */
  public String diskName() {
    return Petscii.toName(volume.diskName(), charset);
  }

  @Override
  public CbmFileSystemProvider provider() {
    return provider;
  }

  @Override
  public synchronized void close() throws IOException {
    if (open) {
      open = false;
      try (volume) {
        if (volume.hasChanges()) {
          volume.commit();
        }
      } finally {
        onClose.run();
      }
    }
  }

  @Override
  public boolean isOpen() {
    return open;
  }

  @Override
  public boolean isReadOnly() {
    return !volume.isWritable();
  }

  @Override
  public String getSeparator() {
    return "/";
  }

  @Override
  public Iterable<Path> getRootDirectories() {
    return List.of(root());
  }

  @Override
  public Iterable<FileStore> getFileStores() {
    return List.of(new CbmFileStore(this));
  }

  @Override
  public Set<String> supportedFileAttributeViews() {
    return Set.of("basic", "cbm");
  }

  @Override
  public CbmPath getPath(String first, String... more) {
    return CbmPath.parse(this, first, more);
  }

  /** {@code glob:} (as documented for {@link FileSystem#getPathMatcher}) and {@code regex:}; case sensitive. */
  @Override
  public PathMatcher getPathMatcher(String syntaxAndPattern) {
    int colon = syntaxAndPattern.indexOf(':');
    if (colon <= 0) {
      throw new IllegalArgumentException("Syntax:pattern expected: " + syntaxAndPattern);
    }
    String pattern = syntaxAndPattern.substring(colon + 1);
    String regex = switch (syntaxAndPattern.substring(0, colon).toLowerCase()) {
      case "glob" -> Globs.toRegex(pattern);
      case "regex" -> pattern;
      default -> throw new UnsupportedOperationException("Syntax " + syntaxAndPattern.substring(0, colon));
    };
    var p = Pattern.compile(regex);
    return path -> p.matcher(path.toString()).matches();
  }

  @Override
  public UserPrincipalLookupService getUserPrincipalLookupService() {
    throw new UnsupportedOperationException("No users in a disk image");
  }

  @Override
  public WatchService newWatchService() {
    throw new UnsupportedOperationException("Watch service not supported");
  }

  // ------------------------------------------------------------------ for the provider

  CbmPath root() {
    return new CbmPath(this, true, List.of());
  }

  URI uriFor(CbmPath absolute) {
    return URI.create(provider.getScheme() + ":" + image + "!" + absolute);
  }

  /** The node at {@code path}. */
  Node node(CbmPath path) throws IOException {
    ensureOpen();
    Node node = new DirectoryNode(volume.root(), null);
    var names = path.toAbsolutePath().normalize().names();
    if (names.equals(List.of(HEADER))) {
      return new HeaderNode();
    }
    for (int i = 0; i < names.size(); i++) {
      String name = names.get(i);
      if (!(node instanceof DirectoryNode dir)) {
        throw new NotDirectoryException(path.toString());
      }
      if (name.equals(ENTRY_SEQUENCE) && i == names.size() - 1) {
        return new SequenceNode(dir);
      }
      DirEntry e = lookup(dir.directory(), name).orElseThrow(() -> new NoSuchFileException(path.toString()));
      node = e.type() == FileType.CBM ? new DirectoryNode(volume.subdirectory(e), e) : new FileNode(e);
    }
    return node;
  }

  /** The names in directory {@code dir}, in directory order. */
  List<String> list(DirectoryNode dir) throws IOException {
    ensureOpen();
    var names = new ArrayList<String>();
    if (listHeader && dir.entry() == null) {
      names.add(HEADER);
    }
    for (var e : volume.list(dir.directory())) {
      names.add(name(e));
    }
    return names;
  }

  /**
   * The name of {@code e} in paths: its PETSCII name (see {@link Petscii#toName}), except for
   * GEOS files, whose names GEOS writes in ASCII with small letters: those show as ASCII.
   */
  String name(DirEntry e) {
    return e.isGeos() ? geosName(e.name()) : Petscii.toName(e.name(), charset);
  }

  /**
   * A GEOS name: $20-$7E as ASCII, except {@code /} ({@code ∕}, as in PETSCII names: paths) and
   * {@code _} ({@code ←}: the type suffix); other bytes as in PETSCII names.
   */
  String geosName(byte[] name) {
    var sb = new StringBuilder();
    for (byte b : name) {
      int c = b & 0xff;
      if (c == '/') {
        sb.append('\u2215');
      } else if (c == '_') {
        sb.append('\u2190');
      } else if (c >= 0x20 && c <= 0x7e) {
        sb.append((char) c);
      } else {
        sb.append(Petscii.toName(new byte[] {b}, charset));
      }
    }
    return sb.toString();
  }

  /** The bytes of a GEOS name made by {@link #geosName}, or empty if {@code text} can't be one. */
  Optional<byte[]> geosBytes(String text) {
    var out = new java.io.ByteArrayOutputStream();
    for (int cp : text.codePoints().toArray()) {
      if (cp == '\u2215') {
        out.write('/');
      } else if (cp == '\u2190') {
        out.write('_');
      } else if (cp >= 0x20 && cp <= 0x7e && cp != '/' && cp != '_') {
        out.write(cp);
      } else {
        var b = Petscii.fromName(new String(Character.toChars(cp)), charset);
        if (b.isEmpty()) {
          return Optional.empty();
        }
        out.writeBytes(b.get());
      }
    }
    return Optional.of(out.toByteArray());
  }

  /**
   * The visible entry of {@code dir} that the path name {@code text} names: a GEOS file by its
   * ASCII name, any other by its PETSCII bytes; a type suffix ({@code _s} ...) may follow.
   */
  Optional<DirEntry> lookup(Directory dir, String text) throws IOException {
    String plain = text.matches("(?s).+_[spudSPUD]") ? text.substring(0, text.length() - 2) : text;
    Optional<byte[]> petscii = TypedName.parse(text, charset).map(TypedName::name);
    for (var e : volume.list(dir)) {
      boolean match = e.isGeos()
          ? geosName(e.name()).equals(text) || geosName(e.name()).equals(plain)
          : petscii.isPresent() && Arrays.equals(e.name(), petscii.get());
      if (match) {
        return Optional.of(e);
      }
    }
    return Optional.empty();
  }

  byte[] read(FileNode file) throws IOException {
    ensureOpen();
    return volume.read(file.entry());
  }

  CbmAttributes attributes(Node node) throws IOException {
    ensureOpen();
    return switch (node) {
      case DirectoryNode(var dir, var e) when e == null -> new CbmAttributes(true, 0, time, null, false, true, 0, null);
      case DirectoryNode(var dir, var e) -> new CbmAttributes(true, 0, time, FileType.CBM, e.isLocked(), e.isClosed(),
          e.blocks(), e.start());
      case FileNode(var e) -> new CbmAttributes(false, sizeOrUnknown(e), time, e.type(), e.isLocked(), e.isClosed(),
          e.blocks(), e.start());
      case PseudoNode n -> new CbmAttributes(false, content(n).length, time, null, false, true, 0, null);
    };
  }

  /** A pseudo-file's text (UTF-8). */
  byte[] content(PseudoNode node) throws IOException {
    return switch (node) {
      case HeaderNode h -> header();
      case SequenceNode(var dir) -> sequence(dir);
    };
  }

  /** Writes a pseudo-file's text: the header, or the order of a directory. */
  void write(PseudoNode node, byte[] content) throws IOException {
    switch (node) {
      case HeaderNode h -> writeHeader(content);
      case SequenceNode(var dir) -> writeSequence(dir, content);
    }
  }

  /** {@code __ENTRY_SEQUENCE__}'s content: the names of {@code dir}'s entries, one per line, in directory order. */
  byte[] sequence(DirectoryNode dir) throws IOException {
    var text = new StringBuilder();
    for (var e : volume.list(dir.directory())) {
      text.append(name(e)).append('\n');
    }
    return text.toString().getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Writes {@code __ENTRY_SEQUENCE__}: the names of the directory's entries, each once, in their
   * new order (a name the directory has twice: twice, its entries keep their order among
   * themselves); empty lines at the end and {@code \r} before newlines are ignored. Entries that
   * are not listed (deleted ones a DOS left as they were) go after the others.
   */
  synchronized void writeSequence(DirectoryNode dir, byte[] content) throws IOException {
    ensureOpen();
    String where = (dir.entry() == null ? "/" : name(dir.entry()) + "/") + ENTRY_SEQUENCE;
    var lines = new ArrayList<>(List.of(new String(content, StandardCharsets.UTF_8).split("\r?\n", -1)));
    while (!lines.isEmpty() && lines.getLast().isEmpty()) {
      lines.removeLast();
    }
    var byName = new java.util.LinkedHashMap<String, java.util.ArrayDeque<DirEntry>>();
    var visible = volume.list(dir.directory());
    for (var e : visible) {
      byName.computeIfAbsent(name(e), k -> new java.util.ArrayDeque<>()).add(e);
    }
    var order = new ArrayList<DirEntry>();
    for (var line : lines) {
      var same = byName.get(line);
      if (same == null || same.isEmpty()) {
        throw new FileSystemException(where, null, visible.stream().anyMatch(e -> name(e).equals(line))
            ? "\"" + line + "\" is in the new order more often than in the directory"
            : "\"" + line + "\" is not in the directory");
      }
      order.add(same.removeFirst());
    }
    for (var rest : byName.entrySet()) {
      if (!rest.getValue().isEmpty()) {
        throw new FileSystemException(where, null, "\"" + rest.getKey() + "\" is missing in the new order");
      }
    }
    for (var e : volume.entries(dir.directory())) {
      if (!visible.contains(e)) {
        order.add(e);
      }
    }
    volume.reorder(dir.directory(), order);
    volume.commit();
  }

  /** {@code /__HEADER__}'s content: disk name, ID and DOS type, one per line (UTF-8). */
  byte[] header() {
    ensureOpen();
    return (Petscii.toName(volume.diskName(), charset) + "\n" + Petscii.toName(volume.diskId(), charset) + "\n"
        + Petscii.toName(volume.dosType(), charset) + "\n").getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Writes {@code /__HEADER__}: three lines (disk name, without spaces at its end, cut to 16
   * characters if longer; ID and DOS type of 2 characters each, spaces count); empty lines at the
   * end and {@code \r} before newlines are ignored.
   */
  synchronized void writeHeader(byte[] content) throws IOException {
    ensureOpen();
    String text = new String(content, StandardCharsets.UTF_8);
    var lines = new ArrayList<>(List.of(text.split("\r?\n", -1)));
    while (!lines.isEmpty() && lines.getLast().isBlank()) {  // empty lines at the end don't count
      lines.removeLast();
    }
    if (lines.size() != 3) {
      throw new FileSystemException("/" + HEADER, null,
          "Three lines expected: disk name, disk ID (2 characters), DOS type (2 characters)");
    }
    byte[] name = headerField(lines.get(0).stripTrailing(), "disk name", 0, Integer.MAX_VALUE);
    name = Arrays.copyOf(name, Math.min(name.length, 16));  // a longer name is cut
    byte[] id = headerField(lines.get(1), "disk ID", 2, 2);
    byte[] dos = headerField(lines.get(2), "DOS type", 2, 2);
    volume.setHeader(name, id, dos);
    volume.commit();
  }

  private byte[] headerField(String text, String what, int min, int max) throws FileSystemException {
    byte[] b = Petscii.fromName(text, charset).orElseThrow(() -> new FileSystemException("/" + HEADER, null,
        "The " + what + " has characters without a PETSCII equivalent: " + text));
    if (b.length < min || b.length > max) {
      throw new FileSystemException("/" + HEADER, null, "The " + what + " has " + min + " characters: " + text);
    }
    return b;
  }

  /** The file's size, or -1 if its chain is broken (see {@link CbmFileAttributes#size()}). */
  private long sizeOrUnknown(DirEntry e) {
    try {
      return volume.size(e);
    } catch (IOException x) {
      return -1;
    }
  }

  // ------------------------------------------------------------------ changes

  /**
   * A name as written in a path: the PETSCII name, and the type if it ends in {@code _s},
   * {@code _p}, {@code _u} or {@code _d} (SEQ, PRG, USR, DEL; not part of the name). {@code _}
   * can't be part of a CBM name (no PETSCII byte maps to it), so the suffix is never ambiguous.
   *
   * @param type the type from the suffix, or null without one
   */
  record TypedName(byte[] name, FileType type) {

    /** The name in {@code text}, or empty if it can't be one ({@code _} elsewhere, characters PETSCII lacks). */
    static Optional<TypedName> parse(String text, Petscii.Charset charset) {
      FileType type = null;
      if (text.length() > 2 && text.charAt(text.length() - 2) == '_') {
        type = switch (Character.toLowerCase(text.charAt(text.length() - 1))) {
          case 's' -> FileType.SEQ;
          case 'p' -> FileType.PRG;
          case 'u' -> FileType.USR;
          case 'd' -> FileType.DEL;
          default -> null;
        };
        if (type != null) {
          text = text.substring(0, text.length() - 2);
        }
      }
      if (text.indexOf('_') >= 0) {
        return Optional.empty();
      }
      var t = type;
      return Petscii.fromName(text, charset).map(bytes -> new TypedName(bytes, t));
    }
  }

  /** The name for the last element of {@code path}, or an exception that says why there is none. */
  TypedName cbmName(CbmPath path) throws IOException {
    String text = path.getFileName() == null ? "" : path.getFileName().toString();
    if (text.startsWith("__")) {
      throw new FileSystemException(path.toString(), null, "Names starting with __ are reserved");
    }
    var typed = TypedName.parse(text, charset).orElseThrow(() -> new FileSystemException(path.toString(), null,
        text.indexOf('_') >= 0
            ? "'_' can't be part of a CBM name; at the end, _s, _p, _u or _d set the type (SEQ, PRG, USR, DEL)"
            : "not a CBM file name (characters without a PETSCII equivalent)"));
    if (typed.name().length == 0 || typed.name().length > 16) {
      throw new FileSystemException(path.toString(), null, "A CBM file name has 1 to 16 characters");
    }
    return typed;
  }

  /** The directory that holds {@code path} (which needn't exist). */
  DirectoryNode parent(CbmPath path) throws IOException {
    CbmPath parent = path.toAbsolutePath().normalize().getParent();
    if (parent == null || !(node(parent) instanceof DirectoryNode dir)) {
      throw new NotDirectoryException(String.valueOf(parent));
    }
    return dir;
  }

  /**
   * Writes {@code content} as file {@code path}: replaces it, or creates it with {@code type}.
   * A type suffix in the name ({@code notes_s}) wins over {@code type} and also changes the type
   * of a file it replaces.
   */
  synchronized void write(CbmPath path, FileType type, byte[] content) throws IOException {
    ensureOpen();
    var dir = parent(path);
    var existing = lookup(dir.directory(), String.valueOf(path.getFileName()));
    if (existing.isPresent() && existing.get().isGeos()) {
      throw notReplaceable(path);
    }
    var typed = cbmName(path);
    if (existing.isPresent()) {
      var replaced = volume.replace(existing.get(), content);
      if (typed.type() != null && typed.type() != replaced.type()) {
        volume.setType(replaced, typed.type(), replaced.isLocked());
      }
    } else {
      volume.create(dir.directory(), typed.name(), typed.type() != null ? typed.type() : type, content);
    }
    volume.commit();
  }

  /** Subdirectories made without a size: {@value} tracks of 40 blocks (provisional default). */
  static final int DEFAULT_SUBDIRECTORY_TRACKS = 10;

  synchronized void createDirectory(CbmPath path, int tracks) throws IOException {
    ensureOpen();
    var dir = parent(path);
    var typed = cbmName(path);
    if (typed.type() != null) {
      throw new FileSystemException(path.toString(), null, "A directory has no file type suffix");
    }
    volume.createSubdirectory(dir.directory(), typed.name(), tracks);
    volume.commit();
  }

  synchronized void delete(DirectoryNode dir) throws IOException {
    ensureOpen();
    volume.deleteSubdirectory(dir.entry());
    volume.commit();
  }

  synchronized void delete(FileNode file) throws IOException {
    ensureOpen();
    volume.delete(file.entry());
    volume.commit();
  }

  /** A GEOS file isn't overwritten: its info block and GEOS bytes wouldn't fit the new content. */
  static FileSystemException notReplaceable(CbmPath path) {
    return new FileSystemException(path.toString(), null,
        "A GEOS file can be read, renamed or deleted, not overwritten (delete it first)");
  }

  synchronized void rename(FileNode file, byte[] name) throws IOException {
    ensureOpen();
    volume.rename(file.entry(), name);
    volume.commit();
  }

  synchronized void setType(FileNode file, FileType type, boolean locked) throws IOException {
    ensureOpen();
    volume.setType(file.entry(), type, locked);
    volume.commit();
  }

  private void ensureOpen() {
    if (!open) {
      throw new ClosedFileSystemException();
    }
  }

  /**
   * A CBM name for a file named {@code fileName} on another system, for copying it into a
   * directory of this image (as {@code m65.cp} and m65kio do): a {@code .prg}, {@code .seq},
   * {@code .usr} or {@code .del} extension becomes the file type (as a {@code _s}-style suffix;
   * PRG, the default, needs none), the rest is lower case (capitals on a C64 after power-on),
   * {@code _} becomes {@code ←}, characters PETSCII lacks become {@code -}, at most 16
   * characters.
   */
  public DerivedName deriveName(String fileName) {
    String lower = fileName.toLowerCase(java.util.Locale.ROOT);
    String suffix = "";
    for (String type : List.of("prg", "seq", "usr", "del")) {
      if (lower.length() > 4 && lower.endsWith("." + type)) {
        lower = lower.substring(0, lower.length() - 4);
        suffix = type.equals("prg") ? "" : "_" + type.charAt(0);
        break;
      }
    }
    var base = new StringBuilder();
    lower.codePoints().forEach(cp -> {
      String c = cp == '_' ? "←" : Character.toString(cp);
      base.append(Petscii.fromName(c, charset()).isPresent() ? c : "-");
    });
    return new DerivedName(base.isEmpty() ? "file" : base.toString(), suffix);
  }

  /**
   * A derived CBM name (see {@link #deriveName}): the name's characters, and the type suffix
   * ({@code ""} for PRG, else {@code _s}, {@code _u}, {@code _d}), which is not part of the name.
   */
  public record DerivedName(String base, String typeSuffix) {

    /** The name to create: at most 16 characters, plus the type suffix. */
    public String name() {
      return withTail("");
    }

    /** The same with {@code tail} at the end of the 16 characters (e.g. {@code #2} for a collision). */
    public String withTail(String tail) {
      String b = base.codePointCount(0, base.length()) <= 16 - tail.length() ? base
          : base.substring(0, base.offsetByCodePoints(0, 16 - tail.length()));
      return b + tail + typeSuffix;
    }
  }
}
