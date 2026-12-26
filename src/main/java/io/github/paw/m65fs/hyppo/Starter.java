package io.github.paw.m65fs.hyppo;

import io.github.paw.m65fs.block.BlockDevice;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Resets the MEGA65 into MEGA65 or C64 mode, or jumps to a program, at the end of a session:
 * puts the pieces of {@code src/main/asm/hyppo/start.a} into place with pokes, points the
 * program's registers at its trampoline in page 3 and closes the session, so that the CPU
 * leaves hypervisor mode there. Everything else a start needs (disk images, the program, the
 * network printer) the caller does before, in the same session, with its own requests; each is
 * answered when done, so the MEGA65 is idle when the session ends.
 *
 * <p>The hook into BASIC 65's interrupt handler goes into the ROM in RAM ($2C700, a page only
 * MEGA65 ROMs leave free); DMA in hypervisor mode writes it in spite of the ROM's write
 * protection. The hook gives the page and the handler's address back at the first interrupt.
 */
public final class Starter {

  /** A reset into MEGA65 mode. */
  public static final int MEGA65 = 0;
  /** A reset into C64 mode. */
  public static final int C64 = 1;

  /** Flag: type RUN after the reset (with a program). */
  public static final int FLAG_RUN = 0x01;
  /** Flag: call the network printer's install routine after the reset (loaded before). */
  public static final int FLAG_NETPRINT = 0x04;

  /** Video: unchanged, PAL, NTSC. */
  public static final int VIDEO_UNCHANGED = 0;
  public static final int VIDEO_PAL = 1;
  public static final int VIDEO_NTSC = 2;

  private static final Blob B = Blob.START;
  private static final int ROM = 0x20000;
  private static final int BASIC65_IRQ_VECTOR = 0x32007;   // the operand of the JMP at $32006
  private static final int IO = 0xffd3000;

  /** HYPPO's current task (process_descriptor.asm): $FF while the freeze menu runs. */
  private static final int TASK_ID = 0xfffbd00;
  /** The configuration's sector on the card, and in it the options for $D054 (syspart.asm). */
  private static final int CONFIG_SECTOR = 1;
  private static final int CONFIG_D054 = 0x21;
  private static final int D054_OPTIONS = 0x28;            // CRT emulation, horizontal filter

  private Starter() {}

  /**
   * Resets into {@code mode} ({@link #MEGA65}, {@link #C64}) and ends the session.
   *
   * @param flags {@link #FLAG_RUN}, {@link #FLAG_NETPRINT}
   * @param video {@link #VIDEO_UNCHANGED}, {@link #VIDEO_PAL}, {@link #VIDEO_NTSC}
   * @param programEnd the end address of a BASIC program loaded before (kept across the reset:
   *     $2001 in MEGA65 mode, $0801 in C64 mode), 0 for none
   */
  public static void reset(HyppoSession s, int mode, int flags, int video, int programEnd) throws IOException {
    if (mode != MEGA65 && mode != C64) {
      throw new IllegalArgumentException("mode " + mode);
    }
    byte[] params = {(byte) flags, (byte) video, 0, (byte) programEnd, (byte) (programEnd >> 8)};
    resetRegisters(s, video);
    resetHyppo(s);
    byte[] code = B.code();
    int trampAt = B.label("tramp");
    int trampImage = B.label("tramp_image");
    if (mode == MEGA65) {
      int hookAt = B.label("h_params");                    // the hook's first byte
      byte[] hook = Arrays.copyOfRange(code, B.label("hook_image"), B.label("hook_end"));
      System.arraycopy(params, 0, hook, 0, params.length);
      System.arraycopy(s.peek(0x2001, 4), 0, hook, B.label("h_prg_save") - hookAt, 4);  // (NEW clears them)
      hook[B.label("h_cart_save") - hookAt] = s.peek(0x8004, 1)[0];
      int entry = B.label("hook");
      byte[] handler = s.peek(BASIC65_IRQ_VECTOR, 4);
      if ((handler[0] & 0xff) != (entry & 0xff) || (handler[1] & 0xff) != entry >> 8) {
        // (else an earlier hook never ran: the address saved then is still the right one)
        s.poke(ROM + B.label("h_irq_save"), handler);
      }
      s.poke(ROM + hookAt, hook);
      s.poke(0x8004, new byte[] {0});                       // no cartridge signature during the reset
      s.poke(BASIC65_IRQ_VECTOR, new byte[] {(byte) entry, (byte) (entry >> 8)});
      s.poke(trampAt, Arrays.copyOfRange(code, trampImage, trampImage + B.label("tramp_end") - trampAt));
      byte[] d030 = s.peek(IO + 0x30, 1);
      s.poke(IO + 0x30, new byte[] {(byte) (d030[0] | 0x20)});   // ROM at $C000: where BASIC 65 finds the hook
    } else {
      byte[] low = Arrays.copyOfRange(code, trampImage, B.label("c64_end"));
      System.arraycopy(params, 0, low, B.label("c_params") - trampAt, params.length);
      System.arraycopy(s.peek(0x8000, 9), 0, low, B.label("c_cart_save") - trampAt, 9);
      low[B.label("tramp_jmp") + 1 - trampAt] = (byte) 0xf6;   // JMP ($FFF6): the ROM's C64 mode reset
      s.poke(trampAt, low);
      int sig = B.label("signature");
      s.poke(0x8000, Arrays.copyOfRange(code, sig, sig + 9));   // CBM80: the KERNAL's reset calls c64_cold
      s.poke(IO + 0x6a, new byte[] {0});   // character set bank 0: the C64 KERNAL sets the character set
                                           // through $D018, which leaves the VIC-IV's bank byte alone
    }
    continueAt(s, trampAt);
  }

  /** Jumps to {@code address} (no reset, the KERNAL not initialised) and ends the session. */
  public static void jump(HyppoSession s, int address) throws IOException {
    if (address < 0 || address > 0xffff) {
      throw new IllegalArgumentException("Jump address must be $0000-$FFFF");
    }
    int trampAt = B.label("tramp");
    int trampImage = B.label("tramp_image");
    byte[] tramp = Arrays.copyOfRange(B.code(), trampImage, trampImage + B.label("tramp_end") - trampAt);
    int jmp = B.label("tramp_jmp") - trampAt;
    tramp[jmp] = 0x4c;                                       // JMP abs
    tramp[jmp + 1] = (byte) address;
    tramp[jmp + 2] = (byte) (address >> 8);
    s.poke(trampAt, tramp);
    // C65 ROM banks off ($D030 bits 3-7: ROM at $8000, $A000, $C000, character ROM at $9000,
    // ROM at $E000): BASIC 65 keeps ROM over $C000, so a jump there would run ROM code
    byte[] d030 = s.peek(IO + 0x30, 1);
    s.poke(IO + 0x30, new byte[] {(byte) (d030[0] & 0x07)});
    continueAt(s, trampAt);
  }

  /** Things the ROMs don't reset, which a program may have changed; and PAL or NTSC. */
  private static void resetRegisters(HyppoSession s, int video) throws IOException {
    s.poke(IO + 0x70, new byte[] {(byte) 0xff});            // palette bank selections
    s.poke(IO + 0x76, new byte[] {0});                       // SPRENV400
    byte[] d07a = s.peek(IO + 0x7a, 1);
    s.poke(IO + 0x7a, new byte[] {(byte) (d07a[0] & ~0x20)});   // NOBUGCOMPAT
    if (video != VIDEO_UNCHANGED) {
      byte[] d06f = s.peek(IO + 0x6f, 1);                    // bit 7: NTSC
      s.poke(IO + 0x6f, new byte[] {(byte) (video == VIDEO_NTSC ? d06f[0] | 0x80 : d06f[0] & 0x7f)});
    }
  }

  /**
   * What HYPPO does when the machine starts, but nothing on this way. Out of the freeze menu, HYPPO
   * would go on thinking that it runs, and ignore a long press of RESTORE; and the CRT emulation
   * would stay as the last program left it, not as it is configured.
   */
  private static void resetHyppo(HyppoSession s) throws IOException {
    if ((s.peek(TASK_ID, 1)[0] & 0xff) == 0xff) {
      s.poke(TASK_ID, new byte[] {0});
    }
    ByteBuffer config = ByteBuffer.allocate(BlockDevice.SECTOR_SIZE);
    s.readSectors(CONFIG_SECTOR, config);
    if (config.get(0) == 1 && config.get(1) == 1) {        // the version HYPPO knows
      int d054 = s.peek(IO + 0x54, 1)[0] & ~D054_OPTIONS;
      s.poke(IO + 0x54, new byte[] {(byte) (d054 | config.get(CONFIG_D054) & D054_OPTIONS)});
    }
  }

  /** Ends the session into {@code pc}: no MAP, 8-bit stack, interrupts off, ROMs and I/O visible. */
  private static void continueAt(HyppoSession s, int pc) throws IOException {
    byte[] regs = s.programRegisters();
    Arrays.fill(regs, 0, 5, (byte) 0);                       // A, X, Y, Z, B
    regs[5] = (byte) 0xff;                                   // SP $01FF
    regs[6] = 0x01;
    regs[7] = 0x24;                                          // P: E (8-bit stack), I
    regs[8] = (byte) pc;
    regs[9] = (byte) (pc >> 8);
    Arrays.fill(regs, 0x0a, 0x10, (byte) 0);                 // no MAP
    regs[0x10] = 0x3f;                                       // CPU port $00/$01
    regs[0x11] = 0x3f;
    s.setProgramRegisters(regs);
    s.close();
  }
}
