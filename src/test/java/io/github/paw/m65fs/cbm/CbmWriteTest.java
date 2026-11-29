package io.github.paw.m65fs.cbm;

import static io.github.paw.m65fs.cbm.CbmFixtures.payload;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Writing: the same steps as tools/make-cbm-fixtures.sh give the same bytes as c1541. */
class CbmWriteTest {

  @TempDir Path tmp;

  CbmVolume fresh(CbmFormat format, String name, String id) throws IOException {
    Path image = Files.write(tmp.resolve("new." + format.name()), EmptyImage.create(format, name.getBytes(), id.getBytes()));
    return CbmVolume.open(Files.newByteChannel(image, StandardOpenOption.READ, StandardOpenOption.WRITE), true);
  }

  static void assertSameImage(byte[] expected, byte[] actual, String what) {
    assertEquals(expected.length, actual.length, what);
    for (int i = 0; i < expected.length; i++) {
      if (expected[i] != actual[i]) {
        int sector = i / 256;
        throw new AssertionError(what + ": first difference at sector index " + sector + " offset $"
            + Integer.toHexString(i % 256) + "\nexpected " + HexFormat.of().formatHex(expected, sector * 256, sector * 256 + 256)
            + "\n but was " + HexFormat.of().formatHex(actual, sector * 256, sector * 256 + 256));
      }
    }
  }

  @Test
  void d64LikeC1541() throws IOException {
    Path image;
    try (var v = fresh(D64Format.STANDARD, "FIXTURE D64", "64")) {
      var root = v.root();
      v.create(root, "DATA".getBytes(), FileType.PRG, payload("data", 3000));
      v.create(root, "TWO".getBytes(), FileType.SEQ, payload("two", 600));
      v.create(root, "ONE".getBytes(), FileType.PRG, payload("one", 1));
      v.create(root, "EXACT".getBytes(), FileType.PRG, payload("exact", 254));
      v.create(root, "EMPTY".getBytes(), FileType.PRG, new byte[0]);
      v.create(root, "GONE".getBytes(), FileType.PRG, payload("gone", 1000));
      var locked = v.create(root, "LOCKED".getBytes(), FileType.PRG, payload("data", 3000));
      v.delete(v.find(root, "GONE".getBytes()).orElseThrow());
      v.setType(locked, FileType.PRG, true);
      v.commit();
      assertEquals(List.of(), v.check());
    }
    image = tmp.resolve("new.D64");
    assertSameImage(Files.readAllBytes(CbmFixtures.unpack("fixture.d64", tmp)), Files.readAllBytes(image), "D64");
  }

  @Test
  void d71LikeC1541() throws IOException {
    try (var v = fresh(new D71Format(), "FIXTURE D71", "71")) {
      v.create(v.root(), "DATA".getBytes(), FileType.PRG, payload("data", 3000));
      v.create(v.root(), "BIG".getBytes(), FileType.PRG, payload("big", 200_000));
      v.commit();
      assertEquals(List.of(), v.check());
    }
    assertSameImage(Files.readAllBytes(CbmFixtures.unpack("fixture.d71", tmp)), Files.readAllBytes(tmp.resolve("new.D71")),
        "D71");
  }

  @Test
  void d81LikeC1541() throws IOException {
    try (var v = fresh(new D81Format(), "FIXTURE D81", "81")) {
      v.create(v.root(), "DATA".getBytes(), FileType.PRG, payload("data", 3000));
      v.create(v.root(), "TWO".getBytes(), FileType.SEQ, payload("two", 600));
      v.commit();
      assertEquals(List.of(), v.check());
    }
    assertSameImage(Files.readAllBytes(CbmFixtures.unpack("fixture.d81", tmp)), Files.readAllBytes(tmp.resolve("new.D81")),
        "D81");
  }

  @Test
  void petDrivesLikeC1541() throws IOException {
    for (var format : List.of(new D80Format(), new D82Format())) {
      String n = format.name().substring(1); // "80", "82"
      try (var v = fresh(format, "FIXTURE D" + n, n)) {
        v.create(v.root(), "DATA".getBytes(), FileType.PRG, payload("data", 3000));
        v.create(v.root(), "TWO".getBytes(), FileType.SEQ, payload("two", 600));
        v.commit();
        assertEquals(List.of(), v.check());
      }
      assertSameImage(Files.readAllBytes(CbmFixtures.unpack("fixture." + format.name().toLowerCase(), tmp)),
          Files.readAllBytes(tmp.resolve("new." + format.name())), format.name());
    }
  }

  @Test
  void replaceRenameAndReadBack() throws IOException {
    try (var v = fresh(D64Format.STANDARD, "X", "00")) {
      var root = v.root();
      var a = v.create(root, "A".getBytes(), FileType.PRG, payload("a", 5000));
      int freeBefore = v.blocksFree();
      a = v.replace(a, payload("b", 300));
      assertEquals(freeBefore + 20 - 2, v.blocksFree()); // 20 blocks freed, 2 used
      assertArrayEquals(payload("b", 300), v.read(a));
      var b = v.rename(a, "RENAMED".getBytes());
      assertTrue(v.find(root, "A".getBytes()).isEmpty());
      assertArrayEquals(payload("b", 300), v.read(b));
      v.commit();
      assertEquals(List.of(), v.check());
    }
  }

  @Test
  void theDirectoryGrowsOnTheDirectoryTrack() throws IOException {
    try (var v = fresh(D64Format.STANDARD, "X", "00")) {
      for (int i = 0; i < 20; i++) {
        v.create(v.root(), ("F" + i).getBytes(), FileType.PRG, new byte[10]);
      }
      v.commit();
      var sectors = v.list(v.root()).stream().map(DirEntry::location).distinct().toList();
      assertEquals(List.of(new TrackSector(18, 1), new TrackSector(18, 4), new TrackSector(18, 7)), sectors);
      assertEquals(List.of(), v.check());
    }
  }

  @Test
  void fullDiskAndFullDirectory() throws IOException {
    try (var v = fresh(D64Format.STANDARD, "X", "00")) {
      assertThrows(DiskFullException.class, () -> v.create(v.root(), "BIG".getBytes(), FileType.PRG, new byte[665 * 254]));
      assertEquals(664, v.blocksFree()); // nothing changed
      v.create(v.root(), "ALL".getBytes(), FileType.PRG, new byte[664 * 254]);
      assertEquals(0, v.blocksFree());
      for (int i = 0; i < 144 - 1; i++) {
        v.create(v.root(), ("E" + i).getBytes(), FileType.DEL, new byte[0]);
      }
    } catch (DiskFullException expected) {
      // empty files still need a block each: the disk is full long before the directory
    }
    try (var v = fresh(new D81Format(), "X", "00")) {
      for (int i = 0; i < 296; i++) {
        v.create(v.root(), ("F" + i).getBytes(), FileType.PRG, new byte[0]);
      }
      assertThrows(DiskFullException.class, () -> v.create(v.root(), "ONE MORE".getBytes(), FileType.PRG, new byte[0]));
      v.commit();
      assertEquals(296, v.list(v.root()).size());
      assertEquals(List.of(), v.check());
    }
  }

  @Test
  void lockedAndReadOnly() throws IOException {
    try (var v = fresh(D64Format.STANDARD, "X", "00")) {
      var f = v.setType(v.create(v.root(), "L".getBytes(), FileType.PRG, new byte[3]), FileType.PRG, true);
      assertThrows(IOException.class, () -> v.delete(f));
      assertThrows(IOException.class, () -> v.replace(f, new byte[1]));
      assertThrows(IOException.class, () -> v.create(v.root(), "L".getBytes(), FileType.PRG, new byte[1]));
    }
    try (var v = CbmFixtures.open("fixture.d81", tmp)) {
      assertFalse(v.isWritable());
      assertThrows(IOException.class, () -> v.create(v.root(), "X".getBytes(), FileType.PRG, new byte[1]));
    }
  }

  @Test
  void d81Subdirectories() throws IOException {
    try (var v = fresh(new D81Format(), "X", "00")) {
      var tools = v.createSubdirectory(v.root(), "TOOLS".getBytes(), 10);
      assertEquals(FileType.CBM, tools.type());
      assertEquals(new TrackSector(30, 0), tools.start()); // nearest below track 40: tracks 30-39
      assertEquals(400, tools.blocks());
      assertEquals(3160 - 400, v.blocksFree());
      var dir = v.subdirectory(tools);
      assertEquals(List.of(), v.list(dir));

      var f = v.create(dir, "INSIDE".getBytes(), FileType.SEQ, payload("inside", 5000));
      // inside its partition, next to its own directory track (30), as the 1581 does
      assertTrue(v.chain(f).stream().allMatch(ts -> ts.track() == 31), v.chain(f).toString());
      assertArrayEquals(payload("inside", 5000), v.read(f));
      assertEquals(3160 - 400, v.blocksFree()); // the disk's BAM doesn't change: the partition is allocated there
      f = v.replace(f, payload("other", 300));
      assertArrayEquals(payload("other", 300), v.read(f));

      var nested = v.createSubdirectory(dir, "DEEP".getBytes(), 3); // a subdirectory in the subdirectory
      assertEquals(List.of("inside", "deep"), v.list(dir).stream().map(CbmFixtures::name).toList());
      assertTrue(nested.start().track() > 31 && nested.start().track() + 2 <= 39, nested.start().toString());
      assertThrows(DiskFullException.class, () -> v.createSubdirectory(dir, "MORE".getBytes(), 8)); // no room left in it
      assertThrows(IOException.class, () -> v.deleteSubdirectory(tools)); // not empty
      v.deleteSubdirectory(nested);
      v.delete(v.find(dir, "INSIDE".getBytes()).orElseThrow());
      v.commit();
      assertEquals(List.of(), v.check());
      v.deleteSubdirectory(v.find(v.root(), "TOOLS".getBytes()).orElseThrow());
      assertEquals(3160, v.blocksFree());
      v.commit();
      assertEquals(List.of(), v.check());
    }
  }

  @Test
  void subdirectoriesNeverCrossTrack40() throws IOException {
    try (var v = fresh(new D81Format(), "X", "00")) {
      var big = v.createSubdirectory(v.root(), "BIG".getBytes(), 39); // tracks 1-39: all below track 40
      assertEquals(new TrackSector(1, 0), big.start());
      var high = v.createSubdirectory(v.root(), "HIGH".getBytes(), 40); // tracks 41-80
      assertEquals(new TrackSector(41, 0), high.start());
      assertThrows(DiskFullException.class, () -> v.createSubdirectory(v.root(), "NONE".getBytes(), 3));
      v.commit();
      assertEquals(List.of(), v.check());
    }
    try (var v = fresh(D64Format.STANDARD, "X", "00")) {
      assertThrows(IOException.class, () -> v.createSubdirectory(v.root(), "D".getBytes(), 3));
    }
  }
}
