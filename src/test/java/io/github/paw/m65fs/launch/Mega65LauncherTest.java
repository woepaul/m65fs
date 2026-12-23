package io.github.paw.m65fs.launch;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.block.ImageFileBlockDevice;
import io.github.paw.m65fs.fat32.FatImages;
import io.github.paw.m65fs.hyppo.FakeHyppo;
import io.github.paw.m65fs.hyppo.HyppoSession;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The launcher against the simulated frame loop: what lands in memory, which images are
 * attached, and where the CPU goes when the session ends (start.a's trampoline, set up for a
 * reset into MEGA65 or C64 mode or a jump).
 */
class Mega65LauncherTest {

  @TempDir
  Path tmp;
  private FatImages.Image card;
  private ImageFileBlockDevice dev;
  private FakeHyppo hv;

  @BeforeEach
  void machine() throws IOException {
    card = FatImages.partitioned(tmp, 64);
    dev = ImageFileBlockDevice.open(card.file(), false);
    hv = new FakeHyppo(dev, 0, 0, 1);
    hv.attachAnyName = true;
    RequireMega65RomTest.version(hv, "V920423");
  }

  @AfterEach
  void done() throws IOException {
    assertEquals(List.of(), hv.errors());
    hv.close();
    dev.close();
  }

  static final Map<String, Integer> LABELS = labels();

  static Map<String, Integer> labels() {
    try (InputStream in = Mega65LauncherTest.class.getResourceAsStream("/io/github/paw/m65fs/blobs/hyppo_start.lbl")) {
      Map<String, Integer> m = new HashMap<>();
      for (String line : new String(in.readAllBytes(), StandardCharsets.US_ASCII).split("\n")) {
        String[] f = line.trim().split("\\s+");
        if (f.length >= 3 && f[1].equals("=") && f[2].startsWith("$")) {
          m.put(f[0], Integer.parseInt(f[2].substring(1), 16));
        }
      }
      return m;
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  static int label(String name) {
    return LABELS.get(name);
  }

  /** How the last session ended. */
  record Start(MachineMode mode, int jump, int flags, int video, int end) {
    boolean run() {
      return (flags & 1) != 0;
    }
  }

  int mem(int a) {
    return hv.peekMemory(a) & 0xff;
  }

  byte[] memory(int a, int n) {
    byte[] b = new byte[n];
    for (int i = 0; i < n; i++) {
      b[i] = hv.peekMemory(a + i);
    }
    return b;
  }

  Start started() {
    int pc = mem(HyppoSession.SHADOW + 8) | mem(HyppoSession.SHADOW + 9) << 8;
    assertEquals(label("tramp"), pc, "the CPU continues at the trampoline");
    assertEquals(0x24, mem(HyppoSession.SHADOW + 7), "P: 8-bit stack, interrupts off");
    int jmp = label("tramp_jmp");
    if (mem(jmp) == 0x4c) {
      return new Start(null, mem(jmp + 1) | mem(jmp + 2) << 8, 0, 0, 0);
    }
    assertEquals(0x6c, mem(jmp), "JMP (vector)");
    int video = (mem(0xffd306f) & 0x80) != 0 ? 2 : 1;
    if (mem(jmp + 1) == 0xf6) {
      int p = label("c_params");
      assertArrayEquals(new byte[] {(byte) 0xc3, (byte) 0xc2, (byte) 0xcd, '8', '0'}, memory(0x8004, 5), "CBM80");
      return new Start(MachineMode.C64, -1, mem(p), video, mem(p + 3) | mem(p + 4) << 8);
    }
    assertEquals(0xfc, mem(jmp + 1));
    int hook = label("hook");
    assertEquals(List.of(hook & 0xff, hook >> 8), List.of(mem(0x32007), mem(0x32008)), "BASIC 65's interrupt JMP");
    int p = 0x20000 + label("h_params");
    return new Start(MachineMode.MEGA65, -1, mem(p), video, mem(p + 3) | mem(p + 4) << 8);
  }

  static byte[] prg(int load, int size) {
    byte[] p = new byte[size + 2];
    p[0] = (byte) load;
    p[1] = (byte) (load >> 8);
    for (int i = 2; i < p.length; i++) {
      p[i] = (byte) (i * 7);
    }
    return p;
  }

  static byte[] body(byte[] prg) {
    return java.util.Arrays.copyOfRange(prg, 2, prg.length);
  }

  @Test
  void c64ProgramIsLoadedAndRunAfterAC64Reset() throws Exception {
    byte[] p = prg(0x0801, 5000);
    for (int i = 0; i < 9; i++) {
      hv.pokeMemory(0x8000 + i, (byte) (0x50 + i));   // what a C64 program had there
    }
    var mode = Mega65Launcher.runPrg(hv.target(), p,
        Mega65Launcher.Options.defaults().withMount("Data Disk.d81").withVideo(Video.PAL));
    assertEquals(MachineMode.C64, mode);
    assertArrayEquals(body(p), memory(0x0801, 5000));
    var start = started();
    assertEquals(MachineMode.C64, start.mode());
    assertEquals(0x0801 + 5000, start.end());
    assertTrue(start.run());
    assertEquals(1, start.video(), "PAL");
    assertEquals(List.of("Data Disk.d81"), hv.mounted());
    assertEquals(0, hv.detaches, "C64 mode keeps the other drive");
    assertArrayEquals(new byte[] {0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58},
        memory(label("c_cart_save"), 9), "$8000-$8008 saved for the cold start to give back");
  }

  @Test
  void mega65ProgramIsLoadedAndRunAfterAMega65Reset() throws Exception {
    byte[] p = prg(0x2001, 40_000);
    hv.pokeMemory(0x32007, (byte) 0x34);                // BASIC 65's handler
    hv.pokeMemory(0x32008, (byte) 0x12);
    assertEquals(MachineMode.MEGA65, Mega65Launcher.runPrg(hv.target(), p,
        Mega65Launcher.Options.defaults().withRun(false).withNetprint(false)));
    byte[] loaded = memory(0x2001, 40_000);
    int cart = 0x8004 - 0x2001;                         // the program covers the cartridge byte:
    assertEquals(0, loaded[cart], "cleared for the reset");   // the hook gives it back
    assertEquals(p[2 + cart], hv.peekMemory(0x20000 + label("h_cart_save")));
    loaded[cart] = p[2 + cart];
    assertArrayEquals(body(p), loaded);
    var start = started();
    assertEquals(MachineMode.MEGA65, start.mode());
    assertEquals(0x2001 + 40_000, start.end());
    assertFalse(start.run());
    assertEquals(List.of(), hv.mounted());
    assertEquals(1, hv.detaches, "MEGA65 mode: the images detached");
    assertEquals(List.of(0x34, 0x12), List.of(mem(0x20000 + label("h_irq_save")), mem(0x20000 + label("h_irq_save") + 1)));
    assertArrayEquals(memory(0x2001, 4), memory(0x20000 + label("h_prg_save"), 4), "saved: NEW clears them");
    assertEquals(0x20, mem(0xffd3030) & 0x20, "ROM at $C000 for the hook");

    // again before the hook ran: the handler's address saved then stays
    Mega65Launcher.reset(hv.target(), MachineMode.MEGA65, null, Video.UNCHANGED);
    assertEquals(List.of(0x34, 0x12), List.of(mem(0x20000 + label("h_irq_save")), mem(0x20000 + label("h_irq_save") + 1)));
    assertEquals(0, started().end(), "a plain reset keeps no program");
  }

  @Test
  void otherLoadAddressesNeedAJumpAndFailBeforeTouchingTheMachine() throws Exception {
    byte[] p = prg(0xc000, 100);
    hv.pokeMemory(0xffd3030, (byte) 0x64);              // as BASIC 65 leaves it: ROM at $C000
    var e = assertThrows(IllegalArgumentException.class,
        () -> Mega65Launcher.runPrg(hv.target(), p, Mega65Launcher.Options.defaults()));
    assertTrue(e.getMessage().contains("$C000"), e.getMessage());
    assertEquals(0, hv.triggers);

    assertNull(Mega65Launcher.runPrg(hv.target(), p,
        Mega65Launcher.Options.defaults().withJump(0xc000).withMount("TOOLS.D81")));
    assertArrayEquals(body(p), memory(0xc000, 100));
    var jump = started();
    assertNull(jump.mode());
    assertEquals(0xc000, jump.jump());
    assertEquals(0x04, mem(0xffd3030), "C65 ROM banks off, so the jump reaches RAM at $C000");
    assertEquals(List.of("TOOLS.D81"), hv.mounted());
    assertEquals(0, hv.detaches);
    assertThrows(IllegalArgumentException.class,
        () -> Mega65Launcher.Options.defaults().withJump(0xc000).withMount("x".repeat(64) + ".d81"));
    assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), prg(0xff00, 0x200),
        Mega65Launcher.Options.defaults()), "beyond $FFFF");
  }

  @Test
  void anImageTheHypervisorCantAttachStopsBeforeTheReset() throws Exception {
    hv.mountSucceeds = false;
    var e = assertThrows(IOException.class, () -> Mega65Launcher.reset(hv.target(), MachineMode.C64, "GONE.D81",
        Video.UNCHANGED));
    assertTrue(e.getMessage().contains("GONE.D81"), e.getMessage());
    assertEquals(0x2010, mem(HyppoSession.SHADOW + 8) | mem(HyppoSession.SHADOW + 9) << 8, "the program continues");
  }

  @Test
  void aRomOtherThanMega65sIsRefusedBeforeTheReset() throws Exception {
    RequireMega65RomTest.version(hv, "V911008");
    assertThrows(Mega65Launcher.NotMega65RomException.class,
        () -> Mega65Launcher.reset(hv.target(), MachineMode.MEGA65, null, Video.UNCHANGED));
    assertEquals(0, hv.detaches);
    assertEquals(0x2010, mem(HyppoSession.SHADOW + 8) | mem(HyppoSession.SHADOW + 9) << 8, "the program continues");
  }

  /** A ROM image of {@code version}, put on the card as MEGA65.ROM. */
  private byte[] romOnCard(String version) throws Exception {
    byte[] rom = new byte[RomInfo.SIZE];
    new java.util.Random(7).nextBytes(rom);
    System.arraycopy(version.getBytes(StandardCharsets.US_ASCII), 0, rom, 0x16, version.length());
    card.put(rom, "MEGA65.ROM");
    return rom;
  }

  private void romInRam(byte[] rom, boolean writable) {
    for (int i = 0; i < rom.length; i++) {
      hv.pokeMemory(0x20000 + i, rom[i]);
    }
    hv.pokeMemory(HyppoSession.FEATURE_ENABLES, (byte) (writable ? 0x2b : 0x2f));
  }

  /** The ROM in RAM without what a MEGA65-mode reset puts there (hook page, interrupt JMP). */
  private void assertRom(byte[] rom) {
    byte[] now = memory(0x20000, rom.length);
    byte[] then = rom.clone();
    for (byte[] b : List.of(now, then)) {
      java.util.Arrays.fill(b, 0xc700, 0xc800, (byte) 0);
      java.util.Arrays.fill(b, 0x12007, 0x12009, (byte) 0);
    }
    assertArrayEquals(then, now);
  }

  @Test
  void aRomOverwrittenByAProgramIsLoadedAgainBeforeTheReset() throws Exception {
    byte[] rom = romOnCard("V920423");
    var notes = new java.util.ArrayList<String>();
    HyppoSession.setNoticeHandler(notes::add);
    try {
      for (int at : new int[] {0x14000, 0}) {           // the header intact, then overwritten too
        byte[] broken = rom.clone();
        java.util.Arrays.fill(broken, at, at + 0x1000, (byte) 0);
        romInRam(broken, true);
        Mega65Launcher.reset(hv.target(), MachineMode.MEGA65, null, Video.UNCHANGED);
        assertEquals(MachineMode.MEGA65, started().mode());
        assertRom(rom);
        assertEquals(0x2f, mem(HyppoSession.FEATURE_ENABLES), "write protected again");
        assertArrayEquals(java.util.Arrays.copyOfRange(rom, 0x12007, 0x12009),
            memory(0x20000 + label("h_irq_save"), 2), "the hook saved the good ROM's handler");
      }
      assertEquals(2, notes.size(), notes.toString());
      assertTrue(notes.getFirst().contains("MEGA65 920423"), notes.toString());

      romInRam(rom, true);                              // writable, but as on the card
      Mega65Launcher.runPrg(hv.target(), prg(0x0801, 100), Mega65Launcher.Options.defaults());
      assertEquals(MachineMode.C64, started().mode());
      assertEquals(0x2f, mem(HyppoSession.FEATURE_ENABLES));
      assertEquals(2, notes.size(), "nothing to say");

      byte[] other = rom.clone();                       // another ROM (--rom=FILE), write protected
      other[0x14000] ^= 1;
      romInRam(other, false);
      Mega65Launcher.reset(hv.target(), MachineMode.C64, null, Video.UNCHANGED);
      assertRom(other);
      assertEquals(2, notes.size());
    } finally {
      HyppoSession.setNoticeHandler(m -> { });
    }
  }

  @Test
  void anOverwrittenRomWithoutAGoodOneOnTheCardMeansNoReset() throws Exception {
    hv.pokeMemory(HyppoSession.FEATURE_ENABLES, (byte) 0x2b);
    var e = assertThrows(IOException.class,
        () -> Mega65Launcher.reset(hv.target(), MachineMode.MEGA65, null, Video.UNCHANGED));
    assertTrue(e.getMessage().contains("press the reset button"), e.getMessage());
    romOnCard("V911008");
    assertThrows(Mega65Launcher.NotMega65RomException.class,
        () -> Mega65Launcher.reset(hv.target(), MachineMode.MEGA65, null, Video.UNCHANGED));
    assertEquals(0, hv.detaches);
    assertEquals(0x2010, mem(HyppoSession.SHADOW + 8) | mem(HyppoSession.SHADOW + 9) << 8, "the program continues");
  }

  @Test
  void machineCodeWithAModeStartsFromABasicLineAfterTheReset() throws Exception {
    byte[] p = prg(0xc000, 100);
    // C64 mode: the code at $C000, "0 SYS49152" at $0801, a C64 reset that RUNs it
    assertEquals(MachineMode.C64, Mega65Launcher.runPrg(hv.target(), p,
        Mega65Launcher.Options.defaults().withJump(0xc000).withMode(MachineMode.C64)));
    assertArrayEquals(body(p), memory(0xc000, 100));
    byte[] c64 = Mega65Launcher.starter(MachineMode.C64, 0xc000);
    assertEquals(List.of("0 SYS49152"), io.github.paw.m65fs.cbm.BasicLister.list(c64,
        io.github.paw.m65fs.cbm.BasicLister.Dialect.BASIC_2, io.github.paw.m65fs.cbm.Petscii.Charset.UPPER));
    assertArrayEquals(body(c64), memory(0x0801, c64.length - 2));
    var start = started();
    assertEquals(MachineMode.C64, start.mode(), "no jump: the BASIC line starts it");
    assertEquals(0x0801 + c64.length - 2, start.end());
    assertTrue(start.run());
    // MEGA65 mode: "0 BANK0:SYS40960" at $2001 (code below $C000: above it is ROM and I/O at SYS time)
    byte[] low = prg(0xa000, 100);
    byte[] m65 = Mega65Launcher.starter(MachineMode.MEGA65, 0xa000);
    assertEquals(List.of("0 BANK0:SYS40960"), io.github.paw.m65fs.cbm.BasicLister.list(m65,
        io.github.paw.m65fs.cbm.BasicLister.Dialect.BASIC_65, io.github.paw.m65fs.cbm.Petscii.Charset.UPPER));
    assertEquals(MachineMode.MEGA65, Mega65Launcher.runPrg(hv.target(), low,
        Mega65Launcher.Options.defaults().withJump(0xa000).withMode(MachineMode.MEGA65)));
    assertArrayEquals(body(m65), memory(0x2001, m65.length - 2));
    assertTrue(started().run());
    // code where the BASIC line goes: refused before anything is sent
    int triggers = hv.triggers;
    var e = assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), prg(0x0800, 50),
        Mega65Launcher.Options.defaults().withJump(0x0800).withMode(MachineMode.C64)));
    assertTrue(e.getMessage().contains("overlaps the BASIC line"), e.getMessage());
    var rom = assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), prg(0xc000, 50),
        Mega65Launcher.Options.defaults().withJump(0xc000).withMode(MachineMode.MEGA65)));
    assertTrue(rom.getMessage().contains("In MEGA65 mode $C000-$FFFF is ROM and I/O"), rom.getMessage());
    assertEquals(triggers, hv.triggers);
  }

  @Test
  void diskBootUploadsTheRightLoaderAndMounts() throws Exception {
    var c64 = new Mega65Launcher.Boot("Game Disk.D81", MachineMode.C64, Petscii.fromAscii("GAME"), 0x0801);
    Mega65Launcher.boot(hv.target(), c64, Video.UNCHANGED);
    byte[] loader = BootLoaders.c64(Petscii.fromAscii("GAME"));
    assertArrayEquals(body(loader), memory(0x0801, loader.length - 2));
    var start = started();
    assertEquals(MachineMode.C64, start.mode());
    assertEquals(List.of("Game Disk.D81"), hv.mounted());
    assertEquals(0x0801 + loader.length - 2, start.end());
    assertTrue(start.run());

    var m65 = new Mega65Launcher.Boot("DEMO.D81", MachineMode.MEGA65, Petscii.fromAscii("DEMO"), 0x2001);
    Mega65Launcher.boot(hv.target(), m65, Video.NTSC);
    byte[] basic = BootLoaders.mega65(Petscii.fromAscii("DEMO"), "DEMO.D81");
    assertArrayEquals(body(basic), memory(0x2001, basic.length - 2));
    var start65 = started();
    assertEquals(MachineMode.MEGA65, start65.mode());
    assertEquals(List.of("Game Disk.D81"), hv.mounted(), "MEGA65 mode: the loader attaches, not the reset");
    assertEquals(0x2001 + basic.length - 2, start65.end());
    assertTrue(start65.run());
    assertEquals(2, start65.video(), "NTSC");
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
    assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), null,
        options.withNetprint(false)));
    assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), null,
        Mega65Launcher.Options.defaults().withNetprint(false)), "no program needs the printer");
    assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), prg(0x0801, 10), options));
    assertThrows(IllegalArgumentException.class, () -> Mega65Launcher.runPrg(hv.target(), prg(0xc000, 10),
        options.withJump(0xc000)));
    // the simulated machine's address gives no printer, which types the keys: nothing is reset
    var e = assertThrows(IOException.class, () -> Mega65Launcher.runPrg(hv.target(), null, options));
    assertTrue(e.getMessage().startsWith("Can't type the keys"), e.getMessage());
    assertEquals(0, hv.detaches);
  }

  /** The printer as installed: its code, with CHROUT before it ({@code oldv}) saved. */
  private static byte[][] printerInMemory(int savedChrout) {
    NetPrint.Driver d = NetPrint.Driver.MEGA65;
    byte[] code = NetPrint.program(d, new byte[6], new byte[16], new byte[6], new byte[16]);
    byte[] memory = Arrays.copyOf(code, d.frame - d.load);
    memory[Mega65Launcher.OLDV_CHROUT] = (byte) savedChrout;
    memory[Mega65Launcher.OLDV_CHROUT + 1] = (byte) (savedChrout >> 8);
    return new byte[][] {code, memory};
  }

  @Test
  void printerBelowALaterWedgeIsKept() {
    byte[][] p = printerInMemory(0xf3db);
    assertTrue(Mega65Launcher.printerBelow(p[0], p[1], 0x1eb7));   // U13FAT32's stub goes on to it
  }

  @Test
  void printerLeftInMemoryAfterAResetIsInstalledAgain() {
    byte[][] p = printerInMemory(0xf3db);
    assertFalse(Mega65Launcher.printerBelow(p[0], p[1], 0xf3db));  // the KERNAL's vector again
  }

  @Test
  void aWedgeWithoutThePrinterGetsIt() {
    byte[][] p = printerInMemory(0xf3db);
    Arrays.fill(p[1], (byte) 0);                                   // no printer code at $1A00
    assertFalse(Mega65Launcher.printerBelow(p[0], p[1], 0x1eb7));
    p = printerInMemory(0x1eb7);                                   // its saved CHROUT is the vector
    assertFalse(Mega65Launcher.printerBelow(p[0], p[1], 0x1eb7));
  }
}
