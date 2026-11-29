package io.github.paw.m65fs.cbm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** New images are byte for byte what c1541 -format "new disk,00" writes. */
class EmptyImageTest {

  @TempDir Path tmp;

  @Test
  void sameAsC1541() throws IOException {
    for (var format : List.of(D64Format.STANDARD, new D71Format(), new D81Format(), new D80Format(), new D82Format())) {
      String name = "empty." + format.name().toLowerCase();
      byte[] expected = Files.readAllBytes(CbmFixtures.unpack(name, tmp));
      byte[] actual = EmptyImage.create(format);
      for (int i = 0; i < expected.length; i++) {
        if (expected[i] != actual[i]) {
          int sector = i / 256;
          throw new AssertionError(name + ": first difference at byte " + i + " (sector index " + sector
              + ", offset $" + Integer.toHexString(i % 256) + "): expected "
              + HexFormat.of().formatHex(expected, sector * 256, sector * 256 + 256) + "\n but was "
              + HexFormat.of().formatHex(actual, sector * 256, sector * 256 + 256));
        }
      }
      assertEquals(expected.length, actual.length, name);
    }
  }

  @Test
  void anEmptyDisk() throws IOException {
    record Expected(CbmFormat format, int free) {}
    for (var e : List.of(new Expected(D64Format.STANDARD, 664), new Expected(new D71Format(), 1328),
        new Expected(new D81Format(), 3160), new Expected(new D80Format(), 2052), new Expected(new D82Format(), 4133))) {
      Path image = Files.write(tmp.resolve("new." + e.format().name()), EmptyImage.create(e.format()));
      try (var v = CbmVolume.open(Files.newByteChannel(image))) {
        assertEquals(List.of(), v.list(v.root()));
        assertEquals(e.free(), v.blocksFree());
        assertEquals(List.of(), v.check());
        assertArrayEquals("NEW DISK".getBytes(), v.diskName());
      }
    }
  }

  @Test
  void nameAndId() throws IOException {
    Path image = Files.write(tmp.resolve("x.d81"), EmptyImage.create(new D81Format(), "GAMES".getBytes(), "G1".getBytes()));
    try (var v = CbmVolume.open(Files.newByteChannel(image))) {
      assertArrayEquals("GAMES".getBytes(), v.diskName());
      assertArrayEquals("G1".getBytes(), v.diskId());
    }
  }

  @Test
  void formatByExtension() {
    assertEquals(D64Format.STANDARD, EmptyImage.formatFor("game.D64").orElseThrow());
    assertEquals(new D71Format(), EmptyImage.formatFor("x.d71").orElseThrow());
    assertEquals(new D81Format(), EmptyImage.formatFor("/a/b/new.d81").orElseThrow());
    assertEquals(new D80Format(), EmptyImage.formatFor("pet.D80").orElseThrow());
    assertEquals(new D82Format(), EmptyImage.formatFor("pet.d82").orElseThrow());
    assertTrue(EmptyImage.formatFor("notes.txt").isEmpty());
    assertTrue(EmptyImage.formatFor("d81").isEmpty());
  }
}
