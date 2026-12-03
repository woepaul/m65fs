package io.github.paw.m65fs.launch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.etherload.Etherload.Video;
import io.github.paw.m65fs.etherload.Ethlet;
import io.github.paw.m65fs.etherload.FakeHypervisor;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** The launcher against the simulated hypervisor: what lands in memory and which ethlet ends it. */
class Mega65LauncherTest {

  static byte[] prg(int load, int size) {
    byte[] p = new byte[size + 2];
    p[0] = (byte) load;
    p[1] = (byte) (load >> 8);
    for (int i = 2; i < p.length; i++) {
      p[i] = (byte) (i * 7);
    }
    return p;
  }

  static byte[] memory(FakeHypervisor hv, int addr, int len) {
    return Arrays.copyOfRange(hv.memory, addr, addr + len);
  }

  @Test
  void c64ProgramIsLoadedAndRunAfterAC64Reset() throws Exception {
    try (var hv = new FakeHypervisor(0.02, 0.02, 1)) {
      byte[] p = prg(0x0801, 5000);
      var mode = Mega65Launcher.runPrg(hv.target(), p,
          Mega65Launcher.Options.defaults().withMount("Data Disk.d81").withVideo(Video.PAL));
      assertEquals(MachineMode.C64, mode);
      assertTrue(hv.triggers.get() >= 1);
      assertArrayEquals(Arrays.copyOfRange(p, 2, p.length), memory(hv, 0x0801, 5000));
      var reset = hv.starts(Ethlet.START_MODE_C64).getLast();
      assertEquals(0x0801 + 5000, reset.address());
      assertTrue(reset.run());
      assertEquals(1, reset.video(), "PAL");
      assertEquals("Data Disk.d81", reset.imageName());
      assertEquals((byte) 'd', reset.packet()[Ethlet.START_IMAGE], "PETSCII: letters with swapped case");
    }
  }

  @Test
  void mega65ProgramIsLoadedAndRunAfterAMega65Reset() throws Exception {
    try (var hv = new FakeHypervisor(0, 0, 1)) {
      byte[] p = prg(0x2001, 40_000);
      assertEquals(MachineMode.MEGA65, Mega65Launcher.runPrg(hv.target(), p,
          Mega65Launcher.Options.defaults().withRun(false)));
      assertArrayEquals(Arrays.copyOfRange(p, 2, p.length), memory(hv, 0x2001, 40_000));
      var reset = hv.starts(Ethlet.START_MODE_MEGA65).getLast();
      assertEquals(0x2001 + 40_000, reset.address());
      assertFalse(reset.run());
      assertEquals("", reset.imageName());
      assertTrue(hv.starts(Ethlet.START_MODE_C64).isEmpty());
    }
  }

  @Test
  void otherLoadAddressesNeedAJumpAndFailBeforeTouchingTheMachine() throws Exception {
    try (var hv = new FakeHypervisor(0, 0, 1)) {
      byte[] p = prg(0xc000, 100);
      var e = assertThrows(IllegalArgumentException.class,
          () -> Mega65Launcher.runPrg(hv.target(), p, Mega65Launcher.Options.defaults()));
      assertTrue(e.getMessage().contains("$C000"), e.getMessage());
      assertEquals(0, hv.triggers.get());

      assertNull(Mega65Launcher.runPrg(hv.target(), p,
          Mega65Launcher.Options.defaults().withJump(0xc000).withMount("TOOLS.D81")));
      assertArrayEquals(Arrays.copyOfRange(p, 2, p.length), memory(hv, 0xc000, 100));
      var jump = hv.starts(Ethlet.START_MODE_JUMP).getLast();
      assertEquals(0xc000, jump.address());
      assertEquals("TOOLS.D81", jump.imageName());
      assertThrows(IllegalArgumentException.class,
          () -> Mega65Launcher.Options.defaults().withJump(0xc000).withMount("x".repeat(64) + ".d81"));
      assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), prg(0xff00, 0x200),
          Mega65Launcher.Options.defaults()), "beyond $FFFF");
    }
  }

  @Test
  void machineCodeWithAModeStartsFromABasicLineAfterTheReset() throws Exception {
    try (var hv = new FakeHypervisor(0, 0, 1)) {
      byte[] p = prg(0xc000, 100);
      // C64 mode: the code at $C000, "0 SYS49152" at $0801, a C64 reset that RUNs it
      assertEquals(MachineMode.C64, Mega65Launcher.runPrg(hv.target(), p,
          Mega65Launcher.Options.defaults().withJump(0xc000).withMode(MachineMode.C64)));
      assertArrayEquals(Arrays.copyOfRange(p, 2, p.length), memory(hv, 0xc000, 100));
      byte[] c64 = Mega65Launcher.starter(MachineMode.C64, 0xc000);
      assertEquals(java.util.List.of("0 SYS49152"), io.github.paw.m65fs.cbm.BasicLister.list(c64,
          io.github.paw.m65fs.cbm.BasicLister.Dialect.BASIC_2, io.github.paw.m65fs.cbm.Petscii.Charset.UPPER));
      assertArrayEquals(Arrays.copyOfRange(c64, 2, c64.length), memory(hv, 0x0801, c64.length - 2));
      var reset = hv.starts(Ethlet.START_MODE_C64).getLast();
      assertEquals(0x0801 + c64.length - 2, reset.address());
      assertTrue(reset.run());
      assertTrue(hv.starts(Ethlet.START_MODE_JUMP).isEmpty(), "no jump: the BASIC line starts it");
      // MEGA65 mode: "0 BANK0:SYS40960" at $2001 (code below $C000: above it is ROM and I/O at SYS time)
      byte[] low = prg(0xa000, 100);
      byte[] m65 = Mega65Launcher.starter(MachineMode.MEGA65, 0xa000);
      assertEquals(java.util.List.of("0 BANK0:SYS40960"), io.github.paw.m65fs.cbm.BasicLister.list(m65,
          io.github.paw.m65fs.cbm.BasicLister.Dialect.BASIC_65, io.github.paw.m65fs.cbm.Petscii.Charset.UPPER));
      assertEquals(MachineMode.MEGA65, Mega65Launcher.runPrg(hv.target(), low,
          Mega65Launcher.Options.defaults().withJump(0xa000).withMode(MachineMode.MEGA65)));
      assertArrayEquals(Arrays.copyOfRange(m65, 2, m65.length), memory(hv, 0x2001, m65.length - 2));
      assertTrue(hv.starts(Ethlet.START_MODE_MEGA65).getLast().run());
      // code where the BASIC line goes: refused before anything is sent
      int triggers = hv.triggers.get();
      var e = assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), prg(0x0800, 50),
          Mega65Launcher.Options.defaults().withJump(0x0800).withMode(MachineMode.C64)));
      assertTrue(e.getMessage().contains("overlaps the BASIC line"), e.getMessage());
      assertEquals(triggers, hv.triggers.get());
      var rom = assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), prg(0xc000, 50),
          Mega65Launcher.Options.defaults().withJump(0xc000).withMode(MachineMode.MEGA65)));
      assertTrue(rom.getMessage().contains("In MEGA65 mode $C000-$FFFF is ROM and I/O"), rom.getMessage());
      assertEquals(triggers, hv.triggers.get());
    }
  }

  @Test
  void diskBootUploadsTheRightLoaderAndMounts() throws Exception {
    try (var hv = new FakeHypervisor(0, 0, 1)) {
      var c64 = new Mega65Launcher.Boot("Game Disk.D81", MachineMode.C64, Petscii.fromAscii("GAME"), 0x0801);
      Mega65Launcher.boot(hv.target(), c64, Video.UNCHANGED);
      byte[] loader = BootLoaders.c64(Petscii.fromAscii("GAME"));
      assertArrayEquals(Arrays.copyOfRange(loader, 2, loader.length), memory(hv, 0x0801, loader.length - 2));
      var reset = hv.starts(Ethlet.START_MODE_C64).getLast();
      assertEquals("Game Disk.D81", reset.imageName());
      assertEquals(0x0801 + loader.length - 2, reset.address());
      assertTrue(reset.run());

      var m65 = new Mega65Launcher.Boot("DEMO.D81", MachineMode.MEGA65, Petscii.fromAscii("DEMO"), 0x2001);
      Mega65Launcher.boot(hv.target(), m65, Video.NTSC);
      byte[] basic = BootLoaders.mega65(Petscii.fromAscii("DEMO"), "DEMO.D81");
      assertArrayEquals(Arrays.copyOfRange(basic, 2, basic.length), memory(hv, 0x2001, basic.length - 2));
      var reset65 = hv.starts(Ethlet.START_MODE_MEGA65).getLast();
      assertEquals("", reset65.imageName(), "MEGA65 mode: the loader attaches, not the reset");
      assertEquals(0x2001 + basic.length - 2, reset65.address());
      assertTrue(reset65.run());
      assertEquals(2, reset65.video(), "NTSC");
    }
  }

  @Test
  void plainResetKeepsNoProgram() throws Exception {
    try (var hv = new FakeHypervisor(0, 0, 1)) {
      Mega65Launcher.reset(hv.target(), MachineMode.MEGA65, null, Video.UNCHANGED);
      var reset = hv.starts(Ethlet.START_MODE_MEGA65).getLast();
      assertEquals(0, reset.address());
      assertFalse(reset.run());
      assertEquals("", reset.imageName());
    }
  }

  @Test
  void keysNeedTheNetworkPrinterAndMega65ModeAndFailBeforeTheReset() throws Exception {
    byte[] keys = {'L', 'I', 'S', 'T', 13};
    var options = Mega65Launcher.Options.defaults().withKeys(keys);
    keys[0] = 'X';
    assertEquals('L', options.keys()[0], "kept as a copy");
    assertEquals(options, Mega65Launcher.Options.defaults().withKeys(new byte[] {'L', 'I', 'S', 'T', 13}));
    assertThrows(IllegalArgumentException.class,
        () -> Mega65Launcher.Options.defaults().withKeys(new byte[Mirror.MAX_KEYS + 1]));
    try (var hv = new FakeHypervisor(0, 0, 1)) {
      assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), null,
          options.withNetprint(false)));
      assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), null,
          Mega65Launcher.Options.defaults().withNetprint(false)), "no program needs the printer");
      assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), prg(0x0801, 10), options));
      assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), prg(0xc000, 10),
          options.withJump(0xc000)));
      // the simulated machine's address gives no printer, which types the keys: nothing is reset
      var e = assertThrows(java.io.IOException.class, () -> Mega65Launcher.runPrg(hv.target(), null, options));
      assertTrue(e.getMessage().startsWith("Can't type the keys"), e.getMessage());
      assertTrue(hv.starts(Ethlet.START_MODE_MEGA65).isEmpty());
    }
  }
}
