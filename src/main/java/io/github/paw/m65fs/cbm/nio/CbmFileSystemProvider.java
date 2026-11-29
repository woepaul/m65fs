package io.github.paw.m65fs.cbm.nio;

import io.github.paw.m65fs.cbm.CbmFormat;
import io.github.paw.m65fs.cbm.CbmVolume;
import io.github.paw.m65fs.cbm.Petscii;
import java.io.IOException;
import java.net.URI;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystemAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Commodore disk images as file systems. Everything is done here, for all three formats; the
 * subclasses only name their URI scheme and format ({@link D64FileSystemProvider} "d64",
 * {@link D71FileSystemProvider} "d71", {@link D81FileSystemProvider} "d81").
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
 * {@code "charset"}: {@code "lower"} (default) or {@code "upper"}, the character set for names.
 */
public abstract sealed class CbmFileSystemProvider extends FileSystemProvider
    permits D64FileSystemProvider, D71FileSystemProvider, D81FileSystemProvider {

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
    var volume = CbmVolume.open(channel);
    var provider = providerFor(volume.format());
    return new CbmFileSystem(provider, volume, URI.create("channel:" + System.identityHashCode(channel)),
        FileTime.fromMillis(System.currentTimeMillis()), charset(env), () -> { });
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
      default -> new D81FileSystemProvider();
    };
  }

  /** Opens an image file of this provider's format (not registered for {@link #getFileSystem}). */
  @Override
  public CbmFileSystem newFileSystem(Path image, Map<String, ?> env) throws IOException {
    // FileSystems.newFileSystem(Path) asks every installed provider: claim only our format
    if (image.getFileSystem() != FileSystems.getDefault() || !Files.isRegularFile(image)
        || CbmFormat.probe(Files.size(image)).filter(p -> accepts(p.format())).isEmpty()) {
      throw new UnsupportedOperationException("not a " + formatName() + " image: " + image);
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
    var volume = CbmVolume.open(Files.newByteChannel(image, StandardOpenOption.READ));
    if (!accepts(volume.format())) {
      volume.close();
      throw new IOException("not a " + formatName() + " image: " + image);
    }
    return new CbmFileSystem(this, volume, image.toUri(), Files.getLastModifiedTime(image), charset(env), onClose);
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
      throw new IllegalArgumentException("not a " + getScheme() + ": URI: " + uri);
    }
    String ssp = uri.getSchemeSpecificPart();
    int bang = ssp.indexOf('!');
    return URI.create(bang < 0 ? ssp : ssp.substring(0, bang));
  }

  private static Petscii.Charset charset(Map<String, ?> env) {
    Object c = env == null ? null : env.get("charset");
    return c == null || c.toString().equalsIgnoreCase("lower") ? Petscii.Charset.LOWER
        : switch (c.toString().toLowerCase()) {
          case "upper" -> Petscii.Charset.UPPER;
          default -> throw new IllegalArgumentException("charset must be \"lower\" or \"upper\": " + c);
        };
  }

  // ------------------------------------------------------------------ reading

  @Override
  public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs)
      throws IOException {
    for (var o : options) {
      if (o != StandardOpenOption.READ && o != LinkOption.NOFOLLOW_LINKS) {
        throw new ReadOnlyFileSystemException();
      }
    }
    CbmPath p = CbmPath.cast(path);
    return switch (p.fileSystem().node(p)) {
      case CbmFileSystem.FileNode file -> new ReadOnlyChannel(p.fileSystem().read(file));
      case CbmFileSystem.DirectoryNode dir -> throw new FileSystemException(p.toString(), null,
          "Is a directory");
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
          throw new IllegalStateException("iterator() already called");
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
      throw new UnsupportedOperationException("attributes " + type.getName());
    }
    CbmPath p = CbmPath.cast(path);
    return type.cast(p.fileSystem().attributes(p.fileSystem().node(p)));
  }

  @Override
  public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
    int colon = attributes.indexOf(':');
    String view = colon < 0 ? "basic" : attributes.substring(0, colon);
    if (!view.equals("basic") && !view.equals("cbm")) {
      throw new UnsupportedOperationException("view " + view);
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
        throw new IllegalArgumentException("no attribute " + view + ":" + name);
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
        throw new ReadOnlyFileSystemException();
      }
    });
  }

  @Override
  public void checkAccess(Path path, AccessMode... modes) throws IOException {
    CbmPath p = CbmPath.cast(path);
    p.fileSystem().node(p); // NoSuchFileException
    for (var m : modes) {
      if (m == AccessMode.WRITE) {
        throw new AccessDeniedException(p.toString(), null, "read-only file system");
      }
      if (m == AccessMode.EXECUTE) {
        throw new AccessDeniedException(p.toString(), null, "nothing is executable on a disk image");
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

  // ------------------------------------------------------------------ changes (not yet)

  @Override
  public void createDirectory(Path dir, FileAttribute<?>... attrs) {
    throw new ReadOnlyFileSystemException();
  }

  @Override
  public void delete(Path path) {
    throw new ReadOnlyFileSystemException();
  }

  @Override
  public void copy(Path source, Path target, CopyOption... options) {
    throw new ReadOnlyFileSystemException();
  }

  @Override
  public void move(Path source, Path target, CopyOption... options) {
    throw new ReadOnlyFileSystemException();
  }

  @Override
  public void setAttribute(Path path, String attribute, Object value, LinkOption... options) {
    throw new ReadOnlyFileSystemException();
  }
}
