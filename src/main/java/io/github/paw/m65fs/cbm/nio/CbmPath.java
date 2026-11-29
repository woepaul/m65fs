package io.github.paw.m65fs.cbm.nio;

import java.io.IOException;
import java.net.URI;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.ProviderMismatchException;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * A path in a disk image. Separator {@code /}; names compare exactly (CBM DOS names are case
 * sensitive). An image has no working directory: relative paths resolve against the root.
 */
record CbmPath(CbmFileSystem fileSystem, boolean absolute, List<String> names) implements Path {

  CbmPath {
    Objects.requireNonNull(fileSystem);
    names = List.copyOf(names);
  }

  static CbmPath parse(CbmFileSystem fs, String first, String... more) {
    var joined = new StringBuilder(first);
    for (String m : more) {
      if (!m.isEmpty()) {
        if (!joined.isEmpty()) {
          joined.append('/');
        }
        joined.append(m);
      }
    }
    String s = joined.toString();
    int nul = s.indexOf('\0');
    if (nul >= 0) {
      throw new InvalidPathException(s, "NUL character not allowed", nul);
    }
    return new CbmPath(fs, s.startsWith("/"), Arrays.stream(s.split("/")).filter(n -> !n.isEmpty()).toList());
  }

  static CbmPath cast(Path p) {
    if (p instanceof CbmPath c) {
      return c;
    }
    throw new ProviderMismatchException(String.valueOf(p));
  }

  private CbmPath with(boolean abs, List<String> n) {
    return new CbmPath(fileSystem, abs, n);
  }

  @Override
  public CbmFileSystem getFileSystem() {
    return fileSystem;
  }

  @Override
  public boolean isAbsolute() {
    return absolute;
  }

  @Override
  public CbmPath getRoot() {
    return absolute ? with(true, List.of()) : null;
  }

  @Override
  public CbmPath getFileName() {
    return names.isEmpty() ? null : with(false, List.of(names.getLast()));
  }

  @Override
  public CbmPath getParent() {
    if (names.isEmpty()) {
      return null;
    }
    if (names.size() == 1) {
      return absolute ? with(true, List.of()) : null;
    }
    return with(absolute, names.subList(0, names.size() - 1));
  }

  @Override
  public int getNameCount() {
    return names.size();
  }

  @Override
  public CbmPath getName(int index) {
    Objects.checkIndex(index, names.size());
    return with(false, List.of(names.get(index)));
  }

  @Override
  public CbmPath subpath(int beginIndex, int endIndex) {
    if (beginIndex < 0 || endIndex > names.size() || beginIndex >= endIndex) {
      throw new IllegalArgumentException(beginIndex + ".." + endIndex);
    }
    return with(false, names.subList(beginIndex, endIndex));
  }

  @Override
  public boolean startsWith(Path other) {
    return other instanceof CbmPath o && o.fileSystem == fileSystem && o.absolute == absolute
        && o.names.size() <= names.size() && names.subList(0, o.names.size()).equals(o.names);
  }

  @Override
  public boolean endsWith(Path other) {
    if (!(other instanceof CbmPath o) || o.fileSystem != fileSystem) {
      return false;
    }
    if (o.absolute) {
      return equals(o);
    }
    return !o.names.isEmpty() && o.names.size() <= names.size()
        && names.subList(names.size() - o.names.size(), names.size()).equals(o.names);
  }

  @Override
  public CbmPath normalize() {
    var out = new ArrayList<String>();
    for (String n : names) {
      switch (n) {
        case "." -> { }
        case ".." -> {
          if (!out.isEmpty() && !out.getLast().equals("..")) {
            out.removeLast();
          } else if (!absolute) {
            out.add(n);
          }
        }
        default -> out.add(n);
      }
    }
    return with(absolute, out);
  }

  @Override
  public CbmPath resolve(Path other) {
    CbmPath o = cast(other);
    if (o.absolute) {
      return o;
    }
    var n = new ArrayList<>(names);
    n.addAll(o.names);
    return with(absolute, n);
  }

  @Override
  public CbmPath relativize(Path other) {
    CbmPath o = cast(other);
    if (o.absolute != absolute) {
      throw new IllegalArgumentException("cannot relativize between absolute and relative paths");
    }
    CbmPath a = normalize();
    CbmPath b = o.normalize();
    int common = 0;
    while (common < a.names.size() && common < b.names.size() && a.names.get(common).equals(b.names.get(common))) {
      common++;
    }
    var n = new ArrayList<String>();
    for (int i = common; i < a.names.size(); i++) {
      n.add("..");
    }
    n.addAll(b.names.subList(common, b.names.size()));
    return with(false, n);
  }

  @Override
  public URI toUri() {
    return fileSystem.uriFor(toAbsolutePath().normalize());
  }

  @Override
  public CbmPath toAbsolutePath() {
    return absolute ? this : with(true, names);
  }

  @Override
  public CbmPath toRealPath(LinkOption... options) throws IOException {
    CbmPath p = toAbsolutePath().normalize();
    fileSystem.node(p); // throws NoSuchFileException
    return p;
  }

  @Override
  public WatchKey register(WatchService watcher, WatchEvent.Kind<?>[] events, WatchEvent.Modifier... modifiers) {
    throw new UnsupportedOperationException("watch service not supported");
  }

  @Override
  public int compareTo(Path other) {
    return toString().compareTo(cast(other).toString());
  }

  @Override
  public String toString() {
    String joined = String.join("/", names);
    return absolute ? "/" + joined : joined;
  }
}
