package io.github.paw.m65fs.nio;

import io.github.paw.m65fs.block.BlockDevice;
import io.github.paw.m65fs.block.CachingBlockDevice;
import io.github.paw.m65fs.block.CountingBlockDevice;
import io.github.paw.m65fs.block.ImageFileBlockDevice;
import io.github.paw.m65fs.cbm.EmptyImage;
import io.github.paw.m65fs.fat32.DirEntry;
import io.github.paw.m65fs.fat32.Fat32Volume;
import io.github.paw.m65fs.launch.D81Image;
import io.github.paw.m65fs.launch.MachineMode;
import io.github.paw.m65fs.launch.Mega65Launcher;
import io.github.paw.m65fs.launch.Video;
import io.github.paw.m65fs.hyppo.HyppoBlockDevice;
import io.github.paw.m65fs.hyppo.HyppoSession;
import io.github.paw.m65fs.transport.Mega65Locator;
import io.github.paw.m65fs.transport.Target;
import java.io.IOError;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.lang.System.Logger;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.WatchService;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The FAT32 partition of a MEGA65 SD card (over Ethernet), or of a local SD card image.
 *
 * <p>Besides the standard {@link FileSystem} API it offers {@link #mountD81(Path)} and
 * {@link #peek(int, int)}.
 *
 * <p><b>When changes reach the card.</b> Every operation ({@code Files.write}, {@code copy},
 * {@code move}, {@code delete}, {@code createDirectory}, attribute changes, closing a write
 * channel) is complete on the SD card when it returns: data, both FATs, FSInfo and the directory
 * entry are written and acknowledged by the MEGA65, and nothing is cached for writing on the PC.
 * The only exception is a write channel that is still open, which keeps its content on the PC
 * until it is closed (so the file can be laid out contiguously). {@link #commit()} also writes
 * those, without closing anything or ending the session.
 *
 * <p>Closing the file system closes the write channels still open (writing their content) and
 * ends the session with the MEGA65, which continues the program the trigger froze, unchanged.
 */
public final class Mega65FileSystem extends FileSystem {

  private static final Logger LOG = System.getLogger(Mega65FileSystem.class.getName());
  static final Set<String> VIEWS = Set.of("basic", "dos", "mega65");

  private final Mega65FileSystemProvider provider;
  private final String key;
  private final String authority;
  private final Fat32Volume volume;
  private final HyppoSession session;
  private final ZoneId zone;
  private final int shadowMemoryLimit;
  private final boolean formatEmptyImages;
  private final Mega65FileStore store;
  private final Set<Channels.WriteChannel> writers = ConcurrentHashMap.newKeySet();
  private final CountingBlockDevice traffic;
  private volatile Mega65Path workingDirectory;
  /** Whether the hypervisor keeps the working directory (so that it is shared with BASIC). */
  private volatile boolean hypervisorCwd;
  private volatile boolean cwdLoaded;
  private volatile boolean open = true;

  private Mega65FileSystem(Mega65FileSystemProvider provider, String key, String authority, Fat32Volume volume,
      HyppoSession session, CountingBlockDevice traffic, Env env) {
    this.provider = provider;
    this.traffic = traffic;
    this.key = key;
    this.authority = authority;
    this.volume = volume;
    this.session = session;
    this.zone = env.zone();
    this.shadowMemoryLimit = env.integer("shadowMemoryLimit").orElse(Shadow.DEFAULT_MEMORY_LIMIT);
    this.formatEmptyImages = env.bool("formatEmptyImages", false);
    this.store = new Mega65FileStore(this);
    this.workingDirectory = root();
  }

  /** Opens the file system described by {@code authority} ("auto", "[fe80::…%if]") or {@code env}. */
  static Mega65FileSystem open(Mega65FileSystemProvider provider, String key, String authority, Env env)
      throws IOException {
    Optional<Path> image = env.path("imageFile");
    boolean readOnly = env.bool("readOnly", false);
    if (image.isPresent()) {
      var dev = new CountingBlockDevice(ImageFileBlockDevice.open(image.get(), readOnly));
      return withDevice(provider, key, authority, dev, dev, null, env);
    }
    Target target = resolveTarget(authority, env);
    return attach(provider, key, authority, HyppoSession.connect(target), env);
  }

  /** Wraps an established session (package-private for tests with a simulated MEGA65). */
  static Mega65FileSystem attach(Mega65FileSystemProvider provider, String key, String authority,
      HyppoSession session, Env env) throws IOException {
    var traffic = new CountingBlockDevice(new HyppoBlockDevice(session));
    BlockDevice dev = new CachingBlockDevice(traffic,
        env.integer("readAhead").orElse(CachingBlockDevice.DEFAULT_READ_AHEAD), CachingBlockDevice.DEFAULT_CAPACITY);
    if (env.bool("readOnly", false)) {
      dev = BlockDevice.readOnly(dev);
    }
    return withDevice(provider, key, authority, dev, traffic, session, env);
  }

  private static Mega65FileSystem withDevice(Mega65FileSystemProvider provider, String key, String authority,
      BlockDevice dev, CountingBlockDevice traffic, HyppoSession session, Env env) throws IOException {
    try {
      Fat32Volume volume = Fat32Volume.open(dev, Clock.system(env.zone()));
      var fs = new Mega65FileSystem(provider, key, authority, volume, session, traffic, env);
      return fs;
    } catch (IOException | RuntimeException e) {
      dev.close();
      throw e;
    }
  }

  private static Target resolveTarget(String authority, Env env) throws IOException {
    Optional<String> explicit = env.string("target");
    if (explicit.isPresent()) {
      return Target.parse(explicit.get());
    }
    if (authority == null || authority.isEmpty() || authority.equalsIgnoreCase("auto")) {
      var timeout = env.duration("discoveryTimeout").orElse(Mega65Locator.DEFAULT_TIMEOUT);
      return Mega65Locator.discover(timeout).orElseThrow(() -> new IOException(
          "No MEGA65 found on the local network. Is remote mode on? DIP switch 2 on, then SHIFT+£ or m65.listen."));
    }
    if (authority.startsWith("[") && authority.endsWith("]")) {
      return Target.parse(authority.substring(1, authority.length() - 1));
    }
    throw new IllegalArgumentException("URI host must be 'auto' or '[ipv6%interface]': " + authority);
  }

  /**
   * Opens an SD card image file (MBR with a FAT32 partition, or a bare FAT32 volume). Unlike
   * {@code FileSystems.newFileSystem(path, env)}, which asks every installed provider, this
   * goes to m65fs directly. {@code env}: the options of the README (e.g. {@code readOnly}).
   */
  public static Mega65FileSystem openImage(Path image, Map<String, ?> env) throws IOException {
    return Mega65FileSystemProvider.installed().openImage(image, env);
  }

  /**
   * Opens a disk image file on this file system that holds a FAT32 or FAT16 file system (a PC
   * hard disk image such as the z486 core's {@code hdd.img}: an MBR with a FAT partition, or a
   * bare FAT volume) as a file system of its own, in place: its sectors are read from and
   * written to the card sectors where the image file lies ({@link Fat32Volume#fileDevice}), so
   * an image of gigabytes is never copied. The image file keeps its size and its place; writing
   * only changes its content (and its modification time, when the image is closed). Close the
   * image's file system before this one.
   *
   * @param readOnly no writes into the image
   */
  public Mega65FileSystem openImage(Path image, boolean readOnly) throws IOException {
    ensureOpen();
    Mega65Path p = Mega65Path.cast(image).toAbsolutePath().normalize();
    if (p.getFileSystem() != this) {
      throw new java.nio.file.ProviderMismatchException("Not a path of this file system: " + image);
    }
    DirEntry file = existing(p);
    var dev = new CountingBlockDevice(volume.fileDevice(file, readOnly));
    Map<String, Object> env = new java.util.HashMap<>();
    env.put("readOnly", readOnly);
    env.put("zone", zone);
    env.put("shadowMemoryLimit", shadowMemoryLimit);
    env.put("formatEmptyImages", formatEmptyImages);
    try {
      return withDevice(provider, null, "image", dev, dev, null, new Env(env));
    } catch (java.nio.file.FileSystemException e) {
      throw new java.nio.file.FileSystemException(p.toString(), null, "not a FAT32, FAT16 or FAT12 disk image: "
          + e.getReason());
    }
  }

  /**
   * Opens an existing file on this file system in place, at its fixed size: reads and writes go
   * straight to the card sectors where it lies (a partial sector is read, changed and written
   * back), not through a copy of the whole file as {@code Files.newByteChannel} does. For disk
   * images on the card (D64, D71, D81): a change of a few blocks writes those blocks. The file
   * can't grow or shrink; closing the channel sets its modification time if it was written.
   *
   * @param readOnly no writes
   */
  public java.nio.channels.SeekableByteChannel openInPlace(Path file, boolean readOnly) throws IOException {
    ensureOpen();
    Mega65Path p = Mega65Path.cast(file).toAbsolutePath().normalize();
    if (p.getFileSystem() != this) {
      throw new java.nio.file.ProviderMismatchException("Not a path of this file system: " + file);
    }
    DirEntry entry = existing(p);
    boolean ro = readOnly || isReadOnly();
    return new InPlaceChannel(volume.fileDevice(entry, ro), entry.size(), ro);
  }

  // ------------------------------------------------------------------ FileSystem

  @Override
  public Mega65FileSystemProvider provider() {
    return provider;
  }

  @Override
  public void close() throws IOException {
    if (!open) {
      return;
    }
    IOException failure = null;
    try {
      for (var w : List.copyOf(writers)) {
        try {
          w.close();
        } catch (IOException e) {
          failure = addTo(failure, e);
        }
      }
    } finally {
      open = false;
      try {
        volume.close();
      } catch (IOException e) {
        failure = addTo(failure, e);
      } finally {
        provider.removed(key, this);
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  private static IOException addTo(IOException first, IOException next) {
    if (first == null) {
      return next;
    }
    first.addSuppressed(next);
    return first;
  }

  @Override
  public boolean isOpen() {
    return open;
  }

  @Override
  public boolean isReadOnly() {
    return volume.isReadOnly();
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
    return List.of(store);
  }

  @Override
  public Set<String> supportedFileAttributeViews() {
    return VIEWS;
  }

  @Override
  public Path getPath(String first, String... more) {
    return Mega65Path.parse(this, first, more);
  }

  /** Supports {@code glob:} and {@code regex:}; matching is case-insensitive like FAT. */
  @Override
  public PathMatcher getPathMatcher(String syntaxAndPattern) {
    int colon = syntaxAndPattern.indexOf(':');
    if (colon <= 0) {
      throw new IllegalArgumentException("Expected syntax:pattern");
    }
    String syntax = syntaxAndPattern.substring(0, colon);
    String pattern = syntaxAndPattern.substring(colon + 1);
    String regex = switch (syntax.toLowerCase()) {
      case "glob" -> Globs.toRegex(pattern);
      case "regex" -> pattern;
      default -> throw new UnsupportedOperationException("Syntax " + syntax);
    };
    Pattern p = Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    return path -> p.matcher(path.toString()).matches();
  }

  @Override
  public UserPrincipalLookupService getUserPrincipalLookupService() {
    throw new UnsupportedOperationException("FAT has no owners");
  }

  @Override
  public WatchService newWatchService() {
    throw new UnsupportedOperationException("Watch service not supported");
  }

  // ------------------------------------------------------------------ MEGA65 extras

  /** The MEGA65's core slots (see {@link HyppoSession#coreSlots}). */
  public java.util.List<io.github.paw.m65fs.hyppo.CoreSlot> coreSlots() throws IOException {
    ensureOpen();
    if (session == null) {
      throw new UnsupportedOperationException("Core slots: only on a MEGA65, not an image file");
    }
    return session.coreSlots();
  }

  /**
   * Saves the core in flash slot {@code slot} as {@code file}, copied on the MEGA65 itself from
   * the flash into the file's sectors (the data never crosses the network). Like {@link
   * #write}: a new file appears only when complete, an existing one keeps its content until
   * then.
   *
   * @param multi one multi-block SD write per request (faster) instead of single writes
   * @param progress told the bytes copied so far
   * @return the core's length
   */
  public long saveCore(int slot, Path file, boolean multi, java.util.function.LongConsumer progress)
      throws IOException {
    ensureOpen();
    if (session == null) {
      throw new UnsupportedOperationException("Core slots: only on a MEGA65, not an image file");
    }
    if (isReadOnly()) {
      throw new ReadOnlyFileSystemException();
    }
    var core = session.coreSlots().stream().filter(c -> c.number() == slot).findFirst()
        .orElseThrow(() -> new IOException("There is no slot " + slot));
    if (core.state() != io.github.paw.m65fs.hyppo.CoreSlot.State.CORE) {
      throw new IOException("Slot " + slot + " holds no core");
    }
    long size = core.length();
    Mega65Path p = Mega65Path.cast(file).toAbsolutePath().normalize();
    var existing = entry(p);
    if (existing.isPresent() && existing.get().isDirectory()) {
      throw new FileSystemException(p.toString(), null, "Is a directory");
    }
    if (existing.isPresent() && existing.get().isReadOnly()) {
      throw new AccessDeniedException(p.toString(), null, "Read-only attribute set");
    }
    Fat32Volume.RunWriter writer = (lba, n) -> {
      volume.flush();                                // nothing of ours pending on the card
      session.copyCoreToCard(slot, lba, multi, progress);
    };
    if (existing.isPresent()) {
      volume.writeContent(existing.get(), size, writer);
    } else {
      volume.createFile(Mega65FileSystemProvider.parentDirectory(p), p.names().getLast(), size, writer);
    }
    return size;
  }

  /**
   * Writes a file straight from {@code src} to the card, without collecting it on this computer
   * first (unlike a write channel, which writes on close): the content goes into a new contiguous
   * run as it is read, and the directory entry is switched to it after the last byte. So the
   * transfer proceeds at the pace of reading {@code src} (progress of the source shows the real
   * transfer). Creates the file if it does not exist, replaces the content of an existing one.
   *
   * <p>With a known {@code size}, a free run of that size is searched first (first fit). With an
   * unknown size ({@code size < 0}), the data is streamed into the free run where the last write
   * ended, checked as it goes (no search of the whole FAT, which takes long on a large card); if
   * that run is too short, the content is collected here meanwhile and finally written to a run
   * of the then known size.
   *
   * <p>If {@code src} fails or (with a known size) ends early, the file keeps its previous content
   * and a new file is not created; nothing else changes. A new file named
   * {@code *.d64}, {@code *.d71}, {@code *.d81}, {@code *.d80} or {@code *.d82} that ends up empty becomes an empty disk image
   * with env {@code formatEmptyImages}, as with write channels.
   *
   * @throws io.github.paw.m65fs.fat32.NoContiguousSpaceException if no free run is large enough
   *     (with a known size before anything is read); the file is unchanged
   */
  public void write(Path file, ReadableByteChannel src, long size) throws IOException {
    ensureOpen();
    if (isReadOnly()) {
      throw new ReadOnlyFileSystemException();
    }
    Mega65Path p = Mega65Path.cast(file).toAbsolutePath().normalize();
    var existing = entry(p);
    if (existing.isPresent() && existing.get().isDirectory()) {
      throw new FileSystemException(p.toString(), null, "Is a directory");
    }
    if (existing.isPresent() && existing.get().isReadOnly()) {
      throw new AccessDeniedException(p.toString(), null, "Read-only attribute set");
    }
    // a new file's entry is created after its content is on the card: interrupted, no file
    Content content;
    String name = p.names().getLast();
    if (existing.isPresent()) {
      DirEntry old = existing.get();
      content = new Content(s -> volume.writeContentStreaming(old, s), (s, n) -> volume.writeContent(old, s, n));
    } else {
      DirEntry dir = Mega65FileSystemProvider.parentDirectory(p);
      content = new Content(s -> volume.createFileStreaming(dir, name, s), (s, n) -> volume.createFile(dir, name, s, n));
    }
    DirEntry entry = size >= 0 ? content.sized().write(src, size) : writeUnknownSize(content, src);
    // a new, empty *.d64 ... *.d82 becomes an empty disk image (env formatEmptyImages), as on
    // the close of a write channel
    if (existing.isEmpty() && formatEmptyImages && entry.size() == 0) {
      var format = EmptyImage.formatFor(name);
      if (format.isPresent()) {
        try {
          volume.writeContent(entry, EmptyImage.create(format.get()));
        } catch (IOException | RuntimeException e) {
          try {
            volume.delete(entry);
          } catch (IOException | RuntimeException e2) {
            e.addSuppressed(e2);
          }
          throw e;
        }
      }
    }
  }

  private interface Streaming {
    Optional<DirEntry> write(ReadableByteChannel src) throws IOException;
  }

  private interface Sized {
    DirEntry write(ReadableByteChannel src, long size) throws IOException;
  }

  /** The two ways to write a file's content: of a new file, or of an existing one. */
  private record Content(Streaming streaming, Sized sized) {}

  private DirEntry writeUnknownSize(Content content, ReadableByteChannel src) throws IOException {
    try (var copy = new Shadow(shadowMemoryLimit())) {
      // everything read is also kept here, for the case that the free run is too short
      var tee = new ReadableByteChannel() {
        private long pos;

        @Override
        public int read(ByteBuffer dst) throws IOException {
          int from = dst.position();
          int n = src.read(dst);
          if (n > 0) {
            copy.write(pos, dst.duplicate().position(from).limit(from + n));
            pos += n;
          }
          return n;
        }

        @Override
        public boolean isOpen() {
          return src.isOpen();
        }

        @Override
        public void close() {}
      };
      var streamed = content.streaming().write(tee);
      if (streamed.isPresent()) {
        return streamed.get();
      }
      var buf = ByteBuffer.allocate(64 * 1024);
      while (tee.read(buf.clear()) >= 0) {
        // the rest into the copy
      }
      return content.sized().write(copy.reader(), copy.size());
    }
  }

  /**
   * Makes sure everything written so far is on the SD card, while the session stays open for
   * more work. Write channels that are still open write their current content (contiguously, like
   * on close) and stay usable; later writes to them are committed by the next {@code commit()}
   * or by closing them. Returns once the MEGA65 has acknowledged every sector.
   *
   * <p>All other operations are already committed when they return, so without open write
   * channels this is a cheap barrier.
   *
   * @throws io.github.paw.m65fs.fat32.NoContiguousSpaceException if an open channel's content
   *     does not fit in one contiguous run; the file then keeps its previous content on the card
   *     and the channel stays open
   */
  public void commit() throws IOException {
    ensureOpen();
    IOException failure = null;
    for (var w : List.copyOf(writers)) {
      try {
        w.commit();
      } catch (IOException e) {
        failure = addTo(failure, e);
      }
    }
    volume.flush();
    if (failure != null) {
      throw failure;
    }
  }

  /**
   * Bytes read from the card (or image) so far: what really came over the network, not what
   * the cache answered. With {@link #bytesWritten()} the basis for progress displays.
   */
  public long bytesRead() {
    return traffic.bytesRead();
  }

  /** Bytes written to the card (or image) so far, including FAT and directory sectors. */
  public long bytesWritten() {
    return traffic.bytesWritten();
  }

  // ------------------------------------------------------------------ working directory

  /**
   * The directory relative paths are resolved against. On a MEGA65 with a hypervisor that keeps
   * the working directory it is the hypervisor's (shared with {@code CHDIR "DIR",U12} in BASIC and
   * with later sessions); otherwise, and for image files, it starts at the root and lives only as
   * long as this file system.
   */
  public Path workingDirectory() {
    try {
      loadWorkingDirectory();
    } catch (IOException e) {
      throw new IOError(e);   // as Path.toAbsolutePath
    }
    return workingDirectory;
  }

  /** Whether {@link #setWorkingDirectory} changes the MEGA65's own working directory. */
  public boolean isWorkingDirectoryShared() {
    try {
      return cwdShared();
    } catch (IOException e) {
      throw new IOError(e);
    }
  }

  /**
   * Asks the hypervisor for its working directory the first time it is needed: a DOS call
   * (about 2 ms) that absolute paths, the common case, can do without.
   */
  private void loadWorkingDirectory() throws IOException {
    if (!cwdLoaded) {
      cwdLoaded = true;
      adoptHypervisorWorkingDirectory();
    }
  }

  private boolean cwdShared() throws IOException {
    loadWorkingDirectory();
    return hypervisorCwd;
  }

  /**
   * Changes the working directory (relative paths are resolved against the current one). On a
   * MEGA65 that keeps it, this is like {@code CHDIR} in BASIC and lasts beyond this session.
   *
   * @throws NoSuchFileException if {@code dir} does not exist
   * @throws NotDirectoryException if it is not a directory
   */
  public void setWorkingDirectory(Path dir) throws IOException {
    ensureOpen();
    Mega65Path abs = Mega65Path.cast(dir).toAbsolutePath().normalize();
    List<DirEntry> entries = directoryEntries(abs);
    if (cwdShared()) {
      if (!volume.isReadOnly()) {
        volume.flush(); // the hypervisor reads the directories from the card
      }
      var cwd = session.changeWorkingDirectory(entries.stream().map(DirEntry::name).toList());
      int expected = entries.isEmpty() ? volume.root().firstCluster() : entries.getLast().firstCluster();
      if (cwd.cluster() != expected && !(entries.isEmpty() && cwd.cluster() == 0)) {
        throw new IOException("The hypervisor changed to cluster " + cwd.cluster() + " instead of " + expected);
      }
    }
    workingDirectory = new Mega65Path(this, true, entries.stream().map(DirEntry::name).toList());
  }

  /** The entries from the root down to the directory {@code abs} (absolute and normalized). */
  private List<DirEntry> directoryEntries(Mega65Path abs) throws IOException {
    List<DirEntry> entries = new ArrayList<>();
    DirEntry cur = volume.root();
    for (String n : abs.names()) {
      cur = volume.find(cur, n).orElseThrow(() -> new NoSuchFileException(abs.toString()));
      if (!cur.isDirectory()) {
        throw new NotDirectoryException(abs.toString());
      }
      entries.add(cur);
    }
    return entries;
  }

  /** Starts in the hypervisor's working directory, if it keeps one on the partition we use. */
  private void adoptHypervisorWorkingDirectory() throws IOException {
    if (session == null) {
      return;
    }
    var cwd = session.workingDirectory();
    if (cwd.isEmpty()) {
      LOG.log(Level.DEBUG, "hypervisor does not report a working directory; using the root");
      return;
    }
    if (cwd.get().drive() != 0) {
      LOG.log(Level.DEBUG, "hypervisor works on drive {0}, not on the first partition; using the root",
          cwd.get().drive());
      return;
    }
    hypervisorCwd = true;
    try {
      workingDirectory = new Mega65Path(this, true,
          volume.directoryPath(cwd.get().cluster()).stream().map(DirEntry::name).toList());
    } catch (FileSystemException e) {
      // e.g. the directory was deleted since; don't leave the hypervisor (and BASIC) in it
      LOG.log(Level.DEBUG, "hypervisor working directory (cluster {0}) not found ({1}); changing to the root",
          cwd.get().cluster(), e.getMessage());
      session.changeWorkingDirectory(List.of());
    }
  }

  /**
   * Asks the hypervisor to detach the disk images of both drives (the real drives are attached
   * again), as BASIC 65's {@code MOUNT} without arguments does; pending writes are flushed first.
   *
   * @return true if the hypervisor reports success
   */
  public boolean detach() throws IOException {
    ensureOpen();
    requireSession("detaching");
    volume.flush();
    return session.detach();
  }

  /**
   * Asks the hypervisor to mount a D81 image as drive 0. The image may be in any directory and
   * must be contiguous; pending writes are flushed first.
   *
   * @return true if the hypervisor reports success
   * @throws UnsupportedOperationException for image-file backed file systems
   */
  public boolean mountD81(Path image) throws IOException {
    ensureOpen();
    requireSession("mounting");
    Mega65Path p = Mega65Path.cast(image).toAbsolutePath().normalize();
    var names = new ArrayList<>(directoryEntries(Mega65Path.cast(p.getParent())).stream().map(DirEntry::name).toList());
    names.add(mountableName(p));    // the names as on the card: Hyppo compares long names
    volume.flush();
    // the hypervisor changes into the directories, then attaches the image there by name
    boolean mounted = session.mount(String.join("/", names));
    if (cwdShared()) {
      // mounting changes to the root directory; go back
      setWorkingDirectory(workingDirectory);
    }
    return mounted;
  }

  /**
   * Boots a disk image: ends the session (as {@link #close()} does, so the MEGA65 is reset),
   * then mounts the image, resets into C64 or MEGA65 mode and loads and runs the first program
   * on it. The mode follows the program's load address ($2001 = MEGA65, otherwise C64 as with
   * {@code GO64}). The image may be in any directory (on hypervisors with a working directory) and must be contiguous (see
   * {@link #mountD81}).
   *
   * <pre>{@code
   * Files.copy(Path.of("game.d81"), fs.getPath("/GAME.D81"), REPLACE_EXISTING);
   * fs.closeAndBoot(fs.getPath("/GAME.D81"));
   * }</pre>
   *
   * @return what was started
   * @throws IOException if the image has no program; the file system then stays open
   */
  public Mega65Launcher.Boot closeAndBoot(Path image) throws IOException {
    return closeAndBoot(image, null);
  }

  /**
   * Like {@link #closeAndBoot(Path)} with an explicit mode ({@code null} = by load address).
   */
  public Mega65Launcher.Boot closeAndBoot(Path image, MachineMode mode) throws IOException {
    return closeAndBoot(image, mode, null);
  }

  /**
   * As {@link #closeAndBoot(Path, MachineMode)}, but starts the program {@code program} (its
   * PETSCII name) instead of the first one; null: the first.
   */
  public Mega65Launcher.Boot closeAndBoot(Path image, MachineMode mode, byte[] program) throws IOException {
    ensureOpen();
    requireSession("booting");
    Mega65Path p = Mega65Path.cast(image).toAbsolutePath().normalize();
    String name = mountableName(p);
    if (p.getNameCount() > 1 && !cwdShared()) {
      throw new IOException("This hypervisor boots only images in the root directory: " + p);
    }
    Mega65Launcher.Boot boot;
    try (var ch = provider.newByteChannel(p, Set.of(java.nio.file.StandardOpenOption.READ))) {
      boot = Mega65Launcher.plan(name, D81Image.read(ch), mode, program);
    }
    if (cwdShared()) {
      // the reset attaches the image by name in the working directory the trigger saves: the
      // image's directory, where BASIC then starts too
      setWorkingDirectory(p.getParent());
    }
    Target target = endSessionForLaunch();
    Mega65Launcher.boot(target, boot, Video.UNCHANGED);
    return boot;
  }

  /**
   * Ends the session and resets the MEGA65 into {@code mode} with no disk image attached (a
   * MEGA65-mode reset detaches drive 0; the reset done by a plain {@link #close()} keeps it).
   */
  public void closeAndReset(MachineMode mode) throws IOException {
    ensureOpen();
    requireSession("resetting");
    Target target = endSessionForLaunch();
    Mega65Launcher.reset(target, mode, null, Video.UNCHANGED);
  }

  /**
   * Closes the file system without the quit's reset: the launcher takes over the machine right
   * away, and the hypervisor may ignore its trigger for a while after a reset.
   */
  private Target endSessionForLaunch() throws IOException {
    Target target = session.target();
    close();
    return target;
  }

  /**
   * Ends the session (as {@link #close()} does) and runs a program file straight from memory
   * (see {@link Mega65Launcher#runPrg}): $0801 programs in C64 mode, $2001 programs in MEGA65
   * mode. Nothing is written to the SD card.
   *
   * @return the mode the program runs in ({@code null} for a jump)
   */
  public MachineMode closeAndRun(byte[] prg, Mega65Launcher.Options options) throws IOException {
    if (options.mount() == null) {
      return closeAndRun(prg, options, null);
    }
    return closeAndRun(prg, options.withMount(null), getPath("/" + options.mount()));
  }

  /**
   * {@link #closeAndRun(byte[], Mega65Launcher.Options)} with {@code image} (a D81 on the card, in
   * any directory; relative paths start from the working directory) attached as drive 0 by the
   * reset. As with {@link #closeAndBoot}, the working directory becomes the image's directory: the
   * reset attaches the image by name there. A hypervisor without a working directory attaches
   * only images in the root.
   *
   * @param image the image to attach, or {@code null} for none ({@code options.mount()} is ignored)
   */
  public MachineMode closeAndRun(byte[] prg, Mega65Launcher.Options options, Path image) throws IOException {
    ensureOpen();
    requireSession("running programs");
    if (prg != null) {
      Mega65Launcher.loadAddress(prg); // validate before closing (no program: a plain reset, see runPrg)
    }
    Target target = session.target();
    if (image != null) {
      Mega65Path p = Mega65Path.cast(image).toAbsolutePath().normalize();
      String name = mountableName(p);
      if (p.getNameCount() > 1 && !cwdShared()) {
        throw new IOException("This hypervisor mounts only images in the root directory: " + p);
      }
      if (cwdShared()) {
        setWorkingDirectory(p.getParent());
      }
      options = options.withMount(name);
    }
    endSessionForLaunch();
    return Mega65Launcher.runPrg(target, prg, options);
  }

  /**
   * Runs a program without a reset (see {@link io.github.paw.m65fs.launch.AtReady} and
   * {@link Mega65Launcher#runAtReady}) and ends the session: BASIC must wait at READY in the
   * program's mode. With {@code image} (a D81 on the card) that is attached as drive 0 first and
   * the working directory becomes its directory, as with
   * {@link #closeAndRun(byte[], Mega65Launcher.Options, Path)}. {@code prg} may be null with
   * {@link Mega65Launcher.Options#keys} (only the keys, MEGA65 mode).
   *
   * @throws io.github.paw.m65fs.launch.AtReady.NeedsResetException if BASIC doesn't wait at READY
   *     in that mode; nothing is changed and the file system stays open
   */
  public MachineMode closeAndRunAtReady(byte[] prg, Mega65Launcher.Options options, Path image) throws IOException {
    ensureOpen();
    requireSession("running programs");
    MachineMode mode = prg == null ? MachineMode.MEGA65 : Mega65Launcher.modeOf(prg);
    io.github.paw.m65fs.launch.AtReady.require(mode, session.programRegisters(), memory());
    if (image != null) {
      attachAtReady(image);
    }
    int typed = Mega65Launcher.loadAtReady(session, mode, prg, options);
    var target = session.target();
    close();
    Mega65Launcher.afterAtReady(target, mode, options, typed);
    return mode;
  }

  /**
   * Starts a program from a disk image without a reset and ends the session: attaches the image
   * as drive 0 (its directory becomes the working directory) and RUNs the loader that
   * {@link #closeAndBoot} starts after its reset. BASIC must wait at READY in the program's mode.
   *
   * @throws io.github.paw.m65fs.launch.AtReady.NeedsResetException if BASIC doesn't wait at READY
   *     in that mode; nothing is changed and the file system stays open
   */
  public Mega65Launcher.Boot closeAndBootAtReady(Path image, MachineMode mode, byte[] program) throws IOException {
    ensureOpen();
    requireSession("booting");
    Mega65Path p = Mega65Path.cast(image).toAbsolutePath().normalize();
    String name = mountableName(p);
    if (p.getNameCount() > 1 && !cwdShared()) {
      throw new IOException("This hypervisor boots only images in the root directory: " + p);
    }
    Mega65Launcher.Boot boot;
    try (var ch = provider.newByteChannel(p, Set.of(java.nio.file.StandardOpenOption.READ))) {
      boot = Mega65Launcher.plan(name, D81Image.read(ch), mode, program);
    }
    var m = memory();
    io.github.paw.m65fs.launch.AtReady.require(boot.mode(), session.programRegisters(), m);
    attachAtReady(p);
    io.github.paw.m65fs.launch.AtReady.load(boot.mode(), Mega65Launcher.loader(boot), true, m);
    close();
    return boot;
  }

  /** Attaches {@code image} as drive 0 and makes its directory the working directory. */
  private void attachAtReady(Path image) throws IOException {
    Mega65Path p = Mega65Path.cast(image).toAbsolutePath().normalize();
    if (p.getNameCount() > 1 && !cwdShared()) {
      throw new IOException("This hypervisor mounts only images in the root directory: " + p);
    }
    if (!mountD81(p)) {
      throw new IOException("The hypervisor could not attach " + p);
    }
    if (cwdShared()) {
      setWorkingDirectory(p.getParent());
    }
  }

  private io.github.paw.m65fs.launch.AtReady.Memory memory() {
    return Mega65Launcher.memory(session);   // (the status line touches no address it reads)
  }

  private void requireSession(String what) {
    if (session == null) {
      throw new UnsupportedOperationException(what + " needs a connection to a MEGA65");
    }
  }

  /** Checks that the hypervisor can mount the image and returns the name to ask for. */
  private String mountableName(Path image) throws IOException {
    Mega65Path p = Mega65Path.cast(image).toAbsolutePath().normalize();
    if (p.getNameCount() == 0) {
      throw new IOException("Not an image: " + p);
    }
    for (String n : p.names()) {
      if (n.length() > 63) {
        throw new IOException("Name too long to be mounted (at most 63 characters): " + n);
      }
    }
    DirEntry e = entry(p).orElseThrow(() -> new NoSuchFileException(p.toString()));
    if (!e.isRegularFile()) {
      throw new IOException("Not a regular file: " + p);
    }
    if (!volume.isContiguous(e)) {
      throw new IOException("Image is fragmented and cannot be mounted (rewrite it to defragment): " + p);
    }
    // Hyppo compares the upper-cased request with the upper-cased long name (or the 8.3 name)
    String name = e.name();
    if (name.length() > 63 || !name.chars().allMatch(c -> c >= 0x20 && c < 0x7f)) {
      throw new IOException("Name must be printable ASCII of at most 63 characters to be mounted: " + name);
    }
    return name;
  }

  /**
   * Reads the memory of the program the trigger froze (28-bit address, any length): RAM, colour
   * RAM, or I/O at $FFD3xxx.
   */
  public byte[] peek(int address, int count) throws IOException {
    ensureOpen();
    requireSession("peek");
    session.hideStatus();
    return session.peek(address, count);
  }

  /** Writes into the memory of the program the trigger froze (28-bit address). */
  public void poke(int address, byte[] data) throws IOException {
    ensureOpen();
    requireSession("poke");
    session.hideStatus();
    session.poke(address, data);
  }

  /**
   * Shows {@code text} in the top row of the MEGA65's screen while its program is paused, and
   * {@code right} (e.g. a percentage, asked twice a second; may be null) at its right end. Only
   * if the session takes longer than 0.3 s from the first call, and only on text screens; the row
   * is restored when the file system is closed. {@code text} null ends it. Does nothing for image
   * files.
   */
  public void showStatus(String text, java.util.function.Supplier<String> right) throws IOException {
    ensureOpen();
    if (session != null) {
      session.showStatus(text, right);
    }
  }

  /** The MEGA65 this file system talks to; empty for image files. */
  public Optional<Target> target() {
    return Optional.ofNullable(session).map(HyppoSession::target);
  }

  /** The SD card's FAT32 partition. */
  public Mega65FileStore fileStore() {
    return store;
  }

  @Override
  public String toString() {
    return "mega65://" + authority + "/";
  }

  // ------------------------------------------------------------------ internals

  Fat32Volume volume() {
    return volume;
  }

  ZoneId zone() {
    return zone;
  }

  void opened(Channels.WriteChannel w) {
    writers.add(w);
  }

  void closed(Channels.WriteChannel w) {
    writers.remove(w);
  }

  /**
   * Whether a new file named *.d64, *.d71, *.d81, *.d80 or *.d82 that is closed empty becomes an empty disk
   * image (env {@code formatEmptyImages}; for file managers, whose "new file" is always empty).
   */
  boolean formatsEmptyImages() {
    return formatEmptyImages;
  }

  int shadowMemoryLimit() {
    return shadowMemoryLimit;
  }

  Mega65Path root() {
    return new Mega65Path(this, true, List.of());
  }

  void ensureOpen() {
    if (!open) {
      throw new ClosedFileSystemException();
    }
  }

  /** Looks up an entry; empty if any component is missing or not a directory. */
  Optional<DirEntry> entry(Mega65Path path) throws IOException {
    ensureOpen();
    Mega65Path p = path.toAbsolutePath().normalize();
    DirEntry cur = volume.root();
    for (String n : p.names()) {
      if (!cur.isDirectory()) {
        return Optional.empty();
      }
      Optional<DirEntry> next = volume.find(cur, n);
      if (next.isEmpty()) {
        return Optional.empty();
      }
      cur = next.get();
    }
    return Optional.of(cur);
  }

  DirEntry existing(Mega65Path path) throws IOException {
    return entry(path).orElseThrow(() -> new NoSuchFileException(path.toString()));
  }

  Path realPath(Mega65Path absolute) throws IOException {
    ensureOpen();
    DirEntry cur = volume.root();
    List<String> names = new ArrayList<>();
    for (String n : absolute.names()) {
      if (!cur.isDirectory()) {
        throw new NoSuchFileException(absolute.toString());
      }
      cur = volume.find(cur, n).orElseThrow(() -> new NoSuchFileException(absolute.toString()));
      names.add(cur.name());
    }
    return new Mega65Path(this, true, names);
  }

  URI uriFor(Mega65Path absolute) {
    try {
      return new URI(Mega65FileSystemProvider.SCHEME, authority, absolute.toString(), null, null);
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }
}
