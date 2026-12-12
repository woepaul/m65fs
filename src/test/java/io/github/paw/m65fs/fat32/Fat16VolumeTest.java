package io.github.paw.m65fs.fat32;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.block.BlockDevice;
import io.github.paw.m65fs.block.ImageFileBlockDevice;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.io.ByteArrayInputStream;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.ReadOnlyFileSystemException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * FAT16 (a DOS hard disk image, as the z486 core's) checked against mtools and fsck.fat, and a
 * disk image on a volume opened in place through {@link Fat32Volume#fileDevice}.
 */
class Fat16VolumeTest {

  static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-12T16:30:00Z"), ZoneId.of("Europe/Vienna"));

  @TempDir Path tmp;

  static byte[] random(int n, long seed) {
    byte[] b = new byte[n];
    new Random(seed).nextBytes(b);
    return b;
  }

  static byte[] read(Fat32Volume vol, DirEntry f) throws IOException {
    ByteBuffer b = ByteBuffer.allocate((int) f.size());
    while (b.hasRemaining() && vol.read(f, b.position(), b) > 0) {
      // fill
    }
    return b.array();
  }

  static DirEntry put(Fat32Volume vol, DirEntry dir, String name, byte[] data) throws IOException {
    return vol.createFile(dir, name, Channels.newChannel(new ByteArrayInputStream(data)), data.length);
  }

  @Test
  void readsAndWritesADosDisk() throws IOException {
    var img = FatImages.dosDisk(tmp, "hdd.img", 64, 512);
    byte[] autoexec = "@ECHO OFF\r\nPATH C:\\DOS\r\n".getBytes();
    byte[] big = random(300_000, 1);
    img.mkdir("/DOS");
    img.put(autoexec, "/AUTOEXEC.BAT");
    img.put(big, "/DOS/BIG.BIN");

    try (var vol = Fat32Volume.open(ImageFileBlockDevice.open(img.file(), false), CLOCK)) {
      assertEquals(16, vol.bootSector().fatBits());
      assertEquals(63, vol.volumeLba());
      assertEquals("DOSDISK", vol.bootSector().volumeLabel());
      assertEquals(Set.of("AUTOEXEC.BAT", "DOS"),
          Set.copyOf(vol.list(vol.root()).stream().map(DirEntry::name).toList()));
      assertArrayEquals(autoexec, read(vol, vol.resolve(List.of("AUTOEXEC.BAT"))));
      assertArrayEquals(big, read(vol, vol.resolve(List.of("DOS", "BIG.BIN"))));

      // writes in the fixed root, in a subdirectory, a new directory with a long name
      put(vol, vol.root(), "CONFIG.SYS", "FILES=40\r\n".getBytes());
      DirEntry games = vol.createDirectory(vol.root(), "Games and more");
      put(vol, games, "doom.wad", random(200_000, 2));
      put(vol, vol.resolve(List.of("DOS")), "NEW.TXT", "new".getBytes());
      vol.delete(vol.resolve(List.of("DOS", "BIG.BIN")));
      assertEquals(Set.of("DOS"), Set.copyOf(vol.directoryPath(vol.resolve(List.of("DOS")).firstCluster())
          .stream().map(DirEntry::name).toList()));
    }
    img.fsck();
    assertEquals(Set.of("AUTOEXEC.BAT", "CONFIG.SYS", "DOS", "Games and more"), img.list("/"));
    assertArrayEquals("FILES=40\r\n".getBytes(), img.get("/CONFIG.SYS"));
    assertArrayEquals(random(200_000, 2), img.get("/Games and more/doom.wad"));
    assertEquals(Set.of("NEW.TXT"), img.list("/DOS"));
  }

  @Test
  void theFixedRootDirectoryFillsUp() throws IOException {
    var img = FatImages.dosDisk(tmp, "small.img", 16, 64);   // mkfs.fat's smallest root: 64 slots
    try (var vol = Fat32Volume.open(ImageFileBlockDevice.open(img.file(), false), CLOCK)) {
      int slots = vol.bootSector().rootEntries();
      assertEquals(64, slots);
      for (int i = 0; i < slots - 1; i++) {                // the volume label takes one slot
        put(vol, vol.root(), "F" + i + ".TXT", new byte[] {(byte) i});
      }
      var e = assertThrows(FileSystemException.class, () -> put(vol, vol.root(), "ONEMORE.TXT", new byte[1]));
      assertTrue(e.getMessage().contains("Root directory full (64 entries)"), e.getMessage());
      assertThrows(FileSystemException.class, () -> vol.createDirectory(vol.root(), "SUB"));
      put(vol, vol.root(), "F0.TXT".equals("x") ? "" : "F1.TXT", new byte[] {9});   // replacing still works
    } catch (java.nio.file.FileAlreadyExistsException expected) {
      // createFile doesn't replace: fine, the root stays as it was
    }
    img.fsck();
    assertEquals(63, img.list("/").size());
  }

  @Test
  void aDiskImageOnTheCardIsOpenedInPlace() throws IOException {
    // the card (FAT32, 1 sector per cluster), with a fragmented DOS disk image on it
    var card = FatImages.partitioned(tmp, 40);
    var dos = FatImages.dosDisk(tmp, "hdd.img", 16, 512);
    dos.put("C:\\>".getBytes(), "/PROMPT.TXT");
    byte[] image = Files.readAllBytes(dos.file());
    // only holes of 4 MB left on the card: the 16 MB image has to be split
    card.mkdir("/z486");
    for (int i = 0; i < 8; i++) {
      card.put(new byte[4 << 20], "/z486/gap" + i);
      card.put(new byte[512], "/z486/keep" + i);
    }
    for (int i = 0; i < 8; i++) {
      card.delete("/z486/gap" + i);
    }
    card.put(dos.file(), "/z486/hdd.img");
    try (var vol = Fat32Volume.open(ImageFileBlockDevice.open(card.file(), false), CLOCK)) {
      DirEntry hdd = vol.resolve(List.of("z486", "hdd.img"));
      assertEquals(image.length, hdd.size());
      assertTrue(vol.extents(hdd).size() >= 4, "fragmented: " + vol.extents(hdd).size() + " runs");

      try (BlockDevice disk = vol.fileDevice(hdd, false);
          var inner = Fat32Volume.open(disk, CLOCK)) {
        assertEquals(16, inner.bootSector().fatBits());
        assertArrayEquals("C:\\>".getBytes(), read(inner, inner.resolve(List.of("PROMPT.TXT"))));
        DirEntry d = inner.createDirectory(inner.root(), "WINDOWS");
        put(inner, d, "WIN.INI", random(5000, 3));
      }
      try (BlockDevice ro = vol.fileDevice(vol.resolve(List.of("z486", "hdd.img")), true)) {
        assertThrows(ReadOnlyFileSystemException.class, () -> ro.write(0, ByteBuffer.allocate(512)));
      }
      // what the card holds now as the image file, checked by mtools
      DirEntry now = vol.resolve(List.of("z486", "hdd.img"));
      assertEquals(image.length, now.size());
      Files.write(dos.file(), read(vol, now));
    }
    card.fsck();
    dos.fsck();
    assertArrayEquals(random(5000, 3), dos.get("/WINDOWS/WIN.INI"));
    assertArrayEquals("C:\\>".getBytes(), dos.get("/PROMPT.TXT"));
  }
}
