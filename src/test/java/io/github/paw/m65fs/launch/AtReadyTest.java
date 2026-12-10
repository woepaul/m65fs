package io.github.paw.m65fs.launch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class AtReadyTest {

  /** 128 KB of memory, as the paused MEGA65 shows it. */
  static final class Ram implements AtReady.Memory {
    final byte[] b = new byte[0x20000];

    @Override
    public byte[] peek(int address, int count) {
      return Arrays.copyOfRange(b, address, address + count);
    }

    @Override
    public void poke(int address, byte[] data) {
      System.arraycopy(data, 0, b, address, data.length);
    }
  }

  /** Registers at READY in MEGA65 mode, as read on an R6 (920423): BASIC 65's MAP. */
  static byte[] mega65Regs() {
    return new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0x81, 0x14, 0, (byte) 0xf0, 1, 0x23, 1, (byte) 0xe2,
        (byte) 0xe3, 0, (byte) 0xb3, 0, 0, 0, (byte) 0xff, (byte) 0x85, 3};
  }

  /** Registers at READY in C64 mode, as read on an R6: no MAP, SP $F3. */
  static byte[] c64Regs() {
    return new byte[] {0, 0, 0x0a, (byte) 0xa0, 0, (byte) 0xf3, 1, 0x22, (byte) 0xcd, (byte) 0xe5, 0, 0, 0, 0, 0, 0,
        0x2f, 7, 0};
  }

  static Ram mega65AtReady() {
    Ram m = new Ram();
    m.b[AtReady.M65_CURLIN] = (byte) 0xff;
    m.b[AtReady.M65_CURLIN + 1] = (byte) 0xff;
    return m;
  }

  /** The stack at READY in C64 mode, as read on an R6 ($01F4-$01FF). */
  static Ram c64AtReady() {
    Ram m = new Ram();
    byte[] stack = {0, 0x0a, 0x14, (byte) 0xe1, 0x64, (byte) 0xa5, (byte) 0x85, (byte) 0xa4, 0x79, (byte) 0xa6,
        (byte) 0xa9, 0x03};
    System.arraycopy(stack, 0, m.b, 0x1f4, stack.length);
    return m;
  }

  @Test
  void tellsTheModeAtReady() throws Exception {
    assertEquals(MachineMode.MEGA65, AtReady.mode(mega65Regs(), mega65AtReady()));
    assertEquals(MachineMode.C64, AtReady.mode(c64Regs(), c64AtReady()));
  }

  @Test
  void mega65ModeNeedsDirectModeAndAnIdleEditor() {
    Ram running = mega65AtReady();
    running.b[AtReady.M65_CURLIN] = 10;                        // line 10 runs
    running.b[AtReady.M65_CURLIN + 1] = 0;
    var e = assertThrows(AtReady.NeedsResetException.class, () -> AtReady.mode(mega65Regs(), running));
    assertTrue(e.getMessage().contains("a program runs"), e.getMessage());

    Ram noCursor = mega65AtReady();
    noCursor.b[AtReady.M65_BLNSW] = 0x10;                      // no key awaited
    assertThrows(AtReady.NeedsResetException.class, () -> AtReady.mode(mega65Regs(), noCursor));

    Ram keys = mega65AtReady();
    keys.b[AtReady.M65_NDX] = 2;
    e = assertThrows(AtReady.NeedsResetException.class, () -> AtReady.mode(mega65Regs(), keys));
    assertTrue(e.getMessage().contains("keyboard buffer"), e.getMessage());

    Ram quote = mega65AtReady();
    quote.b[AtReady.M65_QTSW] = (byte) 0x80;
    assertThrows(AtReady.NeedsResetException.class, () -> AtReady.mode(mega65Regs(), quote));
  }

  @Test
  void c64ModeNeedsBasicsMainLoopOnTheStack() {
    Ram input = new Ram();                                     // INLIN, but called from elsewhere (INPUT)
    input.b[0x1f8] = 0x64;
    input.b[0x1f9] = (byte) 0xa5;
    input.b[0x1fa] = (byte) 0xfe;
    input.b[0x1fb] = (byte) 0xab;
    var e = assertThrows(AtReady.NeedsResetException.class, () -> AtReady.mode(c64Regs(), input));
    assertTrue(e.getMessage().contains("C64 mode: a program runs"), e.getMessage());

    Ram keys = c64AtReady();
    keys.b[AtReady.C64_NDX] = 1;
    assertThrows(AtReady.NeedsResetException.class, () -> AtReady.mode(c64Regs(), keys));
  }

  @Test
  void feedsTenKeysWheneverTheBufferIsEmpty() throws Exception {
    byte[] keys = "PRINT 1+2\rLIST\r".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    Ram m = mega65AtReady();
    int from = AtReady.feed(keys, 0, m);
    assertEquals(10, from);
    assertEquals(10, m.b[AtReady.M65_NDX]);
    assertArrayEquals(Arrays.copyOf(keys, 10), m.peek(AtReady.M65_KEYD, 10));
    assertEquals(10, AtReady.feed(keys, from, m));             // not read yet: nothing more
    m.b[AtReady.M65_NDX] = 0;                                  // BASIC read them
    assertEquals(keys.length, AtReady.feed(keys, from, m));
    assertEquals(keys.length - 10, m.b[AtReady.M65_NDX]);
    assertArrayEquals(Arrays.copyOfRange(keys, 10, keys.length), m.peek(AtReady.M65_KEYD, keys.length - 10));
    m.b[AtReady.M65_NDX] = 0;
    assertEquals(keys.length, AtReady.feed(keys, keys.length, m));   // all handed over
    assertEquals(0, m.b[AtReady.M65_NDX]);
  }

  @Test
  void feedsTheC64KernalsKeyboardBufferInC64Mode() throws Exception {
    byte[] keys = "PRINT 1+2\r".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    Ram m = c64AtReady();
    assertEquals(10, AtReady.feed(MachineMode.C64, keys, 0, m));
    assertEquals(10, m.b[AtReady.C64_NDX]);
    assertArrayEquals(Arrays.copyOf(keys, 10), m.peek(AtReady.C64_KEYD, 10));
    assertEquals(0, m.b[AtReady.M65_NDX]);
    assertEquals(MachineMode.C64, AtReady.probableMode(c64Regs()));
  }

  @Test
  void callsOnceAndContinuesWhereItWas() throws Exception {
    byte[] regs = c64Regs();                                   // SP $F3, PC $E5CD, P $22, no MAP
    Ram m = c64AtReady();
    byte[] window = {0x44, (byte) 0xc0, 0, 0};
    byte[] r = AtReady.call(regs, m, 0x4000, window);
    assertEquals((byte) 0xee, r[5]);                           // SP: 5 bytes pushed
    assertEquals(0x00, r[8]);                                  // PC: the entry
    assertEquals(0x40, r[9]);
    assertEquals(0x26, r[7]);                                  // P: interrupts off
    assertArrayEquals(window, Arrays.copyOfRange(r, 10, 14));
    int at = 0x100 + 0xf3 - 5 - AtReady.CALL_STACK - 22;       // the snippet, below the frame
    int ret = at - 1;
    // RTS pulls the snippet's address - 1; RTI then P and the old PC
    assertArrayEquals(new byte[] {(byte) ret, (byte) (ret >> 8), 0x22, (byte) 0xcd, (byte) 0xe5}, m.peek(0x1ef, 5));
    assertArrayEquals(new byte[] {
        (byte) 0xa9, 0, (byte) 0xa2, 0, (byte) 0xa0, 0, (byte) 0xa3, 0, 0x5c, (byte) 0xea,   // MAP as it was
        (byte) 0xa9, 0, 0x5b,                                                                // B
        (byte) 0xa2, 0, (byte) 0xa0, 0x0a, (byte) 0xa3, (byte) 0xa0, (byte) 0xa9, 0,          // X Y Z A
        0x40}, m.peek(at, 22));                                                              // RTI
    byte[] noMap = AtReady.call(mega65Regs(), mega65AtReady(), 0x1a00, null);
    assertArrayEquals(Arrays.copyOfRange(mega65Regs(), 10, 14), Arrays.copyOfRange(noMap, 10, 14));
    byte[] full = c64Regs();
    full[5] = 0x50;                                            // too little stack left
    assertThrows(AtReady.NeedsResetException.class, () -> AtReady.call(full, m, 0x4000, null));
  }

  @Test
  void requireRefusesTheOtherMode() {
    var e = assertThrows(AtReady.NeedsResetException.class,
        () -> AtReady.require(MachineMode.MEGA65, c64Regs(), c64AtReady()));
    assertEquals("The MEGA65 waits at READY in C64 mode, not in MEGA65 mode", e.getMessage());
  }

  @Test
  void loadsAndTypesRunAsTheResetHookDoes() throws Exception {
    byte[] prg = {0x01, 0x20, 0x0b, 0x20, 0x0a, 0x00, (byte) 0x99, '"', 'H', 'I', '"', 0, 0, 0};
    Ram m = mega65AtReady();
    AtReady.load(MachineMode.MEGA65, prg, true, m);
    assertArrayEquals(Arrays.copyOfRange(prg, 2, prg.length), m.peek(0x2001, prg.length - 2));
    assertArrayEquals(new byte[] {0x0d, 0x20}, m.peek(AtReady.M65_TEXT_TOP, 2));   // end $200D
    assertArrayEquals(new byte[] {'R', 'U', 'N', 13}, m.peek(AtReady.M65_KEYD, 4));
    assertEquals(4, m.b[AtReady.M65_NDX]);

    byte[] prg64 = {0x01, 0x08, 0x0b, 0x08, 0x0a, 0x00, (byte) 0x99, '"', 'H', 'I', '"', 0, 0, 0};
    Ram c = c64AtReady();
    AtReady.load(MachineMode.C64, prg64, false, c);
    assertArrayEquals(new byte[] {0x0d, 0x08, 0x0d, 0x08, 0x0d, 0x08}, c.peek(AtReady.C64_VARTAB, 6));
    assertEquals(0, c.b[AtReady.C64_NDX]);                    // --no-run: nothing typed

    assertThrows(IllegalArgumentException.class, () -> AtReady.load(MachineMode.C64, prg, true, c));
  }
}
