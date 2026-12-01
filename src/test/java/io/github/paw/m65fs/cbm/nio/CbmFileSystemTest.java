package io.github.paw.m65fs.cbm.nio;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.cbm.CbmVolume;
import io.github.paw.m65fs.cbm.EmptyImage;
import io.github.paw.m65fs.cbm.FileType;
import io.github.paw.m65fs.cbm.TrackSector;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The disk images through the plain java.nio.file API. */
class CbmFileSystemTest {

  @TempDir Path tmp;

  /** Unpacks a reference image (made by tools/make-cbm-fixtures.sh). */
  Path image(String name) throws IOException {
    Path target = tmp.resolve(name);
    try (InputStream in = new GZIPInputStream(
        getClass().getResourceAsStream("/io/github/paw/m65fs/cbm/" + name + ".gz"))) {
      Files.copy(in, target);
    }
    return target;
  }

  static byte[] payload(String name, int length) {
    byte[] b = new byte[length];
    for (int i = 0; i < length; i++) {
      b[i] = (byte) (i * 7 + name.length() * 13 + i / 256);
    }
    return b;
  }

  static List<String> names(Path dir) throws IOException {
    try (Stream<Path> s = Files.list(dir)) {
      return s.map(p -> p.getFileName().toString()).toList();
    }
  }

  @Test
  void openedByTheGenericCallWithTheRightProvider() throws IOException {
    try (var disk = FileSystems.newFileSystem(image("fixture.d64"))) {
      assertInstanceOf(D64FileSystemProvider.class, disk.provider());
      assertEquals(List.of("data", "two", "one", "exact", "empty", "locked"), names(disk.getPath("/")));
      assertArrayEquals(payload("data", 3000), Files.readAllBytes(disk.getPath("/data")));
      assertArrayEquals(payload("two", 600), Files.readAllBytes(disk.getPath("two"))); // relative = from the root
    }
    try (var disk = FileSystems.newFileSystem(image("fixture.d71"))) {
      assertInstanceOf(D71FileSystemProvider.class, disk.provider());
      assertEquals(200_000, Files.size(disk.getPath("/big")));
    }
    try (var disk = FileSystems.newFileSystem(image("fixture.d81"))) {
      assertInstanceOf(D81FileSystemProvider.class, disk.provider());
      assertEquals(List.of("data", "two"), names(disk.getPath("/")));
    }
  }

  @Test
  void otherFilesAreLeftToOtherProviders() throws IOException {
    Path text = Files.writeString(tmp.resolve("notes.txt"), "not a disk image");
    assertThrows(Exception.class, () -> FileSystems.newFileSystem(text).close());
    Path d64 = image("fixture.d64");
    assertThrows(UnsupportedOperationException.class, () -> new D81FileSystemProvider().newFileSystem(d64, Map.of()));
  }

  @Test
  void attributes() throws IOException {
    try (var disk = FileSystems.newFileSystem(image("fixture.d64"))) {
      Path data = disk.getPath("/data");
      assertTrue(Files.isRegularFile(data));
      assertTrue(Files.isDirectory(disk.getPath("/")));
      assertFalse(Files.exists(disk.getPath("/gone")));
      assertEquals(Files.getLastModifiedTime(tmp.resolve("fixture.d64")), Files.getLastModifiedTime(data));

      var a = Files.readAttributes(data, CbmFileAttributes.class);
      assertEquals(FileType.PRG, a.fileType());
      assertEquals(12, a.blocks());
      assertEquals(new TrackSector(17, 0), a.start());
      assertTrue(a.isClosed());
      assertTrue(Files.readAttributes(disk.getPath("/locked"), CbmFileAttributes.class).isLocked());
      assertEquals(FileType.SEQ, Files.getAttribute(disk.getPath("/two"), "cbm:fileType"));
      assertEquals(Map.of("size", 600L), Files.readAttributes(disk.getPath("/two"), "size"));
    }
  }

  @Test
  void readOnlyWhenAsked() throws IOException {
    try (var disk = FileSystems.newFileSystem(image("fixture.d64"), Map.of("readOnly", true))) {
      Path data = disk.getPath("/data");
      assertTrue(disk.isReadOnly());
      assertThrows(ReadOnlyFileSystemException.class, () -> Files.write(disk.getPath("/new"), new byte[1]));
      assertThrows(ReadOnlyFileSystemException.class, () -> Files.delete(data));
      assertThrows(AccessDeniedException.class, () -> disk.provider().checkAccess(data, java.nio.file.AccessMode.WRITE));
      assertThrows(NoSuchFileException.class, () -> Files.readAllBytes(disk.getPath("/nothing")));
    }
  }

  @Test
  void fileStoreCountsBlocksLikeTheDrive() throws IOException {
    try (var disk = FileSystems.newFileSystem(image("fixture.d81"))) {
      var store = Files.getFileStore(disk.getPath("/"));
      assertEquals("fixture d81", store.name());
      assertEquals("D81", store.type());
      assertEquals(3145L * 254, store.getUnallocatedSpace());
      assertEquals(3160L * 254, store.getTotalSpace());
    }
  }

  @Test
  void byUri() throws IOException {
    Path image = image("fixture.d81");
    URI uri = URI.create("d81:" + image.toUri());
    try (var disk = FileSystems.newFileSystem(uri, Map.of())) {
      assertEquals(disk, FileSystems.getFileSystem(uri));
      Path data = Path.of(URI.create(uri + "!/data"));
      assertArrayEquals(payload("data", 3000), Files.readAllBytes(data));
      assertEquals(URI.create(uri + "!/data"), data.toUri());
    }
  }

  @Test
  void fromAChannel() throws IOException {
    var channel = Files.newByteChannel(image("fixture.d81"), StandardOpenOption.READ);
    try (var disk = CbmFileSystemProvider.newFileSystem(channel, Map.of())) {
      assertInstanceOf(D81FileSystemProvider.class, disk.provider());
      assertArrayEquals(payload("two", 600), Files.readAllBytes(disk.getPath("/two")));
    }
    assertFalse(channel.isOpen());
  }

  @Test
  void upperCaseCharacterSet() throws IOException {
    try (var disk = FileSystems.newFileSystem(image("fixture.d81"), Map.of("charset", "upper"))) {
      assertEquals(List.of("DATA", "TWO"), names(disk.getPath("/")));
      assertTrue(Files.exists(disk.getPath("/DATA")));
      assertFalse(Files.exists(disk.getPath("/data")));
    }
  }

  @Test
  void pathsAreCaseSensitiveAndNormalize() throws IOException {
    try (var disk = FileSystems.newFileSystem(image("fixture.d81"))) {
      assertEquals(disk.getPath("/data"), disk.getPath("/x/../data").normalize());
      assertFalse(disk.getPath("/data").equals(disk.getPath("/DATA")));
      assertEquals(disk.getPath("two"), disk.getPath("/data").relativize(disk.getPath("/two")).getFileName());
      var glob = disk.getPathMatcher("glob:/d*");
      assertTrue(glob.matches(disk.getPath("/data")));
      assertFalse(glob.matches(disk.getPath("/two")));
    }
  }

  @Test
  void writeReadDeleteThroughNio() throws IOException {
    Path image = image("fixture.d81");
    try (var disk = FileSystems.newFileSystem(image)) {
      assertFalse(disk.isReadOnly());
      Path notes = disk.getPath("/notes");
      Files.write(notes, "hello".getBytes());
      assertArrayEquals("hello".getBytes(), Files.readAllBytes(notes));
      assertEquals(FileType.PRG, Files.getAttribute(notes, "cbm:fileType")); // the default
      Files.setAttribute(notes, "cbm:fileType", FileType.SEQ);
      Files.write(notes, " world".getBytes(), StandardOpenOption.APPEND);
      assertArrayEquals("hello world".getBytes(), Files.readAllBytes(notes));

      Files.move(notes, disk.getPath("/readme"));
      assertFalse(Files.exists(notes));
      Files.copy(disk.getPath("/readme"), disk.getPath("/copy"));
      assertEquals(FileType.SEQ, Files.getAttribute(disk.getPath("/copy"), "cbm:fileType"));
      Files.delete(disk.getPath("/copy"));
      assertEquals(List.of("data", "two", "readme"), names(disk.getPath("/")));
    }
    // written into the image file: a new file system (and the volume's check) sees it
    try (var disk = FileSystems.newFileSystem(image, Map.of("readOnly", true));
         var v = io.github.paw.m65fs.cbm.CbmVolume.open(Files.newByteChannel(image))) {
      assertArrayEquals("hello world".getBytes(), Files.readAllBytes(disk.getPath("/readme")));
      assertEquals(List.of(), v.check());
    }
  }

  @Test
  void writeRulesOfTheDisk() throws IOException {
    try (var disk = FileSystems.newFileSystem(image("fixture.d64"))) {
      Path locked = disk.getPath("/locked");
      assertThrows(AccessDeniedException.class, () -> Files.delete(locked));
      assertThrows(AccessDeniedException.class, () -> Files.write(locked, new byte[1]));
      Files.setAttribute(locked, "cbm:locked", false);
      Files.delete(locked);
      assertThrows(java.nio.file.FileAlreadyExistsException.class,
          () -> Files.write(disk.getPath("/data"), new byte[1], StandardOpenOption.CREATE_NEW));
      assertThrows(java.nio.file.FileSystemException.class,
          () -> Files.write(disk.getPath("/a name longer than 16"), new byte[1]));
      assertThrows(java.nio.file.FileSystemException.class, () -> Files.createDirectory(disk.getPath("/dir")));
      var full = assertThrows(io.github.paw.m65fs.cbm.DiskFullException.class,
          () -> Files.write(disk.getPath("/huge"), new byte[700 * 254]));
      assertTrue(full.getMessage().startsWith("Disk full"), full.getMessage());
      assertFalse(Files.exists(disk.getPath("/huge")));
    }
  }

  @Test
  void createWithAType() throws IOException {
    try (var disk = FileSystems.newFileSystem(image("fixture.d81"));
         var ch = Files.newByteChannel(disk.getPath("/text"), java.util.Set.of(StandardOpenOption.CREATE_NEW,
             StandardOpenOption.WRITE), new java.nio.file.attribute.FileAttribute<FileType>() {
           @Override
           public String name() {
             return "cbm:fileType";
           }

           @Override
           public FileType value() {
             return FileType.USR;
           }
         })) {
      ch.write(java.nio.ByteBuffer.wrap(new byte[] {1, 2, 3}));
      ch.close();
      assertEquals(FileType.USR, Files.getAttribute(disk.getPath("/text"), "cbm:fileType"));
    }
  }

  @Test
  void typeSuffix() throws IOException {
    try (var disk = FileSystems.newFileSystem(image("fixture.d81"))) {
      Files.write(disk.getPath("/notes_s"), "text".getBytes());           // creates SEQ "notes"
      assertEquals(List.of("data", "two", "notes"), names(disk.getPath("/")));
      assertEquals(FileType.SEQ, Files.getAttribute(disk.getPath("/notes"), "cbm:fileType"));
      assertArrayEquals("text".getBytes(), Files.readAllBytes(disk.getPath("/notes_s"))); // the same file

      Files.write(disk.getPath("/notes_u"), "more".getBytes());           // replaces it, now USR
      assertEquals(FileType.USR, Files.getAttribute(disk.getPath("/notes"), "cbm:fileType"));
      Files.move(disk.getPath("/notes"), disk.getPath("/renamed_p"));     // rename + type
      assertEquals(FileType.PRG, Files.getAttribute(disk.getPath("/renamed"), "cbm:fileType"));

      Files.write(disk.getPath("/a,b"), new byte[1]);                     // commas are ordinary characters
      assertTrue(Files.exists(disk.getPath("/a,b")));
      for (String bad : List.of("my_notes", "notes__s", "__HEADER__")) {
        assertThrows(java.nio.file.FileSystemException.class, () -> Files.write(disk.getPath("/" + bad), new byte[1]), bad);
      }
      assertFalse(Files.exists(disk.getPath("/my_notes")));
    }
  }

  @Test
  void subdirectoriesThroughNio() throws IOException {
    try (var disk = FileSystems.newFileSystem(image("fixture.d81"))) {
      Path tools = Files.createDirectory(disk.getPath("/tools"));
      assertTrue(Files.isDirectory(tools));
      Files.write(tools.resolve("readme_s"), "inside".getBytes());
      assertEquals(List.of("readme"), names(tools));
      Files.move(disk.getPath("/two"), tools.resolve("two"));                // between directories
      assertEquals(List.of("data", "tools"), names(disk.getPath("/")));
      assertEquals(FileType.SEQ, Files.getAttribute(tools.resolve("two"), "cbm:fileType"));
      assertThrows(java.nio.file.DirectoryNotEmptyException.class, () -> Files.delete(tools));
      try (var files = Files.list(tools)) {
        for (Path f : files.toList()) {
          Files.delete(f);
        }
      }
      Files.delete(tools);
      assertEquals(List.of("data"), names(disk.getPath("/")));
    }
    try (var disk = FileSystems.newFileSystem(image("fixture.d64"))) {
      assertThrows(java.nio.file.FileSystemException.class, () -> Files.createDirectory(disk.getPath("/dir")));
    }
  }

  @Test
  void geosNamesAreAscii() throws IOException {
    Path image = image("fixture.d81");
    byte[] bytes = Files.readAllBytes(image);
    int two = (39 * 40 + 3) * 256 + 32;                   // 40/3, the second entry ("two")
    byte[] name = "photo_mgr/2".getBytes(java.nio.charset.StandardCharsets.US_ASCII);  // as GEOS writes it
    java.util.Arrays.fill(bytes, two + 5, two + 21, (byte) 0xa0);
    System.arraycopy(name, 0, bytes, two + 5, name.length);
    bytes[two + 0x18] = 0x05;                             // GEOS type: desk accessory, sequential
    Files.write(image, bytes);
    try (var disk = FileSystems.newFileSystem(image)) {
      assertEquals(List.of("data", "photo\u2190mgr\u22152"), names(disk.getPath("/")), "ASCII, with ← and ∕");
      Path p = disk.getPath("/photo\u2190mgr\u22152");
      assertArrayEquals(payload("two", 600), Files.readAllBytes(p));
      var e = assertThrows(java.nio.file.FileSystemException.class, () -> Files.write(p, new byte[] {1}));
      assertTrue(e.getMessage().contains("GEOS"), e.getMessage());
      Files.move(p, disk.getPath("/Photo Manager_u"));    // rename: still ASCII, type changed
      assertEquals(List.of("data", "Photo Manager"), names(disk.getPath("/")));
      assertEquals(FileType.USR, Files.readAttributes(disk.getPath("/Photo Manager"),
          io.github.paw.m65fs.cbm.nio.CbmFileAttributes.class).fileType());
      Files.delete(disk.getPath("/Photo Manager"));
      assertEquals(List.of("data"), names(disk.getPath("/")));
    }
  }

  @Test
  void headerPseudoFile() throws IOException {
    for (String ext : List.of("d64", "d71", "d81", "d80", "d82")) {
      Path image = tmp.resolve("disk." + ext);
      Files.write(image, EmptyImage.create(EmptyImage.formatFor(image.toString()).orElseThrow()));
      String dos = switch (ext) {
        case "d81" -> "3d";
        case "d80", "d82" -> "2c";
        default -> "2a";
      };
      try (var disk = FileSystems.newFileSystem(image)) {
        Path header = disk.getPath("/__HEADER__");
        assertEquals("new disk\n00\n" + dos + "\n", Files.readString(header), ext);
        assertEquals(List.of(), names(disk.getPath("/")), "not listed by default");
        assertTrue(Files.isRegularFile(header));
        Files.writeString(header, "my games\nab\n" + dos); // no final newline needed
        assertEquals("my games\nab\n" + dos + "\n", Files.readString(header));
        Files.delete(header); // does nothing: a disk always has a header
        assertTrue(Files.exists(header));
        assertThrows(IOException.class, () -> Files.writeString(header, "two\nlines\n"));
        assertThrows(IOException.class, () -> Files.writeString(header, "x\nabc\n" + dos + "\n"));
        Files.writeString(header, "a name far too long\nab\n" + dos + "\n");  // cut to 16
        assertEquals("a name far too l\nab\n" + dos + "\n", Files.readString(header));
        Files.writeString(header, "spaces  \nab\n" + dos + "\n\n\n");  // name stripped, empty lines ignored
        assertEquals("spaces\nab\n" + dos + "\n", Files.readString(header));
        Files.writeString(header, "my games\nab\n" + dos);
        assertThrows(IOException.class, () -> Files.writeString(disk.getPath("/__other__"), "x"));
        assertThrows(NoSuchFileException.class, () -> Files.size(disk.getPath("/__HEADER__/x")));
      }
      try (var v = CbmVolume.open(Files.newByteChannel(image))) {
        assertArrayEquals("MY GAMES".getBytes(), v.diskName());
        assertArrayEquals("AB".getBytes(), v.diskId());
        assertEquals(List.of(), v.check(), ext);
      }
    }
  }

  @Test
  void entrySequenceReordersTheDirectory() throws IOException {
    Path image = image("fixture.d64");
    var before = new java.util.HashMap<String, byte[]>();
    try (var disk = FileSystems.newFileSystem(image)) {
      Path seq = disk.getPath("/__ENTRY_SEQUENCE__");
      assertEquals("data\ntwo\none\nexact\nempty\nlocked\n", Files.readString(seq));
      assertTrue(names(disk.getPath("/")).stream().noneMatch(n -> n.startsWith("__")), "not listed");
      for (var n : names(disk.getPath("/"))) {
        before.put(n, Files.readAllBytes(disk.getPath("/" + n)));
      }
      Files.writeString(seq, "locked\r\nempty\nexact\none\ntwo\ndata\n\n");
      assertEquals(List.of("locked", "empty", "exact", "one", "two", "data"), names(disk.getPath("/")));
      assertEquals("locked\nempty\nexact\none\ntwo\ndata\n", Files.readString(seq));
      for (var bad : List.of("data\ntwo\none\nexact\nempty\n", "data\ndata\ntwo\none\nexact\nempty\nlocked\n",
          "nope\ndata\ntwo\none\nexact\nempty\nlocked\n")) {
        var e = assertThrows(java.nio.file.FileSystemException.class, () -> Files.writeString(seq, bad));
        assertTrue(e.getMessage().startsWith("/__ENTRY_SEQUENCE__: \""), e.getMessage());
      }
      assertEquals(List.of("locked", "empty", "exact", "one", "two", "data"), names(disk.getPath("/")));  // unchanged
      Files.delete(seq);  // does nothing
      assertTrue(Files.exists(seq));
      for (var n : before.keySet()) {
        assertArrayEquals(before.get(n), Files.readAllBytes(disk.getPath("/" + n)), n);
      }
    }
    try (var v = CbmVolume.open(Files.newByteChannel(image))) {
      assertEquals(List.of(), v.check());
    }
    var bytes = new String(Files.readAllBytes(image), java.nio.charset.StandardCharsets.ISO_8859_1);
    assertTrue(bytes.contains("GONE"), "the scratched entry is kept (for an unscratch)");
  }

  @Test
  void entrySequenceInAD81Subdirectory() throws IOException {
    Path image = tmp.resolve("disk.d81");
    Files.write(image, EmptyImage.create(EmptyImage.formatFor("x.d81").orElseThrow()));
    var names = new java.util.ArrayList<String>();
    try (var disk = FileSystems.newFileSystem(image)) {
      Path sub = Files.createDirectory(disk.getPath("/sub"));
      for (int i = 0; i < 20; i++) {  // three directory sectors
        names.add("f" + i);
        Files.writeString(sub.resolve("f" + i), "file " + i);
      }
      assertEquals(names, names(sub));
      java.util.Collections.reverse(names);
      Files.writeString(sub.resolve("__ENTRY_SEQUENCE__"), String.join("\n", names));
      assertEquals(names, names(sub));
      assertEquals("file 7", Files.readString(sub.resolve("f7")));
      assertEquals("sub\n", Files.readString(disk.getPath("/__ENTRY_SEQUENCE__")));
    }
    try (var v = CbmVolume.open(Files.newByteChannel(image))) {
      assertEquals(List.of(), v.check());
    }
  }

  @Test
  void headerOfAD81IsAlsoInItsBam() throws IOException {
    Path image = tmp.resolve("disk.d81");
    Files.write(image, EmptyImage.create(EmptyImage.formatFor("x.d81").orElseThrow()));
    try (var disk = FileSystems.newFileSystem(image, Map.of("listHeader", true))) {
      assertEquals(List.of("__HEADER__"), names(disk.getPath("/")));
      Files.writeString(disk.getPath("/__HEADER__"), "x\nzz\n3d\n");
    }
    byte[] bytes = Files.readAllBytes(image);
    int track40 = 39 * 40 * 256;
    for (int s = 1; s <= 2; s++) {
      assertEquals('Z', bytes[track40 + s * 256 + 4]);
      assertEquals('Z', bytes[track40 + s * 256 + 5]);
    }
  }

  @Test
  void headerCopiedToAnotherDisk() throws IOException {
    Path a = tmp.resolve("a.d81");
    Path b = tmp.resolve("b.d64");
    Files.write(a, EmptyImage.create(EmptyImage.formatFor("a.d81").orElseThrow(), "SOURCE".getBytes(), "S1".getBytes()));
    Files.write(b, EmptyImage.create(EmptyImage.formatFor("b.d64").orElseThrow()));
    try (var da = FileSystems.newFileSystem(a); var db = FileSystems.newFileSystem(b)) {
      assertThrows(java.nio.file.FileAlreadyExistsException.class,
          () -> Files.copy(da.getPath("/__HEADER__"), db.getPath("/__HEADER__")));
      Files.copy(da.getPath("/__HEADER__"), db.getPath("/__HEADER__"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      assertEquals("source\ns1\n3d\n", Files.readString(db.getPath("/__HEADER__")));
      Files.copy(da.getPath("/__HEADER__"), da.getPath("/header"));  // as a plain file (SEQ: text)
      assertEquals(FileType.SEQ, Files.getAttribute(da.getPath("/header"), "cbm:fileType"));
      assertEquals("source\ns1\n3d\n", Files.readString(da.getPath("/header")));
      assertThrows(IOException.class, () -> Files.move(da.getPath("/__HEADER__"), da.getPath("/x")));
    }
  }
}
