package io.github.paw.m65fs.cbm.nio;

import io.github.paw.m65fs.cbm.CbmFormat;
import io.github.paw.m65fs.cbm.CbmVolume;
import io.github.paw.m65fs.cbm.D81Format;
import io.github.paw.m65fs.cbm.FileType;
import io.github.paw.m65fs.cbm.Petscii;
import java.io.IOException;
import java.net.URI;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Commodore disk images as file systems. Everything is done here, for all three formats; the
 * subclasses only name their URI scheme and format ({@link D64FileSystemProvider} "d64",
 * {@link D71FileSystemProvider} "d71", {@link D81FileSystemProvider} "d81", and for the PET drives
 * {@link D80FileSystemProvider} "d80" (8050), {@link D82FileSystemProvider} "d82" (8250)).
 *
 * <pre>{@code
 * try (FileSystem disk = FileSystems.newFileSystem(Path.of("game.d81"))) {
 *   Files.readAllBytes(disk.getPath("/intro"));
 * }
 * }</pre>
 *
 * <p>An image on the MEGA65's card (or anywhere else) opens through a channel:
 * {@link #newFileSystem(SeekableByteChannel, Map)}. URIs: {@code d81:file:///path/game.d81}
 * for a file system, {@code d81:file:///path/game.d81!/intro} for a path in it. Env:
 * {@code "charset"}: {@code "lower"} (default) or {@code "upper"}, the character set for names;
 * {@code "readOnly"}: images opened by path are writable unless {@code true}, images opened
 * through a channel are read-only unless {@code false} (the channel must then be writable);
 * {@code "listHeader": true} lists {@code /__HEADER__} (disk name, ID, DOS type; see
 * {@link CbmFileSystem}).
 * New files are PRG unless created with the attribute {@code cbm:fileType}
 * ({@code Files.setAttribute(path, "cbm:fileType", FileType.SEQ)} changes it later).
 */
public abstract sealed class CbmFileSystemProvider extends FileSystemProvider
    permits D64FileSystemProvider, D71FileSystemProvider, D81FileSystemProvider, D80FileSystemProvider,
    D82FileSystemProvider {

  /** The file systems opened by URI, by image URI (for {@link #getFileSystem(URI)}). */
  private final Map<URI, CbmFileSystem> byUri = new ConcurrentHashMap<>();

  /** Whether this provider's format is {@code format}. */
  abstract boolean accepts(CbmFormat format);

  /** The format's name for messages ("D81"). */
  abstract String formatName();

  // ------------------------------------------------------------------ opening

  /**
   * Opens the image behind {@code channel} (format by its size) with the provider for its format.
   * The file system owns the channel and closes it.
   */
  public static CbmFileSystem newFileSystem(SeekableByteChannel channel, Map<String, ?> env) throws IOException {
    var volume = CbmVolume.open(channel, !readOnly(env, true));
    var provider = providerFor(volume.format());
    return new CbmFileSystem(provider, volume, URI.create("channel:" + System.identityHashCode(channel)),
        FileTime.fromMillis(System.currentTimeMillis()), charset(env), flag(env, "listHeader"), () -> { });
  }

  private static CbmFileSystemProvider providerFor(CbmFormat format) {
    for (var p : FileSystemProvider.installedProviders()) {
      if (p instanceof CbmFileSystemProvider c && c.accepts(format)) {
        return c;
      }
    }
    return switch (format.name()) { // not installed as a service (e.g. on the class path without it)
      case "D64" -> new D64FileSystemProvider();
      case "D71" -> new D71FileSystemProvider();
      case "D80" -> new D80FileSystemProvider();
      case "D82" -> new D82FileSystemProvider();
      default -> new D81FileSystemProvider();
    };
  }

  /** Opens an image file of this provider's format (not registered for {@link #getFileSystem}). */
  @Override
  public CbmFileSystem newFileSystem(Path image, Map<String, ?> env) throws IOException {
    // FileSystems.newFileSystem(Path) asks every installed provider: claim only our format
    if (image.getFileSystem() != FileSystems.getDefault() || !Files.isRegularFile(image)
        || CbmFormat.probe(Files.size(image)).filter(p -> accepts(p.format())).isEmpty()) {
      throw new UnsupportedOperationException("Not a " + formatName() + " image: " + image);
    }
    return open(image, env, () -> { });
  }

  @Override
  public CbmFileSystem newFileSystem(URI uri, Map<String, ?> env) throws IOException {
    URI image = imageUri(uri);
    synchronized (byUri) {
      if (byUri.containsKey(image)) {
        throw new FileSystemAlreadyExistsException(uri.toString());
      }
      var fs = open(Path.of(image), env, () -> byUri.remove(image));
      byUri.put(image, fs);
      return fs;
    }
  }

  private CbmFileSystem open(Path image, Map<String, ?> env, Runnable onClose) throws IOException {
    boolean writable = !readOnly(env, false) && Files.isWritable(image);
    var volume = CbmVolume.open(writable ? Files.newByteChannel(image, StandardOpenOption.READ, StandardOpenOption.WRITE)
        : Files.newByteChannel(image, StandardOpenOption.READ), writable);
    if (!accepts(volume.format())) {
      volume.close();
      throw new IOException("Not a " + formatName() + " image: " + image);
    }
    return new CbmFileSystem(this, volume, image.toUri(), Files.getLastModifiedTime(image), charset(env),
        flag(env, "listHeader"), onClose);
  }

  @Override
  public CbmFileSystem getFileSystem(URI uri) {
    var fs = byUri.get(imageUri(uri));
    if (fs == null) {
      throw new FileSystemNotFoundException(uri.toString());
    }
    return fs;
  }

  @Override
  public Path getPath(URI uri) {
    String ssp = uri.getSchemeSpecificPart();
    int bang = ssp.indexOf('!');
    return getFileSystem(uri).getPath(bang < 0 ? "/" : ssp.substring(bang + 1));
  }

  /** {@code d81:file:///x.d81!/a} -> {@code file:///x.d81}. */
  private URI imageUri(URI uri) {
    if (!getScheme().equalsIgnoreCase(uri.getScheme())) {
      throw new IllegalArgumentException("Not a " + getScheme() + ": URI: " + uri);
    }
    String ssp = uri.getSchemeSpecificPart();
    int bang = ssp.indexOf('!');
    return URI.create(bang < 0 ? ssp : ssp.substring(0, bang));
  }

  private static boolean readOnly(Map<String, ?> env, boolean byDefault) {
    Object r = env == null ? null : env.get("readOnly");
    return r == null ? byDefault : r instanceof Boolean b ? b : Boolean.parseBoolean(r.toString());
  }

  private static boolean flag(Map<String, ?> env, String name) {
    Object v = env == null ? null : env.get(name);
    return v instanceof Boolean b ? b : v != null && Boolean.parseBoolean(v.toString());
  }

  private static Petscii.Charset charset(Map<String, ?> env) {
    Object c = env == null ? null : env.get("charset");
    return c == null || c.toString().equalsIgnoreCase("lower") ? Petscii.Charset.LOWER
        : switch (c.toString().toLowerCase()) {
          case "upper" -> Petscii.Charset.UPPER;
          default -> throw new IllegalArgumentException("Charset must be \"lower\" or \"upper\": " + c);
        };
  }

  // ------------------------------------------------------------------ reading

  @Override
  public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs)
      throws IOException {
    CbmPath p = CbmPath.cast(path);
    CbmFileSystem fs = p.fileSystem();
    boolean write = options.contains(StandardOpenOption.WRITE) || options.contains(StandardOpenOption.APPEND);
    if (!write) {
      return switch (fs.node(p)) {
        case CbmFileSystem.FileNode file -> new ReadOnlyChannel(fs.read(file));
        case CbmFileSystem.PseudoNode n -> new ReadOnlyChannel(fs.content(n));
        case CbmFileSystem.DirectoryNode dir -> throw new FileSystemException(p.toString(), null, "Is a directory");
      };
    }
    if (fs.isReadOnly()) {
      throw new ReadOnlyFileSystemException();
    }
    if (pseudo(p) instanceof CbmFileSystem.PseudoNode n) { // always there (CREATE_NEW too: see delete)
      boolean fresh = options.contains(StandardOpenOption.TRUNCATE_EXISTING) || options.contains(StandardOpenOption.CREATE_NEW);
      byte[] current = fresh ? new byte[0] : fs.content(n);
      return new WriteChannel(current, options.contains(StandardOpenOption.APPEND), b -> fs.write(n, b));
    }
    FileType type = FileType.PRG;
    for (var a : attrs) {
      if (!a.name().equals("cbm:fileType")) {
        throw new UnsupportedOperationException("Initial attribute " + a.name() + " (only cbm:fileType)");
      }
      type = fileType(a.value());
    }
    CbmFileSystem.Node existing;
    try {
      existing = fs.node(p);
    } catch (NoSuchFileException e) {
      existing = null;
    }
    if (existing instanceof CbmFileSystem.FileNode f && f.entry().isGeos()) {
      throw CbmFileSystem.notReplaceable(p);
    }
    fs.cbmName(p); // a valid name, before anything is written
    byte[] initial = new byte[0];
    switch (existing) {
      case null -> {
        if (!options.contains(StandardOpenOption.CREATE) && !options.contains(StandardOpenOption.CREATE_NEW)) {
          throw new NoSuchFileException(p.toString());
        }
        fs.parent(p);
      }
      case CbmFileSystem.DirectoryNode dir -> throw new FileSystemException(p.toString(), null, "Is a directory");
      case CbmFileSystem.PseudoNode n -> throw new AssertionError(); // handled above
      case CbmFileSystem.FileNode file -> {
        if (options.contains(StandardOpenOption.CREATE_NEW)) {
          throw new FileAlreadyExistsException(p.toString());
        }
        if (file.entry().isLocked()) {
          throw new AccessDeniedException(p.toString(), null, "Locked");
        }
        if (!options.contains(StandardOpenOption.TRUNCATE_EXISTING)) {
          initial = fs.read(file);
        }
      }
    }
    FileType newType = type;
    return new WriteChannel(initial, options.contains(StandardOpenOption.APPEND), content -> fs.write(p, newType, content));
  }

  private static FileType fileType(Object value) {
    return switch (value) {
      case FileType t -> t;
      case String s -> FileType.valueOf(s.toUpperCase(Locale.ROOT));
      default -> throw new IllegalArgumentException("cbm:fileType must be a FileType or its name: " + value);
    };
  }

  @Override
  public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter)
      throws IOException {
    CbmPath p = CbmPath.cast(dir);
    if (!(p.fileSystem().node(p) instanceof CbmFileSystem.DirectoryNode node)) {
      throw new NotDirectoryException(p.toString());
    }
    List<Path> paths = new ArrayList<>();
    for (String name : p.fileSystem().list(node)) {
      Path child = p.resolve(name);
      if (filter.accept(child)) {
        paths.add(child);
      }
    }
    return new DirectoryStream<>() {
      private boolean iterated;

      @Override
      public Iterator<Path> iterator() {
        if (iterated) {
          throw new IllegalStateException("Iterator() already called");
        }
        iterated = true;
        return paths.iterator();
      }

      @Override
      public void close() {}
    };
  }

  @Override
  public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options)
      throws IOException {
    if (!type.isAssignableFrom(CbmAttributes.class)) {
      throw new UnsupportedOperationException("Attributes " + type.getName());
    }
    CbmPath p = CbmPath.cast(path);
    return type.cast(p.fileSystem().attributes(p.fileSystem().node(p)));
  }

  @Override
  public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
    int colon = attributes.indexOf(':');
    String view = colon < 0 ? "basic" : attributes.substring(0, colon);
    if (!view.equals("basic") && !view.equals("cbm")) {
      throw new UnsupportedOperationException("View " + view);
    }
    CbmAttributes a = readAttributes(path, CbmAttributes.class);
    var all = new LinkedHashMap<String, Object>();
    all.put("size", a.size());
    all.put("isDirectory", a.isDirectory());
    all.put("isRegularFile", a.isRegularFile());
    all.put("isSymbolicLink", false);
    all.put("isOther", false);
    all.put("lastModifiedTime", a.lastModifiedTime());
    all.put("lastAccessTime", a.lastAccessTime());
    all.put("creationTime", a.creationTime());
    all.put("fileKey", a.fileKey());
    if (view.equals("cbm")) {
      all.put("fileType", a.fileType());
      all.put("locked", a.isLocked());
      all.put("closed", a.isClosed());
      all.put("blocks", a.blocks());
      all.put("start", a.start());
    }
    String wanted = colon < 0 ? attributes : attributes.substring(colon + 1);
    if (wanted.equals("*")) {
      return all;
    }
    var result = new LinkedHashMap<String, Object>();
    for (String name : wanted.split(",")) {
      if (!all.containsKey(name)) {
        throw new IllegalArgumentException("No attribute " + view + ":" + name);
      }
      result.put(name, all.get(name));
    }
    return result;
  }

  @Override
  public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
    if (type != BasicFileAttributeView.class) {
      return null;
    }
    return type.cast(new BasicFileAttributeView() {
      @Override
      public String name() {
        return "basic";
      }

      @Override
      public BasicFileAttributes readAttributes() throws IOException {
        return CbmFileSystemProvider.this.readAttributes(path, CbmAttributes.class);
      }

      @Override
      public void setTimes(FileTime lastModified, FileTime lastAccess, FileTime create) {
        // CBM DOS stores no times (so copying with COPY_ATTRIBUTES works)
      }
    });
  }

  @Override
  public void checkAccess(Path path, AccessMode... modes) throws IOException {
    CbmPath p = CbmPath.cast(path);
    p.fileSystem().node(p); // NoSuchFileException
    for (var m : modes) {
      if (m == AccessMode.WRITE && p.fileSystem().isReadOnly()) {
        throw new AccessDeniedException(p.toString(), null, "Read-only file system");
      }
      if (m == AccessMode.WRITE && p.fileSystem().node(p) instanceof CbmFileSystem.FileNode f && f.entry().isLocked()) {
        throw new AccessDeniedException(p.toString(), null, "Locked");
      }
      if (m == AccessMode.EXECUTE) {
        throw new AccessDeniedException(p.toString(), null, "Nothing is executable on a disk image");
      }
    }
  }

  @Override
  public boolean isSameFile(Path a, Path b) throws IOException {
    return a.equals(b) || a instanceof CbmPath && b instanceof CbmPath && a.getFileSystem() == b.getFileSystem()
        && a.toRealPath().equals(b.toRealPath());
  }

  @Override
  public boolean isHidden(Path path) {
    return false;
  }

  @Override
  public FileStore getFileStore(Path path) throws IOException {
    CbmPath p = CbmPath.cast(path);
    p.fileSystem().node(p);
    return new CbmFileStore(p.fileSystem());
  }

  // ------------------------------------------------------------------ changes

  /**
   * Creates a D81 subdirectory: a partition of whole tracks, by default
   * {@value CbmFileSystem#DEFAULT_SUBDIRECTORY_TRACKS} (40 blocks each), or as many as the
   * attribute {@code cbm:tracks} says (at least 3). D64 and D71 have no subdirectories.
   */
  @Override
  public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
    CbmPath p = CbmPath.cast(dir);
    requireWritable(p);
    if (!(p.fileSystem().volume().format() instanceof D81Format)) {
      throw new FileSystemException(p.toString(), null,
          "A " + p.fileSystem().volume().format().name() + " has no directories (only a D81 has)");
    }
    int tracks = CbmFileSystem.DEFAULT_SUBDIRECTORY_TRACKS;
    for (var a : attrs) {
      if (!a.name().equals("cbm:tracks")) {
        throw new UnsupportedOperationException("Initial attribute " + a.name() + " (only cbm:tracks)");
      }
      tracks = ((Number) a.value()).intValue();
    }
    if (Files.exists(p)) {
      throw new FileAlreadyExistsException(p.toString());
    }
    p.fileSystem().createDirectory(p, tracks);
  }

  @Override
  public void delete(Path path) throws IOException {
    CbmPath p = CbmPath.cast(path);
    requireWritable(p);
    switch (p.fileSystem().node(p)) {
      case CbmFileSystem.FileNode file -> {
        if (file.entry().isLocked()) {
          throw new AccessDeniedException(p.toString(), null, "Locked");
        }
        p.fileSystem().delete(file);
      }
      case CbmFileSystem.PseudoNode n -> { } // a disk always has a header and an order: nothing to delete (so
                                              // copying onto it from another provider, which deletes the target first, works)
      case CbmFileSystem.DirectoryNode dir when dir.entry() == null -> throw new FileSystemException(p.toString(), null,
          "The root directory can't be deleted");
      case CbmFileSystem.DirectoryNode dir -> {
        try (var children = Files.list(p)) {
          if (children.findAny().isPresent()) {
            throw new DirectoryNotEmptyException(p.toString());
          }
        }
        p.fileSystem().delete(dir);
      }
    }
  }

  @Override
  public void copy(Path source, Path target, CopyOption... options) throws IOException {
    CbmPath from = CbmPath.cast(source);
    CbmPath to = CbmPath.cast(target);
    var node = from.fileSystem().node(from);
    if (node instanceof CbmFileSystem.DirectoryNode) {
      throw new FileSystemException(from.toString(), null, "Copying directories is not supported");
    }
    byte[] content = switch (node) {
      case CbmFileSystem.FileNode file -> from.fileSystem().read(file);
      case CbmFileSystem.PseudoNode n -> from.fileSystem().content(n);
      case CbmFileSystem.DirectoryNode d -> throw new AssertionError(); // handled above
    };
    requireWritable(to);
    if (pseudo(to) instanceof CbmFileSystem.PseudoNode n) { // e.g. a header copied over another: the disk's name, ID, DOS type
      if (!Arrays.asList(options).contains(StandardCopyOption.REPLACE_EXISTING)) {
        throw new FileAlreadyExistsException(to.toString());
      }
      to.fileSystem().write(n, content);
      return;
    }
    prepareTarget(to, options);
    to.fileSystem().write(to, node instanceof CbmFileSystem.FileNode file ? file.entry().type() : FileType.SEQ, content);
  }

  /** Renames a file in its directory (moving between D81 subdirectories: later). */
  @Override
  public void move(Path source, Path target, CopyOption... options) throws IOException {
    CbmPath from = CbmPath.cast(source);
    CbmPath to = CbmPath.cast(target);
    requireWritable(from);
    if (pseudo(from) != null || pseudo(to) != null) {
      throw new FileSystemException(from.toString(), to.toString(), "The disk header and the entry order can't be moved or replaced by a move");
    }
    if (from.fileSystem() != to.fileSystem()) {
      copy(from, to, options);
      delete(from);
      return;
    }
    if (!(from.fileSystem().node(from) instanceof CbmFileSystem.FileNode file)) {
      throw new FileSystemException(from.toString(), null, "Moving directories is not supported");
    }
    if (from.toAbsolutePath().normalize().equals(to.toAbsolutePath().normalize())) {
      return;
    }
    if (!from.fileSystem().parent(from).equals(to.fileSystem().parent(to))) {
      // into another directory of the image: a copy there, then the original goes
      copy(from, to, options);
      delete(from);
      return;
    }
    var fs = to.fileSystem();
    prepareTarget(to, options);
    if (file.entry().isGeos()) {
      // a GEOS file keeps an ASCII name (see CbmFileSystem#geosName); a type suffix may follow
      String text = String.valueOf(to.getFileName());
      FileType type = null;
      if (text.matches("(?s).+_[spudSPUD]")) {
        type = switch (Character.toLowerCase(text.charAt(text.length() - 1))) {
          case 's' -> FileType.SEQ;
          case 'p' -> FileType.PRG;
          case 'u' -> FileType.USR;
          default -> FileType.DEL;
        };
        text = text.substring(0, text.length() - 2);
      }
      String t = text;
      byte[] name = fs.geosBytes(text).filter(b -> b.length >= 1 && b.length <= 16).orElseThrow(() ->
          new FileSystemException(to.toString(), null, "Not a GEOS file name (1 to 16 characters): " + t));
      fs.rename(file, name);
      if (type != null && type != file.entry().type()) {
        setAttribute(to.resolveSibling(t), "cbm:fileType", type);
      }
      return;
    }
    var typed = fs.cbmName(to);
    from.fileSystem().rename(file, typed.name());
    if (typed.type() != null && typed.type() != file.entry().type()) {
      setAttribute(to.resolveSibling(Petscii.toName(typed.name(), fs.charset())), "cbm:fileType", typed.type());
    }
  }

  /** The target of a copy or move: free, or replaced if {@code REPLACE_EXISTING}. */
  private void prepareTarget(CbmPath to, CopyOption... options) throws IOException {
    if (Files.exists(to)) {
      if (to.fileSystem().node(to) instanceof CbmFileSystem.FileNode f && f.entry().isGeos()) {
        throw CbmFileSystem.notReplaceable(to);
      }
      if (!Arrays.asList(options).contains(StandardCopyOption.REPLACE_EXISTING)) {
        throw new FileAlreadyExistsException(to.toString());
      }
      delete(to);
    }
  }

  /** {@code cbm:fileType} (a FileType or its name) and {@code cbm:locked}; times are not stored and ignored. */
  @Override
  public void setAttribute(Path path, String attribute, Object value, LinkOption... options) throws IOException {
    CbmPath p = CbmPath.cast(path);
    requireWritable(p);
    if (pseudo(p) != null && attribute.matches("(basic:)?(lastModified|lastAccess|creation)Time")) {
      return; // CBM DOS stores no times
    }
    if (!(p.fileSystem().node(p) instanceof CbmFileSystem.FileNode file)) {
      throw new FileSystemException(p.toString(), null, pseudo(p) != null ? "It has no attributes to change"
          : "Attributes of directories can't be changed");
    }
    switch (attribute) {
      case "cbm:fileType" -> p.fileSystem().setType(file, fileType(value), file.entry().isLocked());
      case "cbm:locked" -> p.fileSystem().setType(file, file.entry().type(), (Boolean) value);
      case "lastModifiedTime", "lastAccessTime", "creationTime", "basic:lastModifiedTime", "basic:lastAccessTime",
          "basic:creationTime" -> { } // CBM DOS stores no times
      default -> throw new UnsupportedOperationException("Attribute " + attribute);
    }
  }

  /** The pseudo-file {@code p} is ({@code __HEADER__}, {@code __ENTRY_SEQUENCE__}), else null. */
  private static CbmFileSystem.PseudoNode pseudo(CbmPath p) throws IOException {
    try {
      return p.fileSystem().node(p) instanceof CbmFileSystem.PseudoNode n ? n : null;
    } catch (NoSuchFileException | NotDirectoryException e) {
      return null;
    }
  }

  private static void requireWritable(CbmPath p) {
    if (p.fileSystem().isReadOnly()) {
      throw new ReadOnlyFileSystemException();
    }
  }
}
