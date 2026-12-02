package io.github.paw.m65fs.etherload;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.transport.Mega65TimeoutException;
import io.github.paw.m65fs.transport.Target;
import io.github.paw.m65fs.transport.UdpLink;
import io.github.paw.m65fs.transport.WindowProtocol;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.time.Duration;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

class EtherloadTest {

  @Test
  void triggerPacketMatchesEtherloadCommon() {
    // trigger_eth_hyperrupt(): 128 zero bytes with magic_string[12] at offset 0x24
    byte[] expected = new byte[128];
    byte[] magic = {0x65, 0x47, 0x53, 0x4b, 0x45, 0x59, 0x43, 0x4f, 0x44, 0x45, 0x00, (byte) 0x80};
    System.arraycopy(magic, 0, expected, 0x24, magic.length);
    assertArrayEquals(expected, Etherload.triggerPacket());
  }

  @Test
  void loadPacketLayout() {
    byte[] data = {1, 2, 3};
    byte[] p = Etherload.dmaPacket(0x0123_4567, data, 0, 3);
    assertEquals(1280, p.length);
    assertEquals(0x12, p[0x0e] & 0xff, "destination MB");
    assertEquals(3, WindowProtocol.le16(p, 0x11));
    assertEquals(0x4567, WindowProtocol.le16(p, 0x16));
    assertEquals(0x03, p[0x18] & 0xff, "destination bank");
    assertEquals(0x0123_4567, EthletProtocols.Load.loadAddress(p));
    assertArrayEquals(data, Arrays.copyOfRange(p, 0x100, 0x103));
  }

  @Test
  void bootstrapUploadsHelperAndRunsIt() throws Exception {
    try (var hv = new FakeHypervisor(0, 0, 1); var link = UdpLink.open(hv.target())) {
      var el = Etherload.on(link);
      el.triggerHyperrupt();
      byte[] prg = Etherload.bundledHelper();
      // bootstrap() would multicast the trigger, which needs an interface; do the rest by hand
      el.ping(Etherload.DEFAULT_TIMEOUT);
      el.startHelper(prg);

      int load = WindowProtocol.le16(prg, 0);
      assertArrayEquals(Arrays.copyOfRange(prg, 2, prg.length),
          Arrays.copyOfRange(hv.memory, load, load + prg.length - 2));
      var jump = hv.starts(Ethlet.START_MODE_JUMP).getLast();
      assertEquals(load, jump.address(), "started at its load address, without a reset");
      assertEquals("", jump.imageName());
      assertTrue(jump.keepSession(), "quitting the helper resumes the program the trigger froze");
    }
  }

  @Test
  void jumpingToAProgramEndsTheTriggerSession() throws Exception {
    try (var hv = new FakeHypervisor(0, 0, 1); var link = UdpLink.open(hv.target())) {
      var el = Etherload.on(link);
      el.triggerHyperrupt();
      el.ping(Etherload.DEFAULT_TIMEOUT);
      el.jump(0x2000, null);
      var jump = hv.starts(Ethlet.START_MODE_JUMP).getLast();
      assertEquals(false, jump.keepSession(), "a new program: the next trigger freezes it");
      assertEquals(false, jump.run());
    }
  }

  @Test
  void survivesPacketLossAndDuplicates() throws Exception {
    try (var hv = new FakeHypervisor(0.1, 0.1, 42); var link = UdpLink.open(hv.target())) {
      var el = Etherload.on(link);
      el.triggerHyperrupt();
      byte[] data = new byte[200_000];
      new Random(7).nextBytes(data);
      el.writeMemory(0x10000, data, 0, data.length, Duration.ofSeconds(10));
      el.awaitAll(Duration.ofSeconds(10));
      assertArrayEquals(data, Arrays.copyOfRange(hv.memory, 0x10000, 0x10000 + data.length));
      assertTrue(hv.dropped.get() > 0, "test should actually have dropped packets");
      assertTrue(el.window().retransmissions() > 0);
    }
  }

  @Test
  void writesNeverCrossMegabyteBoundary() throws Exception {
    try (var hv = new FakeHypervisor(0, 0, 1); var link = UdpLink.open(hv.target())) {
      var el = Etherload.on(link);
      el.triggerHyperrupt();
      // 0xFFE00 + 1024 would cross into the next MB -> must be split into 512 + 512
      byte[] data = new byte[1024];
      Arrays.fill(data, (byte) 0x5a);
      el.writeMemory(0x0FFE00, data, 0, data.length, Etherload.DEFAULT_TIMEOUT);
      el.awaitAll(Etherload.DEFAULT_TIMEOUT);
      assertEquals(2, hv.dmaPackets.get(), "one packet each side of the 1 MiB boundary");
      assertEquals(0x5a, hv.memory[0x0FFE00]);
      assertEquals(0x5a, hv.memory[0x0FFFFF]);
      assertEquals(0x5a, hv.memory[0x100000]);
      assertEquals(0x5a, hv.memory[0x1001FF]);
      assertEquals(0, hv.memory[0x100200]);
    }
  }

  @Test
  void connectDoesNotTriggerTwiceRightAfterAQuickCheck() throws Exception {
    try (var hv = new FakeHypervisor(0, 0, 1)) {
      // the remembered address is checked with a trigger and a ping ...
      assertTrue(Etherload.answers(hv.target(), Duration.ofMillis(500)));
      assertEquals(1, hv.triggers.get());
      // ... and the session that follows uses the running ETHLOAD: a second trigger would save
      // the root as working directory (the first one changed to it)
      try (var link = UdpLink.open(hv.target())) {
        var el = Etherload.connect(link);
        assertEquals(1, hv.triggers.get());
        el.jump(0xc000, null); // START takes the machine over: ETHLOAD is gone
      }
      try (var link = UdpLink.open(hv.target())) {
        Etherload.connect(link);
        assertEquals(2, hv.triggers.get(), "nothing runs ethlets any more: trigger again");
      }
    }
  }

  @Test
  void pingTimesOutWithoutMega65() throws Exception {
    // a port nobody listens on
    var target = new Target((Inet6Address) InetAddress.getByName("::1"), 9, null);
    try (var link = UdpLink.open(target)) {
      var el = Etherload.on(link);
      el.triggerHyperrupt();
      assertThrows(Mega65TimeoutException.class, () -> el.ping(Duration.ofMillis(300)));
    }
  }
}
