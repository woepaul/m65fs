package io.github.paw.m65fs.nio;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.fat32.FatImages;
import io.github.paw.m65fs.fat32.NoContiguousSpaceException;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link Mega65FileSystem#write}: a file streamed to the card, with known or unknown size. */
class StreamingWriteTest {

  @TempDir Path tmp;

  private static ReadableByteChannel source(byte[] data) {
    return Channels.newChannel(new ByteArrayInputStream(data));
  }

  @Test
  void newAndReplacedFiles() throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    var data = new byte[300_000];
    new Random(7).nextBytes(data);
    try (var fs = Mega65FileSystem.openImage(img.file(), Map.of())) {
      Files.createDirectory(fs.getPath("/D"));
      fs.write(fs.getPath("/D/NEW.BIN"), source(data), data.length);
      assertArrayEquals(data, Files.readAllBytes(fs.getPath("/d/new.bin")));
      fs.write(fs.getPath("/D/NEW.BIN"), source("short".getBytes()), 5);
      assertEquals("short", Files.readString(fs.getPath("/D/NEW.BIN")));
      fs.write(fs.getPath("/EMPTY"), source(new byte[0]), 0);
      assertEquals(0, Files.size(fs.getPath("/EMPTY")));
    }
    assertEquals("short", new String(img.get("/D/NEW.BIN")));  // mtools agrees
  }

  @Test
  void failedSourceLeavesTheCardAsItWas() throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var fs = Mega65FileSystem.openImage(img.file(), Map.of())) {
      Files.writeString(fs.getPath("/KEEP"), "old");
      long free = fs.fileStore().getUsableSpace();
      // ends early
      assertThrows(EOFException.class, () -> fs.write(fs.getPath("/KEEP"), source(new byte[1000]), 200_000));
      assertEquals("old", Files.readString(fs.getPath("/KEEP")));
      assertThrows(EOFException.class, () -> fs.write(fs.getPath("/NEW"), source(new byte[1000]), 200_000));
      assertFalse(Files.exists(fs.getPath("/NEW")));
      // fails while reading
      ReadableByteChannel failing = new ReadableByteChannel() {
        long n;

        @Override
        public int read(ByteBuffer dst) throws IOException {
          if (n > 50_000) {
            throw new IOException("cancelled");
          }
          int k = Math.min(dst.remaining(), 4096);
          dst.position(dst.position() + k);
          n += k;
          return k;
        }

        @Override
        public boolean isOpen() {
          return true;
        }

        @Override
        public void close() {}
      };
      assertThrows(IOException.class, () -> fs.write(fs.getPath("/KEEP"), failing, 200_000));
      assertEquals("old", Files.readString(fs.getPath("/KEEP")));
      assertEquals(free, fs.fileStore().getUsableSpace());  // no clusters lost
    }
  }

  @Test
  void noSpaceFailsBeforeReading() throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var fs = Mega65FileSystem.openImage(img.file(), Map.of())) {
      var read = new AtomicLong();
      ReadableByteChannel counting = new ReadableByteChannel() {
        @Override
        public int read(ByteBuffer dst) {
          read.incrementAndGet();
          return -1;
        }

        @Override
        public boolean isOpen() {
          return true;
        }

        @Override
        public void close() {}
      };
      assertThrows(NoContiguousSpaceException.class,
          () -> fs.write(fs.getPath("/HUGE"), counting, 1L << 31));
      assertEquals(0, read.get());
      assertFalse(Files.exists(fs.getPath("/HUGE")));
    }
  }

  @Test
  void unknownSize() throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    var data = new byte[300_000];
    new Random(8).nextBytes(data);
    try (var fs = Mega65FileSystem.openImage(img.file(), Map.of())) {
      fs.write(fs.getPath("/U.BIN"), source(data), -1);
      assertArrayEquals(data, Files.readAllBytes(fs.getPath("/U.BIN")));
      fs.write(fs.getPath("/U.BIN"), source("abc".getBytes()), -1);
      assertEquals("abc", Files.readString(fs.getPath("/U.BIN")));
      fs.write(fs.getPath("/E"), source(new byte[0]), -1);
      assertEquals(0, Files.size(fs.getPath("/E")));
      long free = fs.fileStore().getUsableSpace();
      ReadableByteChannel failing = new ReadableByteChannel() {
        long n;

        @Override
        public int read(ByteBuffer dst) throws IOException {
          if (n > 100_000) {
            throw new IOException("cancelled");
          }
          int k = Math.min(dst.remaining(), 4096);
          dst.position(dst.position() + k);
          n += k;
          return k;
        }

        @Override
        public boolean isOpen() {
          return true;
        }

        @Override
        public void close() {}
      };
      assertThrows(IOException.class, () -> fs.write(fs.getPath("/U.BIN"), failing, -1));
      assertEquals("abc", Files.readString(fs.getPath("/U.BIN")));
      assertThrows(IOException.class, () -> fs.write(fs.getPath("/NEW"), failing, -1));
      assertFalse(Files.exists(fs.getPath("/NEW")));
      assertEquals(free, fs.fileStore().getUsableSpace());
    }
    assertEquals("abc", new String(img.get("/U.BIN")));
  }

  /** The free run where the last write ended is too short: finished in a larger run elsewhere. */
  @Test
  void unknownSizeFallsBackWhenTheRunIsTooShort() throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    var data = new byte[1_000_000];
    new Random(9).nextBytes(data);
    try (var fs = Mega65FileSystem.openImage(img.file(), Map.of())) {
      // [X 64 KB][Y][G 2 MB][H up to the end]; then X and G deleted: the hint wraps to X's gap
      fs.write(fs.getPath("/X"), source(new byte[65_536]), 65_536);
      fs.write(fs.getPath("/Y"), source(new byte[1000]), 1000);
      fs.write(fs.getPath("/G"), source(new byte[2_000_000]), 2_000_000);
      long rest = fs.fileStore().getUsableSpace();
      fs.write(fs.getPath("/H"), source(new byte[(int) rest]), rest);
      assertEquals(0, fs.fileStore().getUsableSpace());
      Files.delete(fs.getPath("/X"));
      Files.delete(fs.getPath("/G"));
      fs.write(fs.getPath("/F.BIN"), source(data), -1);
      assertArrayEquals(data, Files.readAllBytes(fs.getPath("/F.BIN")));
      assertTrue(fs.fileStore().getUsableSpace() >= 65_536);  // X's gap still free
    }
    assertArrayEquals(data, img.get("/F.BIN"));  // mtools agrees
  }

  @Test
  void emptyNewImagesAreFormattedWithFormatEmptyImages() throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var fs = Mega65FileSystem.openImage(img.file(), Map.of("formatEmptyImages", true))) {
      fs.write(fs.getPath("/NEW.D81"), source(new byte[0]), -1);
      assertEquals(819_200, Files.size(fs.getPath("/NEW.D81")));
      fs.write(fs.getPath("/new.d64"), source(new byte[0]), 0);
      assertEquals(174_848, Files.size(fs.getPath("/new.d64")));
      fs.write(fs.getPath("/EMPTY.TXT"), source(new byte[0]), -1);
      assertEquals(0, Files.size(fs.getPath("/EMPTY.TXT")));
      fs.write(fs.getPath("/NEW.D81"), source(new byte[0]), -1);  // an existing image emptied: stays empty
      assertEquals(0, Files.size(fs.getPath("/NEW.D81")));
    }
    try (var fs = Mega65FileSystem.openImage(img.file(), Map.of())) {  // off by default
      fs.write(fs.getPath("/OFF.D81"), source(new byte[0]), -1);
      assertEquals(0, Files.size(fs.getPath("/OFF.D81")));
    }
  }

  /** The device dies after every possible number of writes: the new file is complete or absent. */
  @Test
  void interruptedNewFileIsCompleteOrAbsent() throws IOException {
    byte[] data = new byte[300_000];
    new java.util.Random(5).nextBytes(data);
    var img = FatImages.partitioned(tmp, 64);
    byte[] clean = Files.readAllBytes(img.file());
    boolean absent = false;
    boolean complete = false;
    for (int cut = 0; !complete && cut < 100; cut++) {
      Files.write(img.file(), clean);
      int[] left = {cut};
      var file = io.github.paw.m65fs.block.ImageFileBlockDevice.open(img.file(), false);
      var dying = new io.github.paw.m65fs.block.BlockDevice() {
        @Override public long sectorCount() throws IOException { return file.sectorCount(); }
        @Override public void read(long lba, ByteBuffer buf) throws IOException { file.read(lba, buf); }
        @Override public void write(long lba, ByteBuffer buf) throws IOException {
          if (left[0]-- <= 0) {
            throw new IOException("gone");
          }
          file.write(lba, buf);
        }
        @Override public void flush() throws IOException { file.flush(); }
        @Override public boolean isReadOnly() { return false; }
        @Override public void close() throws IOException { file.close(); }
      };
      try (var vol = io.github.paw.m65fs.fat32.Fat32Volume.open(dying)) {
        vol.createFile(vol.root(), "A new file.bin", source(data), data.length);
      } catch (IOException e) {
        assertEquals("gone", e.getMessage());
      }
      try (var fs = Mega65FileSystem.openImage(img.file(), Map.of())) {
        var p = fs.getPath("/A new file.bin");
        if (Files.exists(p)) {
          org.junit.jupiter.api.Assertions.assertArrayEquals(data, Files.readAllBytes(p), "after " + cut + " writes");
          complete = true;
        } else {
          absent = true;
        }
      }
    }
    org.junit.jupiter.api.Assertions.assertTrue(absent && complete);
  }

  /** A write channel (what m65.cp uses) creates its file on close, not on open. */
  @Test
  void channelCreatesItsFileWithTheContent() throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var fs = Mega65FileSystem.openImage(img.file(), Map.of())) {
      var p = fs.getPath("/new");
      try (var out = Files.newOutputStream(p)) {
        out.write(1);
        assertFalse(Files.exists(p));
      }
      assertEquals(1, Files.size(p));
      Files.createFile(fs.getPath("/empty"));
      assertEquals(0, Files.size(fs.getPath("/empty")));
      assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> Files.createFile(fs.getPath("/empty")));
      var x = fs.getPath("/x");
      var first = Files.newByteChannel(x, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
      Files.writeString(x, "other");
      assertThrows(java.nio.file.FileAlreadyExistsException.class, first::close);
      assertEquals("other", Files.readString(x));
    }
  }
}
