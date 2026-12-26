package io.github.paw.m65fs.hyppo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Builds the frames for the frame loop (src/main/asm/hyppo/): the trigger and the requests.
 *
 * <p>Requests go to {@code ff02::1}, so the MEGA65 cannot answer by swapping the request's
 * addresses: every request carries the complete reply header (Ethernet, IPv6, UDP) and a two-byte
 * tag, which the MEGA65 sends back as the reply's first payload bytes. For replies whose data the
 * host knows (acknowledgements: just the tag) the header holds the finished UDP checksum; for
 * peek it holds the partial sum, which the MEGA65 completes with the data.
 *
 * @param pcMac the host's MAC address
 * @param pcIp the host's IPv6 link-local address (16 bytes)
 * @param m65Mac the MEGA65's MAC address
 * @param m65Ip the MEGA65's IPv6 link-local address
 * @param pcPort the host's UDP port (the replies' destination)
 */
record Frames(byte[] pcMac, byte[] pcIp, byte[] m65Mac, byte[] m65Ip, int pcPort) {

  static final int PORT = 4510;
  static final int FRAME_HEADERS = 14 + 40 + 8;
  /** Reply header and tag, as copied by the requests. */
  static final int REPLY = FRAME_HEADERS + 2;
  static final int TX_BUFFER = 0xffde800;
  /** RX buffer address of the received frame as DMA sees it (bank $8D, MB $FF). */
  static final int RX_DMA = 0xe802;
  static final int MAX_PEEK = 256;
  static final int MAX_POKE = 1200;

  /** The 12 magic bytes the Ethernet controller recognises as trigger, at payload offset $24. */
  private static final byte[] TRIGGER_MAGIC = {0x65, 'G', 'S', 'K', 'E', 'Y', 'C', 'O', 'D', 'E', 0x00, (byte) 0x80};
  private static final int TRIGGER_MAGIC_OFFSET = 0x24;
  /** HYPPO runs the trigger's payload from offset $30 ($6870) if it starts with $A9. */
  private static final int TRIGGER_CODE_OFFSET = 0x30;

  /** The MEGA65's MAC address from its EUI-64 link-local address. */
  static byte[] macOfLinkLocal(byte[] ip) {
    return new byte[] {(byte) (ip[8] ^ 2), ip[9], ip[10], ip[13], ip[14], ip[15]};
  }

  /**
   * The trigger: the bootstrap that installs the loop, plus call.a's stub and vectors at their
   * offsets. The Ethernet controller shows the trigger frame in the RX window a few cycles
   * before the CPU takes the trap, so a CPU waiting in the stub must find the same bytes there.
   * Not call.a's first bytes: after the ACK the loop sees the trigger frame once more, and the
   * request magic would make it run it.
   */
  /**
   * The trigger: the bootstrap of loop.a, with call.a's stub and vectors where they are when
   * a DOS call ends, and the "ready" reply with {@code tag} that the loop sends once it runs.
   */
  byte[] trigger(int tag) {
    byte[] p = triggerBase();
    int ready = Blob.LOOP.offset("READY");
    if (ready < Blob.CALL.offset("vectors") + 6 || ready + REPLY > Blob.LOOP.offset("image")) {
      throw new IllegalStateException("trigger layout: ready header overlaps the vectors or the loop");
    }
    putAck(p, ready, tag);
    System.arraycopy(m65Mac, 0, p, Blob.LOOP.offset("image_mac"), 6);  // for this MEGA65 only
    return p;
  }

  /**
   * The trigger without the ready reply and the MAC: call.a's stub, the keyboard magic, loop.a
   * (the bootstrap at $30, the loop's copy behind the ready reply) and call.a's vectors.
   */
  private static byte[] triggerBase() {
    Blob call = Blob.CALL;
    int stub = call.offset("stub");
    int stubEnd = call.offset("stub_end");
    int vectors = call.offset("vectors");
    byte[] boot = Blob.LOOP.code();
    if (stubEnd > TRIGGER_MAGIC_OFFSET || Blob.LOOP.offset("boot_end") > vectors) {
      throw new IllegalStateException("trigger layout: stub, bootstrap and vectors overlap");
    }
    byte[] p = new byte[TRIGGER_CODE_OFFSET + boot.length];
    System.arraycopy(boot, 0, p, TRIGGER_CODE_OFFSET, boot.length);  // zeros between its parts
    System.arraycopy(call.code(), stub, p, stub, stubEnd - stub);
    System.arraycopy(TRIGGER_MAGIC, 0, p, TRIGGER_MAGIC_OFFSET, TRIGGER_MAGIC.length);
    System.arraycopy(call.code(), vectors, p, vectors, 6);
    return p;
  }

  /** The payload offset of the MAC address in a request (request.a's +magic). */
  static final int REQUEST_MAC = 5;

  /**
   * A request: {@code b}'s code, at least {@code size} bytes, with the MAC address of the MEGA65
   * it is for: with several on one network, the others ignore it.
   */
  private byte[] request(Blob b, int size) {
    byte[] p = b.copy(size);
    System.arraycopy(m65Mac, 0, p, REQUEST_MAC, 6);
    return p;
  }

  /**
   * peek.a for {@code n} bytes (1..256) at {@code address}: it reads exactly those (a read can
   * change an I/O register), within one 64K bank ([ptr],Z carries only into the low 16 bits).
   */
  byte[] peek(int address, int n, int tag) {
    if (n < 1 || n > MAX_PEEK || !inBank(address, n)) {
      throw new IllegalArgumentException("peek of " + n + " bytes at $" + Integer.toHexString(address));
    }
    Blob b = Blob.PEEK;
    byte[] p = request(b, b.offset("hdr") + REPLY);
    ByteBuffer f = le(p);
    f.putInt(b.offset("src"), address);
    f.putInt(b.offset("dst"), TX_BUFFER + REPLY);
    p[b.offset("count")] = (byte) (n - 1);
    f.putShort(b.offset("txlen"), (short) (REPLY + n));
    putReply(p, b.offset("hdr"), tag, n, null);
    return p;
  }

  /** poke.a: {@code data} (1..1200 bytes, within one 64K bank) to {@code address}. */
  byte[] poke(int address, byte[] data, int tag) {
    if (data.length < 1 || data.length > MAX_POKE || !inBank(address, data.length)) {
      throw new IllegalArgumentException("poke of " + data.length + " bytes at $" + Integer.toHexString(address));
    }
    Blob b = Blob.POKE;
    int dataOff = b.offset("data");
    byte[] p = request(b, dataOff + data.length);
    System.arraycopy(data, 0, p, dataOff, data.length);
    ByteBuffer f = le(p);
    int bank = (address >> 16) & 0x0f;
    if ((address >>> 16) == 0xffd) {
      bank |= 0x80; // I/O, as the Ethernet bank $8D
    }
    p[b.offset("dst_mb")] = (byte) (address >>> 20);
    f.putShort(b.offset("count"), (short) data.length);
    f.putShort(b.offset("src"), (short) (RX_DMA + FRAME_HEADERS + dataOff));
    f.putShort(b.offset("dst"), (short) address);
    p[b.offset("dst") + 2] = (byte) bank;
    putAck(p, b.offset("hdr"), tag);
    return p;
  }

  /** sdcmd.a: sector number and two commands for the SD controller. */
  byte[] sdcmd(long sector, int cmd1, int cmd2, int tag) {
    Blob b = Blob.SDCMD;
    byte[] p = request(b, b.offset("hdr") + REPLY);
    le(p).putInt(b.offset("sector"), (int) sector);
    p[b.offset("cmd")] = (byte) cmd1;
    p[b.offset("cmd") + 1] = (byte) cmd2;
    putAck(p, b.offset("hdr"), tag);
    return p;
  }

  /**
   * rdsec.a: reads {@code count} sectors from {@code sector}; the k-th is answered with tag
   * {@code tag + k} (the low byte must not overflow).
   */
    byte[] rdsec(long sector, int count, int tag) {
    if (count < 1 || (tag & 0xff) + count > 0x100) {
      throw new IllegalArgumentException("rdsec of " + count + " sectors with tag " + tag);
    }
    Blob b = Blob.RDSEC;
    byte[] p = request(b, b.offset("hdr") + REPLY);
    le(p).putInt(b.offset("sector"), (int) sector);
    p[b.offset("count")] = (byte) count;
    putReply(p, b.offset("hdr"), tag, 512, null);
    return p;
  }

  /**
   * wrsec.a: writes {@code data} (512 bytes) to {@code sector} with SD command {@code cmd}
   * ($03 single, $04/$05/$06 first/middle/last block of a multi-block write); {@code seq}
   * tells a repeat from a new write. The reply: the controller's status as [s, 0, ~s, $FF].
   */
  byte[] wrsec(long sector, int cmd, int seq, byte[] data, int tag) {
    Blob b = Blob.WRSEC;
    int d = b.offset("data");
    byte[] p = request(b, d + 512);
    System.arraycopy(data, 0, p, d, 512);
    ByteBuffer f = le(p);
    f.putInt(b.offset("sector"), (int) sector);
    p[b.offset("cmd")] = (byte) cmd;
    f.putShort(b.offset("seq"), (short) seq);
    putReply(p, b.offset("hdr"), tag, 4, new byte[] {0, 0, (byte) 0xff, (byte) 0xff});
    return p;
  }

  /**
   * qspi.a: command {@code cmd} for the flash controller at byte {@code address} with 512 bytes of
   * {@code data}; {@code seq} tells a repeat from a new one. The reply: $D680 and $D6C1 as [s, e, ~s, ~e].
   */
  byte[] qspi(int address, int cmd, int seq, byte[] data, int tag) {
    Blob b = Blob.QSPI;
    int d = b.offset("data");
    byte[] p = request(b, d + 512);
    System.arraycopy(data, 0, p, d, 512);
    ByteBuffer f = le(p);
    f.putInt(b.offset("address"), address);
    p[b.offset("cmd")] = (byte) cmd;
    f.putShort(b.offset("seq"), (short) seq);
    putReply(p, b.offset("hdr"), tag, 4, new byte[] {0, 0, (byte) 0xff, (byte) 0xff});
    return p;
  }

  /**
   * flsd.a: copies {@code count} blocks of 512 bytes from the flash at byte {@code address} to the
   * SD card from {@code sector}, as one multi-block write if {@code multi}. The reply: [k, e, ~k, ~e]
   * (blocks done, error code).
   */
  byte[] flsd(int address, long sector, int count, boolean multi, int tag) {
    if (count < 1 || count > 255) {
      throw new IllegalArgumentException("flsd of " + count + " blocks");
    }
    Blob b = Blob.FLSD;
    byte[] p = request(b, b.offset("hdr") + REPLY);
    ByteBuffer f = le(p);
    f.putInt(b.offset("address"), address);
    f.putInt(b.offset("sector"), (int) sector);
    p[b.offset("count")] = (byte) count;
    p[b.offset("multi")] = (byte) (multi ? 1 : 0);
    putReply(p, b.offset("hdr"), tag, 4, new byte[] {0, 0, (byte) 0xff, (byte) 0xff});
    return p;
  }

  /** regs.a: {@code data} into the shadow registers from $D640. */
  byte[] regs(byte[] data, int tag) {
    if (data.length < 1 || data.length > 0x3f) {
      throw new IllegalArgumentException("regs of " + data.length + " bytes");
    }
    Blob b = Blob.REGS;
    byte[] p = request(b, b.offset("hdr") + REPLY);
    p[b.offset("count")] = (byte) data.length;
    System.arraycopy(data, 0, p, b.offset("data"), data.length);
    putAck(p, b.offset("hdr"), tag);
    return p;
  }

  /**
   * call.a: leaves hypervisor mode, into the stub for a DOS call (with the shadow registers set
   * for it; the stub sends a reply with {@code tag} when the call is done) or back into the
   * program (with its own; no reply).
   */
  byte[] call(int tag) {
    Blob b = Blob.CALL;
    byte[] p = request(b, 0);
    putAck(p, b.offset("hdr"), tag);
    return p;
  }

  /** again.a: the program continues when the next trigger is there. */
  byte[] again(int tag) {
    Blob b = Blob.AGAIN;
    byte[] p = request(b, 0);
    putAck(p, b.offset("hdr"), tag);
    return p;
  }

  /** The stub's entry point. */
  static int callStubAddress() {
    return Blob.CALL.label("stub");
  }

  /** Whether {@code n} bytes from {@code address} stay in one 64K bank. */
  static boolean inBank(int address, int n) {
    return (address & 0xffff) + n <= 0x10000;
  }

  /** How many of {@code n} bytes from {@code address} (at most {@code max}) fit before the next 64K bank. */
  static int piece(int address, int n, int max) {
    return Math.min(Math.min(n, max), 0x10000 - (address & 0xffff));
  }

  private void putAck(byte[] p, int off, int tag) {
    putReply(p, off, tag, 0, new byte[0]);
  }

  /**
   * The reply header and tag at {@code off}: for a reply of the tag and {@code n} data bytes;
   * with {@code data} known, the checksum is complete, otherwise it is the partial sum.
   */
  private void putReply(byte[] p, int off, int tag, int n, byte[] data) {
    byte[] t = {(byte) (tag >> 8), (byte) tag};
    int udpLen = 8 + 2 + n;
    ByteBuffer h = ByteBuffer.wrap(p, off, REPLY);
    h.put(pcMac).put(m65Mac).putShort((short) 0x86dd);
    h.putInt(0x60000000).putShort((short) udpLen).put((byte) 17).put((byte) 64).put(m65Ip).put(pcIp);
    h.putShort((short) PORT).putShort((short) pcPort).putShort((short) udpLen);
    long sum = onesSum(0, m65Ip);
    sum = onesSum(sum, pcIp);
    sum += udpLen + 17;
    sum += PORT + pcPort + udpLen;
    sum = onesSum(sum, t);
    if (data != null) {
      sum = onesSum(sum, data);
    }
    int folded = fold(sum);
    int field = data != null ? (~folded & 0xffff) : folded;
    if (data != null && field == 0) {
      field = 0xffff;
    }
    h.putShort((short) field).put(t);
  }

  static long onesSum(long sum, byte[] b) {
    for (int i = 0; i < b.length; i += 2) {
      sum += ((b[i] & 0xff) << 8) | (i + 1 < b.length ? b[i + 1] & 0xff : 0);
    }
    return sum;
  }

  static int fold(long sum) {
    while ((sum >>> 16) != 0) {
      sum = (sum & 0xffff) + (sum >>> 16);
    }
    return (int) sum;
  }

  private static ByteBuffer le(byte[] p) {
    return ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Frames f && Arrays.equals(pcMac, f.pcMac) && Arrays.equals(pcIp, f.pcIp)
        && Arrays.equals(m65Mac, f.m65Mac) && Arrays.equals(m65Ip, f.m65Ip) && pcPort == f.pcPort;
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(pcIp) * 31 + pcPort;
  }

  @Override
  public String toString() {
    return "Frames[port " + pcPort + "]";
  }
}
