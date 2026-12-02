package io.github.paw.m65fs.launch;

import io.github.paw.m65fs.transport.Target;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;
import java.util.Objects;
import java.util.Optional;

/**
 * The network printer ({@code src/main/asm/netprint.a}): a printer on device 4 in BASIC 65 whose
 * output goes to this computer as UDP datagrams ({@code OPEN 4,4:CMD 4} or {@code PRINT#4}), shown
 * by {@code m65.tail}. {@code m65.run} loads it to $1A00 before the reset; the START ethlet's
 * interrupt hook installs it after the reset ({@code Ethlet.START_FLAG_NETPRINT}).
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

  /** Payload bytes before the text: magic and sequence number. */
  public static final int HEADER = 6;

  static final int LOAD = 0x1a00;
  static final int FRAME = 0x1d00;  // frame header in the program (Ethernet, IPv6, UDP)

  private NetPrint() {}

  /**
   * The printer program for {@code target}, with its frame header, or empty when the target gives
   * no way to build one (no interface, no MAC, no link-local address, or a MEGA65 address that
   * isn't derived from its MAC).
   */
  public static Optional<byte[]> program(Target target) throws SocketException {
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
    return Optional.of(program(pcMac, pcIp.getAddress(), megaMac, megaIp));
  }

  /** The printer program with a header from these addresses (16-byte IPv6, 6-byte MAC). */
  static byte[] program(byte[] pcMac, byte[] pcIp, byte[] megaMac, byte[] megaIp) {
    byte[] prg = blob();
    int h = FRAME - LOAD + 2;
    System.arraycopy(pcMac, 0, prg, h, 6);
    System.arraycopy(megaMac, 0, prg, h + 6, 6);
    prg[h + 12] = (byte) 0x86;  // IPv6
    prg[h + 13] = (byte) 0xdd;
    prg[h + 14] = 0x60;
    prg[h + 20] = 17;           // UDP; payload length and checksum: filled in by the MEGA65
    prg[h + 21] = (byte) 255;   // hop limit
    System.arraycopy(megaIp, 0, prg, h + 22, 16);
    System.arraycopy(pcIp, 0, prg, h + 38, 16);
    prg[h + 54] = (byte) (Target.MEGA65_PORT >> 8);
    prg[h + 55] = (byte) Target.MEGA65_PORT;
    prg[h + 56] = (byte) (PORT >> 8);
    prg[h + 57] = (byte) PORT;
    return prg;
  }

  static byte[] blob() {
    String path = "/io/github/paw/m65fs/blobs/netprint.prg";
    try (InputStream in = Objects.requireNonNull(NetPrint.class.getResourceAsStream(path), "missing resource " + path)) {
      byte[] prg = in.readAllBytes();
      if (((prg[0] & 0xff) | (prg[1] & 0xff) << 8) != LOAD || prg.length < FRAME - LOAD + 2 + 68) {
        throw new IllegalStateException("netprint.prg doesn't match NetPrint");
      }
      return prg;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
