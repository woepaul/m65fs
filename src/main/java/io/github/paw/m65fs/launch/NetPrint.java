package io.github.paw.m65fs.launch;

import io.github.paw.m65fs.transport.Target;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Objects;
import java.util.Optional;

/**
 * The network printer: a printer on device 4 whose output goes to this computer as UDP datagrams
 * ({@code OPEN 4,4:CMD 4} or {@code PRINT#4}; {@code OPEN 4,4,1} also on the screen), shown by
 * {@code m65.tail}. {@code m65.run} loads it before the reset; the reset ({@code Starter}) installs it after
 * the reset ({@code Starter.FLAG_NETPRINT}). One driver per mode ({@link Driver}).
 *
 * <p>The MEGA65 sends the datagrams without asking anyone (it doesn't answer neighbor
 * solicitations while a program runs), so the frame header is built here: this computer's MAC and
 * link-local address on the target's interface, the MEGA65's from its address (EUI-64).
 *
 * <p>Datagram payload: {@code "mprt"}, a sequence number (16 bits, big-endian, from 0 after each
 * install) and the PETSCII bytes as printed (a line with its RETURN, or up to 176 bytes).
 */
public final class NetPrint {

  /** The UDP port m65.tail listens on (the MEGA65 sends from {@link Target#MEGA65_PORT}). */
  public static final int PORT = 4511;

  /** Payload magic. */
  public static final byte[] MAGIC = {'m', 'p', 'r', 't'};

  /**
   * Payload magic of a signal (version 5, while m65.cmd captures): one byte after the sequence
   * number (which counts these too), {@link #BUSY} or {@link #WAITING}.
   */
  public static final byte[] SIGNAL_MAGIC = {'m', 'p', 'r', 's'};

  /**
   * Signal: OPEN, LOAD or SAVE to a device on the serial bus, before its first byte; until
   * {@link #WAITING}, m65.cmd doesn't trap into the hypervisor (the CPU stops for a moment, and
   * in an IEC transfer the drive doesn't wait: drive and MEGA65 hang).
   */
  public static final int BUSY = 'b';

  /** Signal: BASIC reads a new line from the keyboard (READY, or INPUT). */
  public static final int WAITING = 'w';

  /** Payload bytes before the text: magic and sequence number. */
  public static final int HEADER = 6;

  /**
   * MEGA65 driver: bit 7 set, what goes to the screen is sent as well (m65.cmd sets it while a
   * command runs; RUN closes files but leaves the driver's CHROUT hook alone).
   */
  public static final int CAPTURE = 0x1e24;

  /**
   * MEGA65 driver (version 3): the text colour last sent while capturing; a different one at the
   * next character goes first as its colour code (LIST highlights by setting the colour directly).
   * m65.cmd sets it to the current colour ({@link #TEXT_COLOUR}) when it starts capturing.
   */
  public static final int LAST_COLOUR = 0x1e25;

  /** The BASIC 65 editor's text colour (b65.src {@code _color}). */
  public static final int TEXT_COLOUR = 0xf1;

  /** MEGA65 driver: "np", version, 0 at the end of its code, since the version with {@link #CAPTURE}. */
  public static final int VERSION_MARK = 0x1cfc;

  /** Whether {@code mark} (4 bytes at {@link #VERSION_MARK}) is that of a driver with {@link #CAPTURE}. */
  public static boolean canCapture(byte[] mark) {
    return mark.length == 4 && mark[0] == 'n' && mark[1] == 'p' && (mark[2] & 0xff) >= 2;
  }

  /**
   * Whether the printer with this version mark sends what it collected before BASIC reads a key
   * (version 4): a question without RETURN (INPUT's) shows at once.
   */
  public static boolean sendsQuestions(byte[] mark) {
    return canCapture(mark) && (mark[2] & 0xff) >= 4;
  }

  /** Whether the printer with this version mark sends {@link #BUSY} and {@link #WAITING} (version 5). */
  public static boolean signals(byte[] mark) {
    return canCapture(mark) && (mark[2] & 0xff) >= 5;
  }

  /** The frame header m65fs writes into a driver (Ethernet, IPv6, UDP up to the ports). */
  public static final int FRAME_HEADER = 58;

  /**
   * A driver: its program file, the address it is assembled for, where its frame header is, and
   * where it goes in memory.
   */
  public enum Driver {
    /** BASIC 65 ({@code src/main/asm/netprint.a}): at $1A00 in bank 0. */
    MEGA65("netprint.prg", 0x1a00, 0x1d00, 0x1a00, CAPTURE, 0x1e26),
    /**
     * C64 mode ({@code src/main/asm/netprint64.a}): at $50000 (bank 5: bank 1 holds the internal DOS's
     * state, which the GO64 KERNAL uses), out of the C64's reach; run through
     * a MAP window at $4000, with a stub at $02A7.
     */
    C64("netprint64.prg", 0x4000, 0x4400, 0x50000, 0x5052c, 0x50537);

    final String resource;
    final int load;
    final int frame;
    /** Where the driver goes (28-bit address). */
    public final int address;
    /** Its screen capture flag (28-bit address): bit 7 set, what goes to the screen is sent as well. */
    public final int capture;
    /**
     * The signal it sent last (28-bit address; version 5): it sends one only when it differs,
     * so m65.cmd clears it when it starts capturing.
     */
    public final int signal;
    /** Its version mark (28-bit address): "np", version, 0, just before the frame (see {@link #canCapture}). */
    public final int versionMark;

    Driver(String resource, int load, int frame, int address, int capture, int signal) {
      this.signal = signal;
      this.resource = resource;
      this.load = load;
      this.frame = frame;
      this.address = address;
      this.capture = capture;
      this.versionMark = address + frame - load - 4;
    }

    /** The driver for programs started in {@code mode}. */
    public static Driver of(MachineMode mode) {
      return mode == MachineMode.C64 ? C64 : MEGA65;
    }
  }

  private NetPrint() {}

  /**
   * The driver's bytes for {@code target} (without load address; they go to
   * {@link Driver#address}), with its frame header, or empty when the target gives no way to
   * build one (no interface, no MAC, no link-local address, or a MEGA65 address that isn't
   * derived from its MAC).
   */
  public static Optional<byte[]> program(Target target, Driver driver) throws SocketException {
    NetworkInterface nif = target.networkInterface();
    if (nif == null) {
      return Optional.empty();
    }
    byte[] pcMac = nif.getHardwareAddress();
    Inet6Address pcIp = null;
    for (InetAddress a : Collections.list(nif.getInetAddresses())) {
      if (a instanceof Inet6Address v6 && v6.isLinkLocalAddress()) {
        pcIp = v6;
        break;
      }
    }
    byte[] megaIp = target.address().getAddress();
    if (pcMac == null || pcMac.length != 6 || pcIp == null || (megaIp[11] & 0xff) != 0xff
        || (megaIp[12] & 0xff) != 0xfe) {
      return Optional.empty();
    }
    byte[] megaMac = {(byte) (megaIp[8] ^ 0x02), megaIp[9], megaIp[10], megaIp[13], megaIp[14], megaIp[15]};
    return Optional.of(program(driver, pcMac, pcIp.getAddress(), megaMac, megaIp));
  }

  /** The driver with a header from these addresses (16-byte IPv6, 6-byte MAC), without load address. */
  static byte[] program(Driver driver, byte[] pcMac, byte[] pcIp, byte[] megaMac, byte[] megaIp) {
    byte[] code = blob(driver);
    int h = driver.frame - driver.load;
    System.arraycopy(pcMac, 0, code, h, 6);
    System.arraycopy(megaMac, 0, code, h + 6, 6);
    code[h + 12] = (byte) 0x86;  // IPv6
    code[h + 13] = (byte) 0xdd;
    code[h + 14] = 0x60;
    code[h + 20] = 17;           // UDP; payload length and checksum: filled in by the MEGA65
    code[h + 21] = (byte) 255;   // hop limit
    System.arraycopy(megaIp, 0, code, h + 22, 16);
    System.arraycopy(pcIp, 0, code, h + 38, 16);
    code[h + 54] = (byte) (Target.MEGA65_PORT >> 8);
    code[h + 55] = (byte) Target.MEGA65_PORT;
    code[h + 56] = (byte) (PORT >> 8);
    code[h + 57] = (byte) PORT;
    return code;
  }

  /** The driver as assembled, without its load address. */
  static byte[] blob(Driver driver) {
    String path = "/io/github/paw/m65fs/blobs/" + driver.resource;
    try (InputStream in = Objects.requireNonNull(NetPrint.class.getResourceAsStream(path), "missing resource " + path)) {
      byte[] prg = in.readAllBytes();
      if (((prg[0] & 0xff) | (prg[1] & 0xff) << 8) != driver.load
          || prg.length < driver.frame - driver.load + 2 + 68) {
        throw new IllegalStateException(driver.resource + " doesn't match NetPrint");
      }
      return Arrays.copyOfRange(prg, 2, prg.length);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
