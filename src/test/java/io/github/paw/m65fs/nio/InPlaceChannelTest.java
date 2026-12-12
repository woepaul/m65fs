package io.github.paw.m65fs.nio;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.cbm.nio.CbmFileSystemProvider;
import io.github.paw.m65fs.fat32.FatImages;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.NonWritableChannelException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link Mega65FileSystem#openInPlace}: a file on the card read and written where it lies. */
class InPlaceChannelTest {

  @TempDir Path tmp;

  @Test
  void readsAndWritesWhereTheFileLiesWithoutGrowing() throws IOException {
    var card = FatImages.bareVolume(tmp, 40).file();
    byte[] data = new byte[174_848];  // a D64: 341.5 sectors, its last block in half a card sector
    new Random(64).nextBytes(data);
    try (var fs = Mega65FileSystem.openImage(card, Map.of())) {
      Path f = fs.getPath("/GAME.D64");
      Files.write(f, data);
      Files.setLastModifiedTime(f, FileTime.fromMillis(0));
      try (var ch = fs.openInPlace(f, false)) {
        assertEquals(data.length, ch.size());
        // the last block (track 35, sector 16), unaligned writes across a sector boundary, a big one
        byte[] last = new byte[256];
        Arrays.fill(last, (byte) 0x35);
        ch.position(data.length - 256).write(ByteBuffer.wrap(last));
        System.arraycopy(last, 0, data, data.length - 256, 256);
        byte[] middle = "across a sector boundary".getBytes();
        ch.position(1000).write(ByteBuffer.wrap(middle));
        System.arraycopy(middle, 0, data, 1000, middle.length);
        byte[] big = new byte[70_000];
        new Random(1).nextBytes(big);
        ch.position(2048).write(ByteBuffer.wrap(big));
        System.arraycopy(big, 0, data, 2048, big.length);
        // read back through the channel, unaligned
        ByteBuffer back = ByteBuffer.allocate(300);
        ch.position(data.length - 300).read(back);
        assertArrayEquals(Arrays.copyOfRange(data, data.length - 300, data.length), back.array());
        assertEquals(-1, ch.read(ByteBuffer.allocate(1)));
        // it can't grow
        assertThrows(IOException.class, () -> ch.position(data.length - 1).write(ByteBuffer.allocate(2)));
      }
      assertEquals(data.length, Files.size(f));
      assertArrayEquals(data, Files.readAllBytes(f));
      assertTrue(Files.getLastModifiedTime(f).toMillis() > 0, "written: the time is set");

      try (var ch = fs.openInPlace(f, true)) {
        assertThrows(NonWritableChannelException.class, () -> ch.write(ByteBuffer.allocate(1)));
      }
    }
  }

  @Test
  void aD81OnTheCardInPlace() throws IOException {
    var card = FatImages.bareVolume(tmp, 40).file();
    try (var fs = Mega65FileSystem.openImage(card, Map.of("formatEmptyImages", true))) {
      Path d81 = fs.getPath("/DISK.D81");
      Files.write(d81, new byte[0]);  // becomes an empty D81
      assertEquals(819_200, Files.size(d81));
      try (var disk = CbmFileSystemProvider.newFileSystem(fs.openInPlace(d81, false), Map.of("readOnly", false))) {
        Files.write(disk.getPath("/hello"), "10 PRINT".getBytes());
      }
      try (var disk = CbmFileSystemProvider.newFileSystem(fs.openInPlace(d81, true), Map.of("readOnly", true))) {
        assertArrayEquals("10 PRINT".getBytes(), Files.readAllBytes(disk.getPath("/hello")));
      }
      assertEquals(819_200, Files.size(d81));
    }
  }
}
