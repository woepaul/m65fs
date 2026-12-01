package io.github.paw.m65fs.cbm;

import static io.github.paw.m65fs.cbm.CbmFixtures.name;
import static io.github.paw.m65fs.cbm.CbmFixtures.open;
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
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Reading the c1541 reference images; the expected values are what c1541 lists. */
class CbmVolumeTest {

  @TempDir Path tmp;

  @Test
  void d64() throws IOException {
    try (var v = open("fixture.d64", tmp)) {
      assertEquals(D64Format.STANDARD, v.format());
      assertEquals("fixture d64", Petscii.toName(v.diskName(), Petscii.Charset.LOWER));
      assertArrayEquals("64".getBytes(), v.diskId());
      assertFalse(v.isWriteProtected());

      var files = v.list(v.root());
      assertEquals(List.of("data", "two", "one", "exact", "empty", "locked"), files.stream().map(CbmFixtures::name).toList());
      assertEquals(List.of(FileType.PRG, FileType.SEQ, FileType.PRG, FileType.PRG, FileType.PRG, FileType.PRG),
          files.stream().map(DirEntry::type).toList());
      assertTrue(files.getLast().isLocked());
      assertTrue(files.stream().allMatch(DirEntry::isClosed));

      assertArrayEquals(payload("data", 3000), v.read(files.get(0)));
      assertArrayEquals(payload("two", 600), v.read(files.get(1)));
      assertEquals(1, v.size(files.get(2)));
      assertEquals(254, v.size(files.get(3)));
      assertEquals(1, v.chain(files.get(3)).size());
      assertEquals(0, v.size(files.get(4)));
      assertEquals(634, v.blocksFree());
      assertEquals(664, v.blocksTotal());
      assertEquals(List.of(), v.check());
    }
  }

  @Test
  void d64FilesFollowTheDrivesInterleave() throws IOException {
    try (var v = open("fixture.d64", tmp)) {
      var chain = v.chain(v.list(v.root()).getFirst());
      assertEquals(List.of(ts(17, 0), ts(17, 10), ts(17, 20), ts(17, 8)), chain.subList(0, 4));
    }
  }

  @Test
  void scratchedFilesAreGone() throws IOException {
    try (var v = open("fixture.d64", tmp)) {
      assertTrue(v.entries(v.root()).stream().noneMatch(e -> name(e).equals("gone")));
      assertTrue(v.find(v.root(), "GONE".getBytes()).isEmpty());
      assertTrue(v.find(v.root(), "DATA".getBytes()).isPresent());
    }
  }

  @Test
  void d71UsesTheSecondSide() throws IOException {
    try (var v = open("fixture.d71", tmp)) {
      assertEquals(new D71Format(), v.format());
      var big = v.find(v.root(), "BIG".getBytes()).orElseThrow();
      assertArrayEquals(payload("big", 200_000), v.read(big));
      assertTrue(v.chain(big).stream().anyMatch(ts -> ts.track() > 35));
      assertTrue(v.chain(big).stream().noneMatch(ts -> ts.track() == 18 || ts.track() == 53));
      assertEquals(528, v.blocksFree());
      assertEquals(List.of(), v.check());
    }
  }

  @Test
  void cpmDiskIsNotTakenForADosDisk() throws IOException {
    // a C128 CP/M disk: a DOS header, but CP/M data in 18/1 (here: "link" 194/251, as on CP/M PLUS)
    var image = CbmFixtures.unpack("fixture.d71", tmp);
    try (var ch = Files.newByteChannel(image, StandardOpenOption.WRITE)) {
      ch.position((17 * 21 + 1) * 256L).write(java.nio.ByteBuffer.wrap(new byte[] {(byte) 0xc2, (byte) 0xfb}));
    }
    try (var v = CbmVolume.open(Files.newByteChannel(image))) {
      var e = assertThrows(IOException.class, () -> v.list(v.root()));
      assertEquals("Not a regular CBM DOS disk (CP/M, another format, or damaged): its directory leaves track 18"
          + " and leads to the invalid sector 194/251", e.getMessage());
    }
  }

  @Test
  void d81() throws IOException {
    try (var v = open("fixture.d81", tmp)) {
      assertEquals(new D81Format(), v.format());
      assertEquals("fixture d81", Petscii.toName(v.diskName(), Petscii.Charset.LOWER));
      var data = v.find(v.root(), "DATA".getBytes()).orElseThrow();
      assertEquals(ts(39, 0), data.start());
      assertEquals(ts(39, 11), v.chain(data).getLast());
      assertArrayEquals(payload("two", 600), v.read(v.find(v.root(), "TWO".getBytes()).orElseThrow()));
      assertEquals(3145, v.blocksFree());
      assertEquals(3160, v.blocksTotal());
      assertEquals(List.of(), v.check());
    }
  }

  @Test
  void geosVlirFilesAreLeftOutSequentialOnesAreFiles() throws IOException {
    // GEOS writes its file type into byte $18 of the entry, the structure into $17 (1 = VLIR)
    Path image = CbmFixtures.unpack("fixture.d81", tmp);
    byte[] bytes = Files.readAllBytes(image);
    int twoEntry = (39 * 40 + 3) * 256 + 32; // 40/3, second entry ("two")
    bytes[twoEntry + 0x18] = 0x0e;
    Files.write(image, bytes);
    try (var v = CbmVolume.open(Files.newByteChannel(image))) {
      assertEquals(List.of("data", "two"), v.list(v.root()).stream().map(CbmFixtures::name).toList(),
          "a sequential GEOS file is one chain: a file like any other");
    }
    bytes[twoEntry + 0x17] = 1;
    Files.write(image, bytes);
    try (var v = CbmVolume.open(Files.newByteChannel(image))) {
      assertEquals(List.of("data"), v.list(v.root()).stream().map(CbmFixtures::name).toList(), "VLIR: left out");
      assertEquals(2, v.entries(v.root()).size());
    }
  }

  @Test
  void sequentialGeosFilesKeepTheirInfoBlock() throws IOException {
    Path image = CbmFixtures.unpack("fixture.d81", tmp);
    byte[] bytes = Files.readAllBytes(image);
    int twoEntry = (39 * 40 + 3) * 256 + 32;
    bytes[twoEntry + 0x15] = 50;                 // info block at 50/0, allocated in the BAM (40/2)
    bytes[twoEntry + 0x16] = 0;
    bytes[twoEntry + 0x18] = 0x0e;
    int bam = (39 * 40 + 2) * 256 + 16 + (50 - 41) * 6;
    bytes[bam]--;
    bytes[bam + 1] &= (byte) 0xfe;
    Files.write(image, bytes);
    try (var v = CbmVolume.open(Files.newByteChannel(image, StandardOpenOption.READ, StandardOpenOption.WRITE), true)) {
      var two = v.find(v.root(), "TWO".getBytes()).orElseThrow();
      var renamed = v.rename(two, "THREE".getBytes());
      assertEquals(0x0e, renamed.geosType(), "rename keeps the GEOS bytes");
      assertEquals(ts(50, 0), renamed.info());
      var retyped = v.setType(renamed, FileType.USR, false);
      assertEquals(ts(50, 0), retyped.info(), "so does a type change");
      int free = v.blocksFree();
      int chain = v.chain(retyped).size();
      v.delete(retyped);
      assertEquals(free + chain + 1, v.blocksFree(), "the info block is freed with the file");
    }
  }

  @Test
  void petDrives() throws IOException {
    for (String name : List.of("fixture.d80", "fixture.d82")) {
      try (var v = open(name, tmp)) {
        assertEquals(List.of("data", "two"), v.list(v.root()).stream().map(CbmFixtures::name).toList());
        assertArrayEquals(payload("data", 3000), v.read(v.find(v.root(), "DATA".getBytes()).orElseThrow()));
        assertEquals(new TrackSector(38, 1), v.find(v.root(), "DATA".getBytes()).orElseThrow().start());
        assertEquals(List.of(), v.check());
      }
    }
    try (var v = open("fixture.d80", tmp)) {
      assertEquals(2037, v.blocksFree());
      assertEquals("fixture d80", Petscii.toName(v.diskName(), Petscii.Charset.LOWER));
    }
  }

  @Test
  void formatsByImageSize() {
    assertEquals(new CbmFormat.Probe(D64Format.STANDARD, false), CbmFormat.probe(174_848).orElseThrow());
    assertEquals(new CbmFormat.Probe(D64Format.STANDARD, true), CbmFormat.probe(175_531).orElseThrow());
    assertEquals(40, ((D64Format) CbmFormat.probe(196_608).orElseThrow().format()).tracks());
    assertEquals(42, ((D64Format) CbmFormat.probe(206_114).orElseThrow().format()).tracks());
    assertEquals(new CbmFormat.Probe(new D71Format(), true), CbmFormat.probe(351_062).orElseThrow());
    assertEquals(new CbmFormat.Probe(new D81Format(), false), CbmFormat.probe(819_200).orElseThrow());
    assertEquals(new CbmFormat.Probe(new D81Format(), true), CbmFormat.probe(822_400).orElseThrow());
    assertEquals(new CbmFormat.Probe(new D80Format(), false), CbmFormat.probe(533_248).orElseThrow());
    assertEquals(new CbmFormat.Probe(new D82Format(), false), CbmFormat.probe(1_066_496).orElseThrow());
    assertTrue(CbmFormat.probe(819_201).isEmpty());
  }

  private static TrackSector ts(int t, int s) {
    return new TrackSector(t, s);
  }
}
