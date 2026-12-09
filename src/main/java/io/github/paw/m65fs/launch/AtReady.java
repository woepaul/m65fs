package io.github.paw.m65fs.launch;

import io.github.paw.m65fs.etherload.Etherload;
import java.io.IOException;
import java.util.Arrays;

/**
 * Running a program without a reset: when BASIC waits at READY (direct mode, no keys pending),
 * the paused MEGA65 gets the program in memory, BASIC's end-of-program pointer and RUN in its
 * keyboard buffer, as {@code start.a}'s hooks do after a reset; then it continues. Mounts, the
 * working directory, the ROM and the screen stay as they are.
 *
 * <p>The mode follows the paused registers: BASIC 65 runs with a MAP, C64 mode without one.
 * READY in MEGA65 mode: BASIC 65's line number $FFFF (direct mode, set by its main loop before
 * it reads a line), the editor waiting for a key (cursor on), no keys pending, not in quote or
 * insert mode. READY in C64 mode: C64 BASIC has no direct-mode flag at READY, so the stack
 * tells: {@code INLIN}'s return address ($A564) on top of the main loop's ($A485); a running
 * program's INPUT comes from elsewhere. The C64 part of the MEGA65 ROMs is the stock KERNAL and
 * BASIC. Addresses checked on ROMs 920422 and 920423 (R6).
 */
public final class AtReady {

  /** Memory of the paused MEGA65 (28-bit addresses). */
  public interface Memory {
    byte[] peek(int address, int count) throws IOException;

    void poke(int address, byte[] data) throws IOException;
  }

  // MEGA65 mode (BASIC 65 and its editor; base page 0)
  static final int M65_CURLIN = 0x39;
  static final int M65_RUNMOD = 0x7e;
  static final int M65_BLNSW = 0x1120;
  static final int M65_NDX = 0xd0;      // and kyndx at $D1
  static final int M65_QTSW = 0xf4;     // and insrt at $F5
  static final int M65_CRSW = 0xd6;
  static final int M65_TEXT_TOP = 0x82;
  static final int M65_KEYD = 0x2b0;

  // C64 mode (C64 KERNAL and BASIC 2)
  static final int C64_CRSW = 0xd0;
  static final int C64_QTSW = 0xd4;
  static final int C64_INSRT = 0xd8;
  static final int C64_NDX = 0xc6;
  static final int C64_VARTAB = 0x2d;   // then ARYTAB, STREND
  static final int C64_KEYD = 0x277;
  /** On the stack at READY: INLIN's JSR $E112 (returns to $A564+1) above the main loop's JSR $A560 ($A485+1). */
  static final byte[] C64_READY_STACK = {0x64, (byte) 0xa5, (byte) 0x85, (byte) 0xa4};

  private static final byte[] RUN = {'R', 'U', 'N', 13};
  /** BASIC 65's keyboard buffer holds 10 keys. */
  static final int KEYBOARD_BUFFER = 10;

  // the paused registers (the hypervisor's shadow of $D640-$D652)
  private static final int REG_B = 4;
  private static final int REG_SPL = 5;
  private static final int REG_SPH = 6;
  private static final int REG_MAP = 10;   // MAPLO, MAPHI: 4 bytes

  private AtReady() {}

  /** BASIC doesn't wait at READY (or not in the mode needed): a run needs a reset. */
  public static final class NeedsResetException extends IOException {
    public NeedsResetException(String message) {
      super(message);
    }
  }

  /**
   * The mode in which BASIC waits at READY.
   *
   * @param regs the paused program's registers ({@code HyppoSession.programRegisters()})
   * @throws NeedsResetException if BASIC doesn't wait at READY
   */
  public static MachineMode mode(byte[] regs, Memory m) throws IOException {
    boolean mapped = false;
    for (int i = REG_MAP; i < REG_MAP + 4; i++) {
      mapped |= regs[i] != 0;
    }
    return mapped ? mega65(regs, m) : c64(regs, m);
  }

  private static MachineMode mega65(byte[] regs, Memory m) throws IOException {
    if (regs[REG_B] != 0) {
      throw notReady("MEGA65 mode, base page moved: a program runs");
    }
    byte[] zp = m.peek(0, 0x100);
    if ((zp[M65_CURLIN] & 0xff) != 0xff || (zp[M65_CURLIN + 1] & 0xff) != 0xff || (zp[M65_RUNMOD] & 0x80) != 0) {
      throw notReady("MEGA65 mode: a program runs");
    }
    if (m.peek(M65_BLNSW, 1)[0] != 0) {
      throw notReady("MEGA65 mode: BASIC doesn't wait for a key");
    }
    if (zp[M65_NDX] != 0 || zp[M65_NDX + 1] != 0) {
      throw notReady("MEGA65 mode: keys are waiting in the keyboard buffer");
    }
    if ((zp[M65_QTSW] & 0x80) != 0 || zp[M65_QTSW + 1] != 0 || zp[M65_CRSW] != 0) {
      throw notReady("MEGA65 mode: the editor is in quote or insert mode");
    }
    return MachineMode.MEGA65;
  }

  private static MachineMode c64(byte[] regs, Memory m) throws IOException {
    int sp = regs[REG_SPL] & 0xff;
    if (regs[REG_SPH] != 1 || regs[REG_B] != 0 || sp >= 0xfc) {
      throw notReady("C64 mode: a program runs");
    }
    byte[] stack = m.peek(0x100 + sp + 1, 0xff - sp);
    if (!contains(stack, C64_READY_STACK)) {
      throw notReady("C64 mode: a program runs");
    }
    byte[] zp = m.peek(0, 0x100);
    if (zp[C64_NDX] != 0) {
      throw notReady("C64 mode: keys are waiting in the keyboard buffer");
    }
    if (zp[C64_QTSW] != 0 || zp[C64_INSRT] != 0 || zp[C64_CRSW] != 0) {
      throw notReady("C64 mode: the editor is in quote or insert mode");
    }
    return MachineMode.C64;
  }

  private static NeedsResetException notReady(String why) {
    return new NeedsResetException("The MEGA65 doesn't wait at READY (" + why + ")");
  }

  /**
   * Loads {@code prg} (at $2001 in MEGA65 mode, $0801 in C64 mode) as LOAD does, setting
   * BASIC's end-of-program pointer, and with {@code run} types RUN.
   */
  public static void load(MachineMode mode, byte[] prg, boolean run, Memory m) throws IOException {
    int at = Etherload.loadAddress(prg);
    int want = mode == MachineMode.C64 ? Etherload.BASIC_START : Etherload.BASIC65_START;
    if (at != want) {
      throw new IllegalArgumentException(String.format("A %s mode program loads at $%04X, not $%04X", mode, want, at));
    }
    byte[] body = Arrays.copyOfRange(prg, 2, prg.length);
    m.poke(at, body);
    int end = at + body.length;
    byte lo = (byte) end;
    byte hi = (byte) (end >> 8);
    if (mode == MachineMode.C64) {
      m.poke(C64_VARTAB, new byte[] {lo, hi, lo, hi, lo, hi});
    } else {
      m.poke(M65_TEXT_TOP, new byte[] {lo, hi});
    }
    if (run) {
      m.poke(mode == MachineMode.C64 ? C64_KEYD : M65_KEYD, RUN);
      m.poke(mode == MachineMode.C64 ? C64_NDX : M65_NDX, new byte[] {(byte) RUN.length});
    }
  }

  /**
   * MEGA65 mode: when the keyboard buffer is empty, puts up to 10 of {@code keys} from
   * {@code from} into it, as if they were typed ahead (as the screen mirror's interrupt does for
   * {@code m65.run -i} after a reset). Whatever reads the keyboard gets them: the editor, or a
   * program's GET and INPUT.
   *
   * @return the index of the first key not handed over yet
   */
  public static int feed(byte[] keys, int from, Memory m) throws IOException {
    if (from >= keys.length || m.peek(M65_NDX, 1)[0] != 0) {
      return from;
    }
    int n = Math.min(KEYBOARD_BUFFER, keys.length - from);
    m.poke(M65_KEYD, Arrays.copyOfRange(keys, from, from + n));
    m.poke(M65_NDX, new byte[] {(byte) n});
    return from + n;
  }

  /** Checks that BASIC waits at READY in {@code mode}. */
  public static void require(MachineMode mode, byte[] regs, Memory m) throws IOException {
    MachineMode at = mode(regs, m);
    if (at != mode) {
      throw new NeedsResetException("The MEGA65 waits at READY in " + at + " mode, not in " + mode + " mode");
    }
  }

  private static boolean contains(byte[] hay, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= hay.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (hay[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }
}
