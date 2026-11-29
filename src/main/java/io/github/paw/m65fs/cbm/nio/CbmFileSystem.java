package io.github.paw.m65fs.cbm.nio;

import io.github.paw.m65fs.cbm.CbmVolume;
import io.github.paw.m65fs.cbm.DirEntry;
import io.github.paw.m65fs.cbm.Directory;
import io.github.paw.m65fs.cbm.FileType;
import io.github.paw.m65fs.cbm.Petscii;
import io.github.paw.m65fs.nio.Globs;
import java.io.IOException;
import java.net.URI;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.WatchService;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A D64, D71 or D81 image as a file system: the files of the disk, and on a D81 its
 * subdirectories. Read-only for now. File names are PETSCII shown as Unicode in the lower/upper
 * case set by default (as VICE's {@code c1541}: {@code GAME} on the disk is {@code game} here),
 * or the upper case/graphics set (env {@code "charset": "upper"}).
 */
public final class CbmFileSystem extends FileSystem {

  /** What a path leads to: a directory (the root, or a D81 subdirectory) or a file. */
  sealed interface Node permits DirectoryNode, FileNode {}

  /** A directory; {@code entry} is null for the root. */
  record DirectoryNode(Directory directory, DirEntry entry) implements Node {}

  record FileNode(DirEntry entry) implements Node {}

  private final CbmFileSystemProvider provider;
  private final CbmVolume volume;
  private final URI image;
  private final FileTime time;
  private final Petscii.Charset charset;
  private final Runnable onClose;
  private volatile boolean open = true;

  CbmFileSystem(CbmFileSystemProvider provider, CbmVolume volume, URI image, FileTime time, Petscii.Charset charset,
      Runnable onClose) {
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
      volume.close();
      onClose.run();
    }
  }

  @Override
  public boolean isOpen() {
    return open;
  }

  @Override
  public boolean isReadOnly() {
    return true;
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
      throw new IllegalArgumentException("syntax:pattern expected: " + syntaxAndPattern);
    }
    String pattern = syntaxAndPattern.substring(colon + 1);
    String regex = switch (syntaxAndPattern.substring(0, colon).toLowerCase()) {
      case "glob" -> Globs.toRegex(pattern);
      case "regex" -> pattern;
      default -> throw new UnsupportedOperationException("syntax " + syntaxAndPattern.substring(0, colon));
    };
    var p = Pattern.compile(regex);
    return path -> p.matcher(path.toString()).matches();
  }

  @Override
  public UserPrincipalLookupService getUserPrincipalLookupService() {
    throw new UnsupportedOperationException("no users in a disk image");
  }

  @Override
  public WatchService newWatchService() {
    throw new UnsupportedOperationException("watch service not supported");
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
    for (String name : path.toAbsolutePath().normalize().names()) {
      if (!(node instanceof DirectoryNode dir)) {
        throw new NotDirectoryException(path.toString());
      }
      byte[] petscii = Petscii.fromName(name, charset).orElseThrow(() -> new NoSuchFileException(path.toString()));
      DirEntry e = volume.find(dir.directory(), petscii).orElseThrow(() -> new NoSuchFileException(path.toString()));
      node = e.type() == FileType.CBM ? new DirectoryNode(volume.subdirectory(e), e) : new FileNode(e);
    }
    return node;
  }

  /** The names in directory {@code dir}, in directory order. */
  List<String> list(DirectoryNode dir) throws IOException {
    ensureOpen();
    var names = new ArrayList<String>();
    for (var e : volume.list(dir.directory())) {
      names.add(Petscii.toName(e.name(), charset));
    }
    return names;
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
      case FileNode(var e) -> new CbmAttributes(false, volume.size(e), time, e.type(), e.isLocked(), e.isClosed(),
          e.blocks(), e.start());
    };
  }

  private void ensureOpen() {
    if (!open) {
      throw new ClosedFileSystemException();
    }
  }
}
