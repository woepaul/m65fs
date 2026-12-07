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
