package io.github.paw.m65fs.fat32;

import static io.github.paw.m65fs.fat32.Fat16VolumeTest.CLOCK;
import static io.github.paw.m65fs.fat32.Fat16VolumeTest.put;
import static io.github.paw.m65fs.fat32.Fat16VolumeTest.random;
import static io.github.paw.m65fs.fat32.Fat16VolumeTest.read;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.block.ImageFileBlockDevice;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** FAT12 (PC floppy images: 2 entries in 3 bytes, some across a sector boundary) against mtools and fsck.fat. */
class Fat12VolumeTest {

  @TempDir Path tmp;

  @Test
  void readsAndWritesAFloppy() throws IOException {
    var img = FatImages.floppy(tmp, "disk1.img", 1440);
    // 400 KB from mtools: its chain crosses FAT sector 0 -> 1 (cluster 341, at byte 511.5)
    byte[] big = random(400_000, 3);
    byte[] config = "FILES=30\r\n".getBytes();
    img.mkdir("/DOS");
    img.put(config, "/CONFIG.SYS");
    img.put(big, "/DOS/BIG.BIN");

    try (var vol = Fat32Volume.open(ImageFileBlockDevice.open(img.file(), false), CLOCK)) {
      assertEquals(12, vol.bootSector().fatBits());
      assertEquals(0, vol.volumeLba());
      assertEquals("DOS622", vol.bootSector().volumeLabel());
      assertEquals("DOS622", vol.volumeLabel());
      assertEquals(Set.of("CONFIG.SYS", "DOS"), Set.copyOf(vol.list(vol.root()).stream().map(DirEntry::name).toList()));
      assertArrayEquals(config, read(vol, vol.resolve(List.of("CONFIG.SYS"))));
      assertArrayEquals(big, read(vol, vol.resolve(List.of("DOS", "BIG.BIN"))));

      // writes: a file that also crosses FAT sector boundaries, a new folder, a delete
      DirEntry nc = vol.createDirectory(vol.root(), "Norton Commander");
      put(vol, nc, "nc.exe", random(500_000, 4));
      vol.delete(vol.resolve(List.of("DOS", "BIG.BIN")));
      put(vol, vol.resolve(List.of("DOS")), "SMALL.TXT", "small".getBytes());
    }
    img.fsck();
    assertArrayEquals(random(500_000, 4), img.get("/Norton Commander/nc.exe"));
    assertArrayEquals("small".getBytes(), img.get("/DOS/SMALL.TXT"));
    assertEquals(Set.of("SMALL.TXT"), Set.copyOf(img.list("/DOS")));
  }

  @Test
  void theNameDosShowsIsInTheRootDirectory() throws IOException {
    // DOS keeps the disk's name in the root directory; the boot sector's copy often says NO NAME
    var img = FatImages.floppy(tmp, "named.img", 720);
    try (var ch = FileChannel.open(img.file(), StandardOpenOption.WRITE)) {
      ch.write(ByteBuffer.wrap("NO NAME    ".getBytes()), 0x2B);
    }
    try (var vol = Fat32Volume.open(ImageFileBlockDevice.open(img.file(), true), CLOCK)) {
      assertEquals("NO NAME", vol.bootSector().volumeLabel());
      assertEquals("DOS622", vol.volumeLabel());
    }
    var unnamed = tmp.resolve("unnamed.img");
    FatImages.run("mkfs.fat", "-F", "12", "-C", unnamed.toString(), "720");
    try (var vol = Fat32Volume.open(ImageFileBlockDevice.open(unnamed, true), CLOCK)) {
      assertEquals("", vol.volumeLabel());  // no name at all
    }
  }

  @Test
  void oldDosFloppiesWithoutATypeString() throws IOException {
    // DOS before 4.0 wrote no "FAT12" into the boot sector: found by its BPB
    var img = FatImages.floppy(tmp, "old.img", 720);
    img.put("old".getBytes(), "/OLD.TXT");
    try (var ch = FileChannel.open(img.file(), StandardOpenOption.WRITE)) {
      ch.write(ByteBuffer.wrap("        ".getBytes()), 0x36);
    }
    try (var vol = Fat32Volume.open(ImageFileBlockDevice.open(img.file(), true), CLOCK)) {
      assertEquals(12, vol.bootSector().fatBits());
      assertArrayEquals("old".getBytes(), read(vol, vol.resolve(List.of("OLD.TXT"))));
    }
    assertTrue(Files.size(img.file()) == 720 * 1024);
  }
}
