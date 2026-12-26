package io.github.paw.m65fs.hyppo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.block.ImageFileBlockDevice;
import io.github.paw.m65fs.fat32.FatImages;
import io.github.paw.m65fs.transport.Mega65TimeoutException;
import io.github.paw.m65fs.transport.Target;
import java.io.IOException;
import java.net.Inet6Address;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HyppoSessionTest {

  @Test
  void peekPokeAndSectorsWithLossAndDuplicates(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0.05, 0.05, 1)) {
      try (var s = HyppoSession.connect(fake.target())) {
        byte[] data = new byte[3000];                            // more than one poke (1200)
        new Random(2).nextBytes(data);
        s.poke(0x8000123, data);                                 // attic RAM, odd address
        assertArrayEquals(data, s.peek(0x8000123, 3000));        // pieces of 256
        assertArrayEquals(Arrays.copyOfRange(data, 5, 6), s.peek(0x8000128, 1), "odd counts");
        s.poke(0x800fff0, data);                                 // across a 64K boundary: split
        assertArrayEquals(data, s.peek(0x800fff0, 3000));
        s.poke(0xffd3021, new byte[] {7});                       // I/O
        assertEquals(7, fake.peekMemory(0xffd3021));
        fake.pokeMemory(HyppoSession.SAVED_BORDER, (byte) 6);     // grey now, the program's blue saved
        fake.pokeMemory(HyppoSession.BORDER, (byte) 12);
        assertArrayEquals(new byte[] {6, 7}, s.peek(HyppoSession.BORDER, 2), "the program's border");
        s.poke(HyppoSession.BORDER, new byte[] {2});
        assertEquals(2, fake.peekMemory(HyppoSession.SAVED_BORDER), "kept when the program continues");

        byte[] sectors = new byte[3 * 512];
        new Random(3).nextBytes(sectors);
        s.writeSectors(5000, ByteBuffer.wrap(sectors));
        var back = ByteBuffer.allocate(3 * 512);
        s.readSectors(5000, back);
        assertArrayEquals(sectors, back.array());
        var direct = ByteBuffer.allocate(512);
        dev.read(5001, direct);
        assertArrayEquals(Arrays.copyOfRange(sectors, 512, 1024), direct.array());
        byte[] many = new byte[70 * 512];                        // runs of 32 with lost answers
        new Random(4).nextBytes(many);
        s.writeSectors(9000, ByteBuffer.wrap(many));
        var manyBack = ByteBuffer.allocate(70 * 512);
        s.readSectors(9000, manyBack);
        assertArrayEquals(many, manyBack.array());
        assertTrue(s.retransmissions() > 0, "the loss was noticed and repaired");
      }
      assertTrue(fake.rdsecs >= 3, "sectors read with rdsec");
      assertEquals(2, fake.multiRuns, "3 and 70 sectors: one multi-block write each");
      assertEquals(-1, fake.multiNext);
      assertEquals(1, fake.resumes);
      assertEquals(0, fake.dirtyResumes, "registers, SD sector buffer and sector number restored");
      assertFalse(fake.inLoop);
      assertEquals(List.of(), fake.errors());
    }
  }

  /** HYPPO is busy: the trigger is answered late, and the core has signalled it a second time. */
  @Test
  void aLateTriggerLeavesNoSecondTrap(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 1)) {
      fake.nextReadyLate = 300;
      long t0 = System.nanoTime();
      try (var s = HyppoSession.connect(fake.target())) {
        s.peek(0x800, 16);
        fake.nextReadyLate = 150;                    // and within a DOS call
        s.dosCall(0x04, 0, 0, 0);
      }
      assertTrue(System.nanoTime() - t0 < 3_000_000_000L, "no wait for the watchdog");
      assertTrue(fake.triggers >= 4, "triggers: " + fake.triggers);
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void coreSlots(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0.05, 0.05, 1)) {
      byte[] core = new byte[512];
      put(core, 0, "MEGA65BITSTREAM0");
      put(core, 0x10, "MEGA65");
      put(core, 0x30, "Release 0.97                    ");
      core[0x70] = 6;
      core[0x7c] = (byte) 0x84;
      core[0x82] = 0x7f;
      fake.flash.put(0x800000, core);
      fake.flash.put(0x1000000, new byte[512]);
      fake.pokeMemory(HyppoSession.MODEL, (byte) 6);
      fake.pokeMemory(HyppoSession.FLASH_BUFFER, (byte) 0x55);
      try (var s = HyppoSession.connect(fake.target())) {
        assertThrows(IOException.class, s::coreSlots, "no flash controller");
        assertEquals(List.of(), fake.flashReads, "and no command given to whatever is there");
        fake.pokeMemory(HyppoSession.FLASH_STATUS + 1, (byte) 64);
        fake.pokeMemory(HyppoSession.FLASH_STATUS + 2, (byte) 0x40);
        List<CoreSlot> slots = s.coreSlots();
        assertEquals(8, slots.size());
        assertEquals(CoreSlot.State.EMPTY, slots.get(0).state());
        assertEquals(new CoreSlot(1, CoreSlot.State.CORE, "MEGA65", "Release 0.97", 6, 0x84, 0x7f0000), slots.get(1));
        assertEquals(CoreSlot.State.UNKNOWN, slots.get(2).state());

        // the flags of a later slot don't count if an earlier one has them
        byte[] second = core.clone();
        second[0x7c] = (byte) 0x85;
        fake.flash.put(0x1800000, second);
        assertEquals(List.of(0, 0x84, 0, 0x01, 0, 0, 0, 0), s.coreSlots().stream().map(CoreSlot::bootFlags).toList());

        // no default flag: slot 1, or slot 2 with DIP switch 4 on
        core[0x7c] = 0;
        second[0x7c] = 0x01;
        assertEquals(List.of(0, 0x80, 0, 0x01, 0, 0, 0, 0), s.coreSlots().stream().map(CoreSlot::bootFlags).toList());
        fake.pokeMemory(HyppoSession.DIP_SWITCHES, (byte) 0x08);
        assertEquals(List.of(0, 0, 0x80, 0x01, 0, 0, 0, 0), s.coreSlots().stream().map(CoreSlot::bootFlags).toList());
      }
      assertEquals(0x55, fake.peekMemory(HyppoSession.FLASH_BUFFER), "buffer restored");
      assertEquals(0, fake.dirtyResumes);
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void noRequestsToACoreWithoutTheTrap(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 1)) {
      fake.noTrap = true;
      assertFalse(HyppoSession.answers(fake.target(), Duration.ofMillis(50)));
      assertThrows(Mega65TimeoutException.class, () -> HyppoSession.connect(fake.target(), Duration.ofMillis(50)));
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void anotherMega65IgnoresTriggersAndRequests(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 1)) {
      fake.setMac(new byte[] {(byte) 0xe2, 0x7a, 0x02, (byte) 0xff, (byte) 0x86, (byte) 0xe5});
      assertFalse(HyppoSession.answers(fake.target(), Duration.ofMillis(50)));
      assertFalse(fake.inLoop, "the trigger was for another MEGA65");
      assertTrue(fake.foreign() > 0);
      // in a session (the trigger was for it), a request for another MEGA65 is not run
      fake.setMac(Frames.macOfLinkLocal(fake.target().address().getAddress()));
      int before = fake.foreign();
      assertTrue(HyppoSession.answers(fake.target(), Duration.ofMillis(200)));
      assertEquals(before, fake.foreign(), "its own trigger and peek");
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void lostReady(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 1)) {
      fake.dropNextReady = true;
      Thread watchdog = Thread.ofPlatform().daemon().start(() -> {   // the loop's: it leaves by itself
        while (!fake.inLoop) {
          Thread.onSpinWait();
        }
        try {
          Thread.sleep(150);
        } catch (InterruptedException e) {
          return;
        }
        fake.inLoop = false;
      });
      try (var s = HyppoSession.connect(fake.target(), Duration.ofMillis(300))) {
        assertEquals(19, s.peek(HyppoSession.SHADOW, 19).length);
      }
      watchdog.interrupt();
      assertEquals(2, fake.triggers);
      assertEquals(List.of(), fake.errors());
    }
  }

  /** A core file for model 6 of {@code length} random bytes. */
  private static byte[] coreFile(int length, long seed) {
    byte[] f = new byte[length];
    new Random(seed).nextBytes(f);
    Arrays.fill(f, 0, 512, (byte) 0);
    put(f, 0, "MEGA65BITSTREAM0");
    put(f, 0x10, "Test core " + seed);
    f[0x70] = 6;
    var le = ByteBuffer.wrap(f).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    le.putInt(0x80, length);
    le.putInt(0x84, 0xf0f0f0f0);
    var crc = new java.util.zip.CRC32();
    crc.update(f);
    le.putInt(0x84, (int) crc.getValue());
    return f;
  }

  private static void withFlash(FakeHyppo fake) {
    fake.pokeMemory(HyppoSession.MODEL, (byte) 6);
    fake.pokeMemory(HyppoSession.FLASH_STATUS + 1, (byte) 64);
    fake.pokeMemory(HyppoSession.FLASH_STATUS + 2, (byte) 0x40);
    fake.flash.put(6 * CoreSlot.SIZE, new byte[512]);              // the neighbours
    fake.flash.put(7 * CoreSlot.SIZE - 512, new byte[512]);
    fake.flash.put(7 * CoreSlot.SIZE, new byte[512]);              // an old core
    fake.flash.put(7 * CoreSlot.SIZE + 0x40000, new byte[512]);
  }

  private static void assertFlashed(FakeHyppo fake, byte[] core) {
    for (int a = 0; a < core.length; a += 512) {
      byte[] want = new byte[512];
      Arrays.fill(want, (byte) 0xff);
      System.arraycopy(core, a, want, 0, Math.min(512, core.length - a));
      assertArrayEquals(want, fake.flash.get(7 * CoreSlot.SIZE + a), "at " + a);
    }
    assertTrue(fake.flashLog.stream().allMatch(l -> Integer.parseInt(l.substring(3), 16) >= 7 * CoreSlot.SIZE));
    assertEquals(3, fake.flash.size() - (core.length + 511) / 512 + 1, "the neighbours kept");
  }

  @Test
  void flashCore(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0.02, 0.05, 1)) {
      withFlash(fake);
      byte[] core = coreFile(600_001, 1);
      var done = new java.util.ArrayList<Long>();
      try (var s = HyppoSession.connect(fake.target())) {
        fake.corruptNextProgram = true;
        assertTrue(s.flashCore(7, core, done::add));
        assertFlashed(fake, core);
        List<String> writes = fake.flashLog.stream().filter(l -> !l.startsWith("62")).toList();
        assertEquals("6a 3800000", writes.getFirst(), "the header goes first");
        assertEquals("63 3800000", writes.getLast(), "and comes last");
        assertEquals(1, writes.stream().filter("6a 3840000"::equals).count(), "block 1 once");
        assertEquals(2, writes.stream().filter("6a 3880000"::equals).count(), "block 2 again after a bad byte");
        assertEquals((600_001 + 511) / 512 * 512L, done.getLast());

        fake.flashLog.clear();
        assertFalse(s.flashCore(7, core, n -> {}), "already there");
        assertTrue(fake.flashLog.stream().allMatch(l -> l.startsWith("62")));

        fake.flashLog.clear();                                     // only what differs, and the header
        byte[] other = core.clone();
        other[0x50000] ^= 1;
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        Arrays.fill(other, 0x84, 0x88, (byte) 0xf0);
        crc.update(other);
        ByteBuffer.wrap(other).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(0x84, (int) crc.getValue());
        assertTrue(s.flashCore(7, other, n -> {}));
        assertFlashed(fake, other);
        assertFalse(fake.flashLog.contains("6a 3880000"));
      }
      assertEquals(0, fake.dirtyResumes);
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void readCopyAndEraseACore(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0.02, 0.05, 1)) {
      withFlash(fake);
      byte[] core = coreFile(300_123, 2);
      for (int a = 0; a < core.length; a += 512) {
        byte[] b = new byte[512];
        Arrays.fill(b, (byte) 0xff);
        System.arraycopy(core, a, b, 0, Math.min(512, core.length - a));
        fake.flash.put(2 * CoreSlot.SIZE + a, b);
      }
      byte[] buffer = new byte[512];
      Arrays.fill(buffer, (byte) 0x5a);
      for (int i = 0; i < 512; i++) {
        fake.pokeMemory(HyppoSession.FLASH_BUFFER + i, buffer[i]);
      }
      try (var s = HyppoSession.connect(fake.target())) {
        var done = new java.util.ArrayList<Long>();
        byte[] read = s.readCore(2, done::add);
        assertArrayEquals(core, read);
        assertEquals((long) core.length, done.getLast());
        assertArrayEquals(buffer, s.peek(HyppoSession.FLASH_BUFFER, 512), "the buffer restored");

        assertTrue(s.flashCore(7, read, n -> {}));                  // --copy 2 7
        for (int a = 0; a < core.length; a += 512) {
          assertArrayEquals(fake.flash.get(2 * CoreSlot.SIZE + a), fake.flash.get(7 * CoreSlot.SIZE + a), "at " + a);
        }

        s.eraseCore(2);                                             // --erase 2
        assertEquals(CoreSlot.State.EMPTY, s.coreSlots().get(2).state());
        assertEquals(CoreSlot.State.CORE, s.coreSlots().get(7).state());
        assertTrue(fake.flashLog.stream().filter(l -> l.startsWith("6a 1")).allMatch("6a 1000000"::equals),
            "only slot 2's first block erased");

        assertThrows(IOException.class, () -> s.readCore(2, n -> {}), "empty now");
        assertThrows(IOException.class, () -> s.readCore(6, n -> {}), "unknown content");
        assertThrows(IOException.class, () -> s.eraseCore(0), "the factory core");

        byte[] bad = fake.flash.get(7 * CoreSlot.SIZE + 0x20000).clone();
        bad[3] ^= 1;
        fake.flash.put(7 * CoreSlot.SIZE + 0x20000, bad);
        IOException e = assertThrows(IOException.class, () -> s.readCore(7, n -> {}));
        assertTrue(e.getMessage().contains("CRC"), e.getMessage());
      }
      assertEquals(0, fake.dirtyResumes);
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void bootCore(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 1)) {
      withFlash(fake);
      fake.flash.put(7 * CoreSlot.SIZE, Arrays.copyOf(coreFile(10_000, 1), 512));
      try (var s = HyppoSession.connect(fake.target())) {
        assertThrows(IOException.class, () -> s.bootCore(5), "empty");
        assertThrows(IOException.class, () -> s.bootCore(6), "unknown content");
        assertThrows(IOException.class, () -> s.bootCore(8));
        assertEquals(0, fake.bootAddress);
        fake.ignoreBoot = true;
        assertThrows(IOException.class, () -> s.bootCore(7), "still answers");
      }
      fake.inLoop = false;
      fake.ignoreBoot = false;
      try (var s = HyppoSession.connect(fake.target())) {
        assertEquals("Test core 1", s.bootCore(7).name());
      }
      assertEquals(0x38010, fake.bootAddress, "$3801000: after the header");
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void resetIntoRom(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0.05, 0.05, 1)) {
      byte[] rom = new byte[HyppoSession.ROM_SIZE];
      new Random(5).nextBytes(rom);
      rom[0x1fffc] = 0x34;                                       // reset vector $E234
      rom[0x1fffd] = (byte) 0xe2;
      fake.pokeMemory(0xffd3054, (byte) 0xff);
      try (var s = HyppoSession.connect(fake.target())) {
        assertThrows(IllegalArgumentException.class, () -> s.resetIntoRom(new byte[1000]));
        s.resetIntoRom(rom);
        assertThrows(IOException.class, () -> s.peek(0x20000, 1), "the session has ended");
      }
      for (int i = 0; i < rom.length; i += 97) {
        assertEquals(rom[i], fake.peekMemory(0x20000 + i));
      }
      for (int i = 0; i < 0x1000; i++) {
        assertEquals(rom[0xd000 + i], fake.peekMemory(0xff7e000 + i), "character WOM from $2D000");
      }
      assertEquals(0x20, fake.peekMemory(0xffd3054) & 0xff, "extended graphics off, PALEMU kept");
      int[] want = {0x07, 0xe7, 0x08, 0x34, 0x09, 0xe2, 0x0a, 0, 0x0b, 0, 0x0c, 0, 0x0d, 0, 0x0e, 0, 0x0f, 0,
          0x10, 0x3f, 0x11, 0x3f};
      for (int i = 0; i < want.length; i += 2) {
        assertEquals(want[i + 1], fake.peekMemory(HyppoSession.SHADOW + want[i]) & 0xff, "shadow register " + want[i]);
      }
      assertEquals(1, fake.resumes, "into the ROM's reset");
      assertFalse(fake.inLoop);
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void flashCoreRefusals(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 1)) {
      withFlash(fake);
      byte[] core = coreFile(10_000, 1);
      byte[] damaged = core.clone();
      damaged[9000] ^= 1;
      byte[] otherModel = core.clone();
      otherModel[0x70] = 3;
      try (var s = HyppoSession.connect(fake.target())) {
        assertThrows(IOException.class, () -> s.flashCore(0, core, n -> {}), "the factory core");
        assertThrows(IOException.class, () -> s.flashCore(8, core, n -> {}));
        assertThrows(IOException.class, () -> s.flashCore(7, damaged, n -> {}));
        assertThrows(IOException.class, () -> s.flashCore(7, otherModel, n -> {}));
        assertThrows(IOException.class, () -> s.flashCore(7, Arrays.copyOf(core, 9_999), n -> {}), "cut off");
        assertEquals(List.of(), fake.flashLog);
      }
    }
  }

  @Test
  void flashCoreStoppedLeavesNoCore(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 1)) {
      withFlash(fake);
      byte[] core = coreFile(300_000, 1);
      try (var s = HyppoSession.connect(fake.target())) {
        int[] n = {0};
        fake.afterFlash = () -> {
          if (++n[0] == 50) {
            s.abort();                                             // Ctrl-C
          }
        };
        assertThrows(java.io.InterruptedIOException.class, () -> s.flashCore(7, core, x -> {}));
      }
      assertFalse(fake.flash.containsKey(7 * CoreSlot.SIZE), "header erased");
      assertEquals(1, fake.resumes);
      assertEquals(0, fake.dirtyResumes);
      assertEquals(List.of(), fake.errors());
    }
  }

  private static void put(byte[] to, int at, String s) {
    byte[] b = s.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    System.arraycopy(b, 0, to, at, b.length);
  }

  @Test
  void stoppedInTheMiddleOfAMultiBlockWriteTheRunEndsCleanly(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 8)) {
      byte[] before = new byte[20 * 512];
      dev.read(6000, ByteBuffer.wrap(before));
      byte[] data = new byte[20 * 512];
      new Random(8).nextBytes(data);
      try (var s = HyppoSession.connect(fake.target())) {
        int[] writes = {0};
        fake.afterWrite = () -> {
          if (++writes[0] == 5) {
            s.abort();                                         // Ctrl-C after the 5th block
          }
        };
        assertThrows(java.io.InterruptedIOException.class, () -> s.writeSectors(6000, ByteBuffer.wrap(data)));
      }
      assertEquals(-1, fake.multiNext, "the 6th block ended the run");
      assertEquals(0, fake.peekMemory(HyppoSession.MULTI_OPEN));
      assertEquals(0, fake.sdResets);
      byte[] after = new byte[20 * 512];
      dev.read(6000, ByteBuffer.wrap(after));
      assertArrayEquals(Arrays.copyOf(data, 6 * 512), Arrays.copyOf(after, 6 * 512));
      assertArrayEquals(Arrays.copyOfRange(before, 6 * 512, 20 * 512), Arrays.copyOfRange(after, 6 * 512, 20 * 512));
      assertEquals(1, fake.resumes, "the program continues");
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void anSdErrorInAMultiBlockWriteResetsTheController(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 9)) {
      try (var s = HyppoSession.connect(fake.target())) {
        int[] writes = {0};
        fake.afterWrite = () -> fake.failNextWrite = ++writes[0] == 2;
        var e = assertThrows(IOException.class, () -> s.writeSectors(6000, ByteBuffer.allocate(8 * 512)));
        assertTrue(e.getMessage().contains("SD card write error"), e.getMessage());
      }
      assertEquals(1, fake.sdResets);
      assertEquals(-1, fake.multiNext);
      assertEquals(0, fake.peekMemory(HyppoSession.MULTI_OPEN));
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void aMultiBlockWriteLeftOpenIsRepairedByTheNextSession(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 10)) {
      fake.multiNext = 7000;                                   // an earlier m65 died in a run
      fake.pokeMemory(HyppoSession.MULTI_OPEN, (byte) 1);
      try (var s = HyppoSession.connect(fake.target())) {
        assertEquals(1, fake.sdResets);
        s.readSectors(100, ByteBuffer.allocate(512));          // the card answers again
      }
      assertEquals(0, fake.peekMemory(HyppoSession.MULTI_OPEN));
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void sectorReadsWithoutTheMappableBufferFallBack(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 6)) {
      fake.colourRamAtDc00 = true;
      byte[] want = new byte[2 * 512];
      dev.read(100, ByteBuffer.wrap(want));
      try (var s = HyppoSession.connect(fake.target())) {
        var got = ByteBuffer.allocate(2 * 512);
        s.readSectors(100, got);
        assertArrayEquals(want, got.array());
      }
      assertEquals(0, fake.rdsecs, "sdcmd + peek instead");
      assertEquals(0, fake.dirtyResumes);
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void dosCallsWorkingDirectoryAndMount(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 4)) {
      int games;
      try (var fs = io.github.paw.m65fs.nio.Mega65FileSystem.openImage(img.file(), java.util.Map.of())) {
        Files.createDirectories(fs.getPath("/Games/Shooters"));
        Files.write(fs.getPath("/Games/Shooters/GAME.D81"), new byte[819_200]);
        games = (int) Files.getAttribute(fs.getPath("/Games"), "mega65:firstCluster");
      }
      try (var s = HyppoSession.connect(fake.target())) {
        var v = s.dosCall(0x00, 0, 0, 0);
        assertTrue(v.carry());
        assertEquals(0x03010301L, v.q() & 0xffffffffL);

        assertEquals(new HyppoSession.WorkingDirectory(0, games), s.changeWorkingDirectory(List.of("games")));
        assertEquals(games, fake.cwdCluster);
        assertEquals(games, s.workingDirectory().orElseThrow().cluster());
        assertThrows(IOException.class, () -> s.changeWorkingDirectory(List.of("nope")));

        assertTrue(s.mount("Games/Shooters/game.d81"));
        assertEquals(List.of("game.d81"), fake.mounted());
        assertFalse(s.mount("Games/Shooters/OTHER.D81"));

        fake.cwdSupported = false;
        assertTrue(s.workingDirectory().isEmpty());
      }
      assertEquals(1, fake.resumes, "DOS calls go through the stub, the program continues once, at the end");
      assertEquals(0, fake.dirtyResumes);
      assertTrue(fake.dosCalls > 10);
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void aLostCallFrameOrDoneReportIsRepaired(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 7)) {
      try (var s = HyppoSession.connect(fake.target(), Duration.ofMillis(100))) {
        fake.dropNextCall = true;                              // the loop still runs: sent again
        assertTrue(s.dosCall(0x00, 0, 0, 0).carry());
        fake.dropNextDone = true;                              // the call was made: trigger
        assertTrue(s.dosCall(0x00, 0, 0, 0).carry());
        assertEquals(2, fake.dosCalls, "each call made once");
        assertEquals(2, s.retransmissions());
      }
      assertEquals(1, fake.resumes);
      assertEquals(0, fake.dirtyResumes);
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void probeAnswersAndLeavesTheProgramAlone(@TempDir Path tmp) throws Exception {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 5)) {
      assertTrue(HyppoSession.answers(fake.target(), Duration.ofMillis(200)));
      for (int i = 0; i < 100 && fake.resumes == 0; i++) {
        Thread.sleep(10);                                      // the last frame has no reply
      }
      assertFalse(fake.inLoop);
      assertEquals(1, fake.resumes);
      assertEquals(0, fake.dirtyResumes);
    }
    var nobody = new Target((Inet6Address) Inet6Address.getByName("::1"), 9, null);
    assertFalse(HyppoSession.answers(nobody, Duration.ofMillis(50)));
  }

  @Test
  void noAnswerIsATimeout() throws IOException {
    var nobody = new Target((Inet6Address) Inet6Address.getByName("::1"), 9, null);
    assertThrows(Mega65TimeoutException.class, () -> HyppoSession.connect(nobody, Duration.ZERO));
  }

  @Test
  void ackChecksumsAreComplete() throws IOException {
    byte[] pcIp = Inet6Address.getByName("fe80::1").getAddress();
    byte[] m65Ip = Inet6Address.getByName("fe80::e07a:2ff:feff:86e4").getAddress();
    var f = new Frames(new byte[] {2, 0, 0, 0, 0, 1}, pcIp, Frames.macOfLinkLocal(m65Ip), m65Ip, 40000);
    assertArrayEquals(new byte[] {(byte) 0xe2, 0x7a, 0x02, (byte) 0xff, (byte) 0x86, (byte) 0xe4}, f.m65Mac());
    byte[] p = f.sdcmd(1, 0x41, 0x02, 0x1234);
    int hdr = Blob.SDCMD.offset("hdr");
    byte[] ip = Arrays.copyOfRange(p, hdr + 14, hdr + 54);
    byte[] udp = Arrays.copyOfRange(p, hdr + 54, hdr + Frames.REPLY);     // UDP header and tag
    assertEquals(0x86dd, ((p[hdr + 12] & 0xff) << 8) | (p[hdr + 13] & 0xff));
    assertEquals(10, ((ip[4] & 0xff) << 8) | (ip[5] & 0xff), "payload length: UDP header and tag");
    // the receiver's check: pseudo header + UDP header (with checksum) + data sums to 0xffff
    long sum = Frames.onesSum(0, Arrays.copyOfRange(ip, 8, 40));
    sum += 10 + 17;
    sum = Frames.onesSum(sum, udp);
    assertEquals(0xffff, Frames.fold(sum));
  }

  /** A second session on the same MEGA65 waits until the first is closed (one loop, one owner). */
  @Test
  void secondSessionWaitsForTheFirst(@TempDir Path tmp) throws Exception {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0, 0, 1)) {
      var first = HyppoSession.connect(fake.target());
      long[] opened = new long[1];
      var second = Thread.ofPlatform().start(() -> {
        try (var s = HyppoSession.connect(fake.target())) {
          opened[0] = System.nanoTime();
          s.peek(0x8000000, 1);
        } catch (IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
      });
      Thread.sleep(300);
      assertTrue(second.isAlive(), "waits while the first session is open");
      long closed = System.nanoTime();
      first.close();
      second.join(5000);
      assertFalse(second.isAlive());
      assertTrue(opened[0] >= closed, "opened only after the first one closed");
    }
  }

  /** BASIC 65's VIC registers, as peeked on an R6. */
  private static void textScreen(FakeHyppo fake) {
    int[][] regs = {{0x11, 0x1b}, {0x16, 0xc9}, {0x21, 6}, {0x30, 0x64}, {0x70, 0xff}, {0x31, 0xe0}, {0x54, 0x60}, {0x58, 80}, {0x5e, 80},
        {0x61, 0x08}, {0x69, 0x10}};
    for (int[] r : regs) {
      fake.pokeMemory(0xffd3000 + r[0], (byte) r[1]);
    }
    for (int i = 0; i < 3; i++) {
      fake.pokeMemory(0xffd3106 + 256 * i, (byte) (0x11 + i));
      fake.pokeMemory(0xffd3112 + 256 * i, (byte) (0x21 + i));
    }
    for (int i = 0; i < 80; i++) {
      fake.pokeMemory(0x800 + i, (byte) (i + 1));
      fake.pokeMemory(0xff80000 + i, (byte) (i % 16));
    }
  }

  private static String row(FakeHyppo fake) {
    var sb = new StringBuilder();
    for (int i = 0; i < 80; i++) {
      int c = fake.peekMemory(0x800 + i) & 0x7f;
      sb.append((char) (c >= 1 && c < 27 ? c + 64 : c));
    }
    return sb.toString();
  }

  private static void assertRowRestored(FakeHyppo fake) {
    assertEquals((byte) 0xff, fake.peekMemory(0xffd3070));
    for (int i = 0; i < 3; i++) {
      assertEquals(0x11 + i, fake.peekMemory(0xffd3106 + 256 * i));
      assertEquals(0x21 + i, fake.peekMemory(0xffd3112 + 256 * i));
    }
    for (int i = 0; i < 80; i++) {
      assertEquals((byte) (i + 1), fake.peekMemory(0x800 + i));
      assertEquals((byte) (i % 16), fake.peekMemory(0xff80000 + i));
    }
  }

  @Test
  void statusLineIsShownAndTheRowRestored(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0.05, 0.05, 11)) {
      textScreen(fake);
      try (var s = HyppoSession.connect(fake.target())) {       // a quick one: nothing to see
        s.showStatus("m65.ls", null);
        s.readSectors(100, ByteBuffer.allocate(512));
        assertRowRestored(fake);
      }
      try (var s = HyppoSession.connect(fake.target())) {
        s.statusDelay = s.statusInterval = Duration.ZERO;
        int[] pct = {1};
        s.showStatus("m65.cp game.d81", () -> pct[0] + "%");
        s.readSectors(100, ByteBuffer.allocate(512));
        assertTrue(row(fake).startsWith("M65.CP GAME.D81 ") && row(fake).endsWith(" 1%"), row(fake));
        assertEquals(0x62, fake.peekMemory(0xff80000), "red, bold and reverse: alternate palette");
        assertEquals((byte) 0xbe, fake.peekMemory(0xffd3070), "bank 2 mapped and alternate");
        assertEquals((byte) 0xff, fake.peekMemory(0xffd3112), "red");
        assertEquals(0, fake.peekMemory(0xffd3306), "black, not blue");
        pct[0] = 42;
        s.writeSectors(6000, ByteBuffer.allocate(8 * 512));
        assertTrue(row(fake).endsWith(" 42%"), row(fake));
        s.hideStatus();
        assertRowRestored(fake);
        s.readSectors(100, ByteBuffer.allocate(512));
        assertTrue(row(fake).startsWith("M65.CP"));
      }
      assertRowRestored(fake);
      try (var s = HyppoSession.connect(fake.target())) {       // Ctrl-C restores it too
        s.statusDelay = s.statusInterval = Duration.ZERO;
        s.showStatus("m65.cp", null);
        s.readSectors(100, ByteBuffer.allocate(512));
        assertTrue(row(fake).startsWith("M65.CP"));
        s.abort();
        assertThrows(IOException.class, () -> s.readSectors(100, ByteBuffer.allocate(512)));
      }
      assertRowRestored(fake);
      fake.pokeMemory(0xffd3031, (byte) 0xc0);                  // no attributes: reversed, in white
      try (var s = HyppoSession.connect(fake.target())) {
        s.statusDelay = s.statusInterval = Duration.ZERO;
        s.showStatus("m65.cp", null);
        s.readSectors(100, ByteBuffer.allocate(512));
        assertEquals((byte) 0x8d, fake.peekMemory(0x800), "reversed M");
        assertEquals(1, fake.peekMemory(0xff80000));
        assertEquals((byte) 0xff, fake.peekMemory(0xffd3070));
      }
      assertRowRestored(fake);
      fake.pokeMemory(0xffd3011, (byte) 0x3b);                  // bitmap: hands off
      try (var s = HyppoSession.connect(fake.target())) {
        s.statusDelay = s.statusInterval = Duration.ZERO;
        s.showStatus("m65.cp", null);
        s.readSectors(100, ByteBuffer.allocate(512));
        assertRowRestored(fake);
      }
      assertEquals(0, fake.dirtyResumes);
      assertEquals(List.of(), fake.errors());
    }
  }

  @Test
  void longStatusTextsKeepTheCommandAndTheEnd() {
    assertEquals("m65.cp ..long/name.d81", StatusLine.shorten("m65.cp a/very/very/long/name.d81", 22));
    assertEquals(40, new StatusLine(0x400, 0xff80000, 40, (byte) 1, true, -1, 6).render("x".repeat(200), "100%").length);
  }
}
