package io.github.paw.m65fs.hyppo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

/**
 * A core slot of the MEGA65's flash, as its first 512 bytes (the header of the .cor file) tell.
 *
 * @param number the slot (0: the factory core)
 * @param state whether it holds a core; the other fields are empty or 0 unless {@link State#CORE}
 * @param name the core's name
 * @param version its version
 * @param model the hardware model it is for ($06: R6)
 * @param bootFlags what the slot is booted for at power-on (bit 7: by default, bits 0-2: C64, C128, MEGA65 cartridges)
 * @param length bytes of the slot used
 */
public record CoreSlot(int number, State state, String name, String version, int model, int bootFlags, long length) {

  /** {@code UNKNOWN}: neither erased nor a core. */
  public enum State { CORE, EMPTY, UNKNOWN }

  /** Bytes per slot (R3 to R6). */
  public static final int SIZE = 8 << 20;

  public static final int BOOT_DEFAULT = 0x80;
  public static final int BOOT_MEGA65_CARTRIDGE = 0x04;
  public static final int BOOT_C128_CARTRIDGE = 0x02;
  public static final int BOOT_C64_CARTRIDGE = 0x01;

  private static final byte[] MAGIC = "MEGA65BITSTREAM0".getBytes(StandardCharsets.US_ASCII);

  /** From the first 512 bytes of slot {@code number}. */
  public static CoreSlot of(int number, byte[] header) {
    if (!Arrays.equals(header, 0, MAGIC.length, MAGIC, 0, MAGIC.length)) {
      boolean erased = true;
      for (byte b : header) {
        erased &= b == (byte) 0xff;
      }
      return new CoreSlot(number, erased ? State.EMPTY : State.UNKNOWN, "", "", 0, 0, 0);
    }
    return new CoreSlot(number, State.CORE, text(header, 0x10), text(header, 0x30), header[0x70] & 0xff,
        header[0x7c] & 0xff, ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(0x80) & 0xffffffffL);
  }

  /**
   * The slots with the flags that count when the MEGA65 boots: each only in the first slot that
   * has it, and the default in slot {@code fallback} if no slot has that.
   */
  static List<CoreSlot> withEffectiveFlags(List<CoreSlot> slots, int fallback) {
    boolean flagged = slots.stream().anyMatch(s -> (s.bootFlags & BOOT_DEFAULT) != 0);
    var out = new ArrayList<CoreSlot>();
    int taken = 0;
    for (CoreSlot s : slots) {
      int flags = s.bootFlags & ~taken;
      taken |= flags;
      if (!flagged && s.number == fallback) {
        flags |= BOOT_DEFAULT;
      }
      out.add(new CoreSlot(s.number, s.state, s.name, s.version, s.model, flags, s.length));
    }
    return out;
  }

  /**
   * Checks that {@code file} is a complete .cor file for hardware {@code model}.
   *
   * @throws IOException saying what is wrong with it
   */
  static CoreSlot check(byte[] file, int model) throws IOException {
    CoreSlot c = file.length < 4096 ? null : of(0, file);
    if (c == null || c.state != State.CORE) {
      throw new IOException("not a core file (.cor)");
    }
    if (c.model != model) {
      throw new IOException(String.format("the core is for another model ($%02x, this MEGA65 is $%02x)", c.model, model));
    }
    if (c.length < 4096 || c.length > SIZE || c.length > file.length) {
      throw new IOException("the core's length (" + c.length + " bytes) doesn't fit the file or a slot");
    }
    // the CRC was taken with $F0 in its own place
    byte[] b = Arrays.copyOf(file, (int) c.length);
    int stored = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).getInt(0x84);
    Arrays.fill(b, 0x84, 0x88, (byte) 0xf0);
    var crc = new CRC32();
    crc.update(b);
    if ((int) crc.getValue() != stored) {
      throw new IOException("the core file is damaged (wrong CRC)");
    }
    return c;
  }

  /** 32 characters, padded with spaces or zeros; anything unprintable as '?'. */
  private static String text(byte[] header, int at) {
    int end = at;
    while (end < at + 32 && header[end] != 0) {
      end++;
    }
    return new String(header, at, end - at, StandardCharsets.US_ASCII).replaceAll("[^ -~]", "?").strip();
  }
}
