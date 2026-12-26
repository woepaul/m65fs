package io.github.paw.m65fs.hyppo;

import io.github.paw.m65fs.block.BlockDevice;
import io.github.paw.m65fs.fat32.DirEntry;
import io.github.paw.m65fs.fat32.Fat32Volume;
import io.github.paw.m65fs.transport.Target;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Simulates a MEGA65 with the frame loop (src/main/asm/hyppo/) on {@code [::1]}, backed by a
 * {@link BlockDevice} as its SD card. It decodes the requests by the label offsets of the
 * assembled blobs, as the MEGA65 code reads them, and checks the code bytes, so a request built
 * from a stale blob is noticed ({@link #errors()}).
 *
 * <p>The hypervisor's DOS calls are simulated on the FAT32 file system of the card: version,
 * current drive, cdroot, setname, findfile, chdir, getcwd and attach. Requests and replies are
 * dropped with probability {@code loss}, replies duplicated with probability {@code dup}
 * (triggers and call frames, which have no reply, are never dropped).
 */
public final class FakeHyppo implements AutoCloseable {

  /** The program the trigger froze: its registers, PC $2010. */
  public static final byte[] PROGRAM_REGS = {
    0x11, 0x22, 0x33, 0x44, 0x00, (byte) 0xf0, 0x01, 0x20, 0x10, 0x20,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x37, 0x35, 0x03};

  private final BlockDevice dev;
  private final DatagramChannel ch;
  private final Thread thread;
  private final AtomicBoolean running = new AtomicBoolean(true);
  private final Random rnd;
  private final double loss;
  private final double dup;
  private final Map<Integer, Byte> memory = new HashMap<>();
  private final List<String> errors = Collections.synchronizedList(new ArrayList<>());
  private final List<String> mounted = Collections.synchronizedList(new ArrayList<>());
  private final byte[] programSectorBuffer = new byte[BlockDevice.SECTOR_SIZE];

  /** Whether the CPU is in the frame loop (after a trigger, until a call frame). */
  public volatile boolean inLoop;
  public volatile int triggers;
  /**
   * The next trigger is answered this many ms late (HYPPO loads a file) and leaves a second trap
   * pending, as the core's repeat can: the program must not continue with it (again.a).
   */
  public volatile int nextReadyLate;
  private boolean secondTrap;
  private boolean again;
  /** Times the program continued (left the loop with its own PC). */
  public volatile int resumes;
  /** Times it continued with registers or SD state other than when it was frozen. */
  public volatile int dirtyResumes;
  public volatile int dosCalls;
  /** Whether the simulated hypervisor has getcwd ($0A). */
  public volatile boolean cwdSupported = true;
  public volatile int cwdCluster;
  public volatile int cwdDrive;
  /** Status of attach: false = the hypervisor refuses. */
  public volatile boolean mountSucceeds = true;
  /** Attach takes any name, also one not on the card (for tests without files). */
  public volatile boolean attachAnyName;
  /** Detaches ($4A with X bit 7). */
  public volatile int detaches;
  /** The SD buffer at $DE00 ($D680 bit 3); refused while the program has colour RAM at $DC00. */
  public volatile boolean bufferMapped;
  public volatile boolean colourRamAtDc00;
  public volatile int rdsecs;
  /** A core without the run-and-continue trap: a trigger starts ETHLOAD.M65. */
  public volatile boolean noTrap;
  public volatile boolean dropNextReady;
  /** Drop the next call frame / the next "done" report of a DOS call. */
  public volatile boolean dropNextCall;
  public volatile boolean dropNextDone;
  /** The card's multi-block write: the sector the next block goes to, or -1. */
  public volatile long multiNext = -1;
  public volatile int multiRuns;
  public volatile int sdResets;
  public volatile int wrsecs;
  /** The next write fails with an SD error. */
  public volatile boolean failNextWrite;
  /** Runs after every write done (e.g. to stop the session in the middle of a run). */
  public volatile Runnable afterWrite;
  /** The flash: 512-byte blocks by byte address, the rest erased; the addresses read. */
  public final Map<Integer, byte[]> flash = new java.util.concurrent.ConcurrentHashMap<>();
  public final List<Integer> flashReads = Collections.synchronizedList(new ArrayList<>());
  /** Commands from qspi.a, as "63 3800000" (command, address). */
  public final List<String> flashLog = Collections.synchronizedList(new ArrayList<>());
  public volatile boolean corruptNextProgram;
  public volatile Runnable afterFlash;
  /** The address another core was started from ($D6C8-$D6CB); ignoreBoot: the FPGA does nothing. */
  public volatile int bootAddress;
  public volatile boolean ignoreBoot;
  private int flashBusy;
  private String dosName = "";
  private DirEntry found;

  public FakeHyppo(BlockDevice dev, double loss, double dup, long seed) throws IOException {
    this.dev = dev;
    this.loss = loss;
    this.dup = dup;
    this.rnd = new Random(seed);
    for (int i = 0; i < PROGRAM_REGS.length; i++) {
      memory.put(HyppoSession.SHADOW + i, PROGRAM_REGS[i]);
    }
    memory.put(HyppoSession.FEATURE_ENABLES, (byte) 0x2f);   // as on an R6: the ROM write protected
    new Random(seed + 1).nextBytes(programSectorBuffer);
    for (int i = 0; i < programSectorBuffer.length; i++) {
      memory.put(HyppoSession.SECTOR_BUFFER + i, programSectorBuffer[i]);
    }
    for (int i = 0; i < 4; i++) {
      memory.put(HyppoSession.SECTOR_NUMBER + i, (byte) (0x40 + i));
    }
    for (int i = 0; i < 64; i++) {
      memory.put(HyppoSession.NAME_BUFFER + i, (byte) (0xc0 + i));   // the program's bytes
    }
    ch = DatagramChannel.open(StandardProtocolFamily.INET6);
    ch.bind(new InetSocketAddress(Inet6Address.getByName("::1"), 0));
    thread = Thread.ofPlatform().daemon().name("fake-hyppo").start(this::serve);
  }

  public Target target() throws IOException {
    var a = (InetSocketAddress) ch.getLocalAddress();
    return new Target((Inet6Address) a.getAddress(), a.getPort(), null);
  }

  /** Conditions where the real MEGA65 would misbehave (e.g. a request that is not a blob). */
  public List<String> errors() {
    return List.copyOf(errors);
  }

  /** The images attached so far, by the name setname got. */
  public List<String> mounted() {
    return List.copyOf(mounted);
  }

  public synchronized byte peekMemory(int address) {
    if ((address & 0xfffffff) == HyppoSession.SD_CONTROL) {
      int busy = flashBusy > 0 ? 1 : 0;
      flashBusy = Math.max(0, flashBusy - 1);
      return (byte) ((bufferMapped ? 0x08 : 0) | busy);
    }
    return memory.getOrDefault(address & 0xfffffff, (byte) 0);
  }

  public synchronized void pokeMemory(int address, byte value) {
    if ((address & 0xfffffff) == HyppoSession.SD_CONTROL) {
      if (value == (byte) 0x81) {
        bufferMapped = !colourRamAtDc00;
      } else if (value == (byte) 0x82) {
        bufferMapped = false;
      } else {
        errors.add("unexpected SD command $" + Integer.toHexString(value & 0xff));
      }
      return;
    }
    memory.put(address & 0xfffffff, value);
    if ((address & 0xfffffff) == HyppoSession.FPGA_BOOT && value == 0x42 && !ignoreBoot) {
      for (int i = 0; i < 4; i++) {
        bootAddress |= (memory.get(HyppoSession.FPGA_BOOT_ADDRESS + i) & 0xff) << 8 * i;
      }
      inLoop = false;                                 // another core: no loop any more
    }
  }

  private void serve() {
    ByteBuffer buf = ByteBuffer.allocate(2048);
    while (running.get()) {
      try {
        buf.clear();
        SocketAddress from = ch.receive(buf);
        if (from == null) {
          continue;
        }
        buf.flip();
        byte[] p = new byte[buf.remaining()];
        buf.get(p);
        handle(p, from);
      } catch (IOException e) {
        if (running.get()) {
          errors.add("I/O: " + e);
        }
      } catch (RuntimeException e) {
        errors.add("crash: " + e);
      }
    }
  }

  /**
   * This MEGA65's MAC address, the one the host derives from {@code ::1}. Another one makes it a
   * second MEGA65 on the network, which must ignore what is meant for the first.
   */
  private byte[] mac = Frames.macOfLinkLocal(new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1});

  /** Triggers and requests for another MEGA65, ignored as loop.a does. */
  private int foreign;

  public synchronized void setMac(byte[] mac) {
    this.mac = mac.clone();
  }

  public synchronized int foreign() {
    return foreign;
  }

  private synchronized void handle(byte[] p, SocketAddress from) throws IOException {
    if (isTrigger(p)) {
      int at = Blob.LOOP.offset("image_mac");
      if (p.length < at + 6 || !Arrays.equals(p, at, at + 6, mac, 0, 6)) {
        foreign++;             // the bootstrap: ACK and leave at once
        return;
      }
      triggers++;
      if (noTrap) {
        return;                // ETHLOAD.M65 runs now
      }
      if (again) {             // the program continues, and the pending trap finds this frame
        again = false;
        secondTrap = false;
        inLoop = false;
      }
      if (!inLoop) {           // a trigger reaching a running loop changes nothing
        if (nextReadyLate > 0) {
          try {
            Thread.sleep(nextReadyLate);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          nextReadyLate = 0;
          secondTrap = true;
        }
        inLoop = true;
        int ready = Blob.LOOP.offset("READY") + Frames.REPLY - 2;
        if (p.length < ready + 2) {
          errors.add("trigger without a ready reply");
        } else if (dropNextReady) {
          dropNextReady = false;
        } else {               // lost only with dropNextReady: it costs the session the watchdog's 4 s
          ch.send(ByteBuffer.wrap(Arrays.copyOfRange(p, ready, ready + 2)), from);
        }
      }
      return;
    }
    if (!inLoop && noTrap) {
      errors.add("a request to a core without the trap: ETHLOAD.M65 runs it");
    }
    if (!inLoop) {
      return;                  // a running program does not see requests
    }
    int m = Frames.REQUEST_MAC;
    if (p.length >= m + 6 && !Arrays.equals(p, m, m + 6, mac, 0, 6)) {
      foreign++;               // the loop compares the MAC with its own
      return;
    }
    if (is(p, Blob.AGAIN, Blob.AGAIN.offset("hdr"))) {
      again = true;
      ch.send(ByteBuffer.wrap(tag(p, Blob.AGAIN)), from);
      return;
    }
    if (is(p, Blob.CALL, Blob.CALL.offset("hdr"))) {
      if (secondTrap) {
        errors.add("the program continues with a second trap pending: HYPPO starts ETHLOAD.M65");
      }
      if (dropNextCall) {
        dropNextCall = false;
        return;
      }
      // "done" is lost only with dropNextDone: each loss costs the session its 8 s safety wait
      if (leave(p)) {
        if (dropNextDone) {
          dropNextDone = false;
          return;
        }
        ch.send(ByteBuffer.wrap(tag(p, Blob.CALL)), from);   // the stub: done
      }
      return;
    }
    if (rnd.nextDouble() < loss) {
      return;
    }
    byte[] reply;
    if (is(p, Blob.PEEK, Blob.PEEK.offset("src"))) {
      reply = peek(p);
    } else if (is(p, Blob.POKE, Blob.POKE.offset("dst_mb"))) {
      reply = poke(p);
    } else if (is(p, Blob.SDCMD, Blob.SDCMD.offset("sector"))) {
      reply = sdcmd(p);
    } else if (is(p, Blob.REGS, Blob.REGS.offset("count"))) {
      reply = regs(p);
    } else if (is(p, Blob.RDSEC, Blob.RDSEC.offset("sector"))) {
      reply = rdsec(p, from);
    } else if (is(p, Blob.WRSEC, Blob.WRSEC.offset("sector"))) {
      reply = wrsec(p);
    } else if (is(p, Blob.QSPI, Blob.QSPI.offset("address"))) {
      reply = qspi(p);
    } else if (is(p, Blob.FLSD, Blob.FLSD.offset("address"))) {
      reply = flsd(p);
    } else {
      errors.add("not a request: " + Arrays.toString(Arrays.copyOf(p, 16)));
      return;
    }
    if (reply == null) {
      return;
    }
    for (int n = rnd.nextDouble() < dup ? 2 : 1; n > 0; n--) {
      if (rnd.nextDouble() >= loss) {
        ch.send(ByteBuffer.wrap(reply), from);
      }
    }
  }

  private static boolean isTrigger(byte[] p) {
    return p.length > 0x30 && p[0x24] == 0x65 && p[0x25] == 'G' && (p[0x30] & 0xff) == 0xa9;
  }

  /** Whether {@code p} is {@code b}'s request: its code bytes before the first field. */
  private static boolean is(byte[] p, Blob b, int codeEnd) {
    int m = Frames.REQUEST_MAC;
    return p.length >= codeEnd && Arrays.equals(p, 0, m, b.code(), 0, m)
        && Arrays.equals(p, m + 6, codeEnd, b.code(), m + 6, codeEnd);   // the MAC is the host's
  }

  private static ByteBuffer le(byte[] p) {
    return ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN);
  }

  /** The tag: the last two bytes of the reply header in the request. */
  private static byte[] tag(byte[] p, Blob b) {
    int at = b.offset("hdr") + Frames.REPLY - 2;
    return Arrays.copyOfRange(p, at, at + 2);
  }

  private byte[] peek(byte[] p) {
    Blob b = Blob.PEEK;
    ByteBuffer f = le(p);
    int n = (p[b.offset("count")] & 0xff) + 1;
    int address = f.getInt(b.offset("src"));
    int dst = f.getInt(b.offset("dst"));
    int txlen = f.getShort(b.offset("txlen")) & 0xffff;
    if ((address & 0xffff) + n > 0x10000) {
      errors.add("peek across a 64K boundary at $" + Integer.toHexString(address));
      return null;
    }
    if (txlen != Frames.REPLY + n || dst != Frames.TX_BUFFER + Frames.REPLY) {
      errors.add("peek: inconsistent fields (n " + n + ", txlen " + txlen + ")");
      return null;
    }
    byte[] r = new byte[2 + n];
    System.arraycopy(tag(p, b), 0, r, 0, 2);
    for (int i = 0; i < n; i++) {
      r[2 + i] = peekMemory(address + i);
    }
    return r;
  }

  private byte[] poke(byte[] p) {
    Blob b = Blob.POKE;
    ByteBuffer f = le(p);
    int count = f.getShort(b.offset("count")) & 0xffff;
    int src = f.getShort(b.offset("src")) & 0xffff;
    int dataOff = b.offset("data");
    if (src != Frames.RX_DMA + Frames.FRAME_HEADERS + dataOff || p.length < dataOff + count) {
      errors.add("poke: data not where src points");
      return null;
    }
    int bank = p[b.offset("dst") + 2] & 0xff;
    int mb = p[b.offset("dst_mb")] & 0xff;
    int address = (mb << 20) | ((bank & 0x0f) << 16) | (f.getShort(b.offset("dst")) & 0xffff);
    if ((address & 0xffff) + count > 0x10000) {
      errors.add("poke across a 64K boundary at $" + Integer.toHexString(address));
    }
    if (((bank & 0x80) != 0) != ((address >>> 16) == 0xffd)) {
      errors.add("poke: I/O bit wrong for $" + Integer.toHexString(address));
    }
    for (int i = 0; i < count; i++) {
      pokeMemory(address + i, p[dataOff + i]);
    }
    return tag(p, b);
  }

  private byte[] sdcmd(byte[] p) throws IOException {
    Blob b = Blob.SDCMD;
    int sector = le(p).getInt(b.offset("sector"));
    int c1 = p[b.offset("cmd")] & 0xff;
    int c2 = p[b.offset("cmd") + 1] & 0xff;
    for (int i = 0; i < 4; i++) {
      pokeMemory(HyppoSession.SECTOR_NUMBER + i, (byte) (sector >>> (8 * i)));
    }
    ByteBuffer buf = ByteBuffer.allocate(BlockDevice.SECTOR_SIZE);
    if (c1 == 0x00 && c2 == 0x01) {                   // reset: the card is back to normal
      sdResets++;
      multiNext = -1;
      return tag(p, b);
    }
    if (multiNext >= 0) {
      errors.add("SD command while the card waits for blocks of a multi-block write");
      return null;
    }
    if (c1 == 0x41 && c2 == 0x02) {
      dev.read(sector & 0xffffffffL, buf);
      for (int i = 0; i < buf.capacity(); i++) {
        pokeMemory(HyppoSession.SECTOR_BUFFER + i, buf.get(i));
      }
    } else if (c1 == 0x41 && c2 == 0x61) {            // flash read: byte address
      flashReads.add(sector);
      for (int i = 0; i < buf.capacity(); i++) {
        byte[] f = flash.get(sector);
        pokeMemory(HyppoSession.FLASH_BUFFER + i, f == null ? (byte) 0xff : f[i]);
      }
    } else if (c1 == 0x57 && c2 == 0x03) {
      for (int i = 0; i < buf.capacity(); i++) {
        buf.put(i, peekMemory(HyppoSession.SECTOR_BUFFER + i));
      }
      dev.write(sector & 0xffffffffL, buf);
    } else {
      errors.add("sdcmd: unknown commands " + c1 + "," + c2);
    }
    return tag(p, b);
  }

  /** Sends its answers itself (one per sector, tag + k), returns null. */
  private byte[] rdsec(byte[] p, SocketAddress from) throws IOException {
    Blob b = Blob.RDSEC;
    int count = p[b.offset("count")] & 0xff;
    byte[] tag = tag(p, b);
    if (count < 1 || (tag[1] & 0xff) + count > 0x100) {
      errors.add("rdsec: count " + count + " with tag low byte " + (tag[1] & 0xff));
      return null;
    }
    int first = le(p).getInt(b.offset("sector"));
    for (int k = 0; k < count; k++) {
      byte[] r = rdsec1(p, first + k);
      if (r == null) {
        return null;                                  // the request ends
      }
      r[1] = (byte) (tag[1] + k);
      for (int n = rnd.nextDouble() < dup ? 2 : 1; n > 0; n--) {
        if (rnd.nextDouble() >= loss) {
          ch.send(ByteBuffer.wrap(r), from);
        }
      }
    }
    return null;
  }

  private byte[] rdsec1(byte[] p, int sector) throws IOException {
    Blob b = Blob.RDSEC;
    for (int i = 0; i < 4; i++) {
      pokeMemory(HyppoSession.SECTOR_NUMBER + i, (byte) (sector >>> (8 * i)));
    }
    bufferMapped = !colourRamAtDc00;
    if (!bufferMapped) {
      return null;                                    // rdsec.a does not answer
    }
    if (multiNext >= 0) {
      errors.add("read while the card waits for blocks of a multi-block write");
      return null;
    }
    rdsecs++;
    ByteBuffer buf = ByteBuffer.allocate(BlockDevice.SECTOR_SIZE);
    dev.read(sector & 0xffffffffL, buf);
    byte[] r = new byte[2 + BlockDevice.SECTOR_SIZE];
    System.arraycopy(tag(p, b), 0, r, 0, 2);
    for (int i = 0; i < buf.capacity(); i++) {
      pokeMemory(HyppoSession.SECTOR_BUFFER + i, buf.get(i));
      r[2 + i] = buf.get(i);
    }
    return r;
  }

  private byte[] qspi(byte[] p) {
    Blob b = Blob.QSPI;
    int address = le(p).getInt(b.offset("address"));
    int cmd = p[b.offset("cmd")] & 0xff;
    int seq = le(p).getShort(b.offset("seq")) & 0xffff;
    byte[] data = Arrays.copyOfRange(p, b.offset("data"), b.offset("data") + 512);
    int lastSeq = (peekMemory(HyppoSession.LAST_FLASH) & 0xff) | (peekMemory(HyppoSession.LAST_FLASH + 1) & 0xff) << 8;
    if (seq != lastSeq) {
      if (flashBusy > 0) {
        errors.add("flash command while busy");
        return null;
      }
      int error = 0;
      for (int i = 0; i < 4; i++) {
        pokeMemory(HyppoSession.SECTOR_NUMBER + i, (byte) (address >>> (8 * i)));
      }
      for (int i = 0; i < 512; i++) {
        pokeMemory(HyppoSession.FLASH_BUFFER + i, data[i]);
      }
      byte[] erased = new byte[512];
      Arrays.fill(erased, (byte) 0xff);
      byte[] old = flash.getOrDefault(address, erased);
      flashLog.add(String.format("%02x %07x", cmd, address));
      switch (cmd) {
        case 0x62 -> error = Arrays.equals(old, data) ? 0 : 1;
        case 0x63 -> {
          byte[] now = new byte[512];
          for (int i = 0; i < 512; i++) {
            now[i] = (byte) (old[i] & data[i]);       // programming only clears bits
          }
          if (corruptNextProgram) {
            corruptNextProgram = false;
            now[17] = (byte) ~now[17];
          }
          flash.put(address, now);
        }
        case 0x6a -> {
          flash.keySet().removeIf(k -> k >> 18 == address >> 18);
          flashBusy = 3;
        }
        default -> errors.add("unknown flash command " + cmd);
      }
      pokeMemory(HyppoSession.FLASH_STATUS, (byte) error);
      pokeMemory(HyppoSession.LAST_FLASH, (byte) seq);
      pokeMemory(HyppoSession.LAST_FLASH + 1, (byte) (seq >> 8));
      if (afterFlash != null) {
        afterFlash.run();
      }
    }
    int s = flashBusy > 0 ? 1 : 0;
    int e = peekMemory(HyppoSession.FLASH_STATUS);
    byte[] t = tag(p, b);
    return new byte[] {t[0], t[1], (byte) s, (byte) e, (byte) ~s, (byte) ~e};
  }

  /** flsd.a's requests, as "address sector count multi". */
  public final List<String> flsdLog = Collections.synchronizedList(new ArrayList<>());

  private byte[] flsd(byte[] p) throws IOException {
    Blob b = Blob.FLSD;
    ByteBuffer f = le(p);
    int address = f.getInt(b.offset("address"));
    long sector = f.getInt(b.offset("sector")) & 0xffffffffL;
    int count = p[b.offset("count")] & 0xff;
    boolean multi = p[b.offset("multi")] != 0;
    flsdLog.add(String.format("%07x %d %d %b", address, sector, count, multi));
    if (multiNext >= 0) {
      errors.add("flsd while a multi-block write is open");
    }
    byte[] erased = new byte[512];
    Arrays.fill(erased, (byte) 0xff);
    for (int k = 0; k < count; k++) {
      byte[] d = flash.getOrDefault(address + 512 * k, erased);
      for (int i = 0; i < 512; i++) {
        pokeMemory(HyppoSession.FLASH_BUFFER + i, d[i]);
        pokeMemory(HyppoSession.SECTOR_BUFFER + i, d[i]);
      }
      dev.write(sector + k, ByteBuffer.wrap(d.clone()));
    }
    long last = sector + count - 1;
    for (int i = 0; i < 4; i++) {
      pokeMemory(HyppoSession.SECTOR_NUMBER + i, (byte) (last >>> (8 * i)));
    }
    byte[] t = tag(p, b);
    return new byte[] {t[0], t[1], (byte) count, 0, (byte) ~count, (byte) 0xff};
  }

  private byte[] wrsec(byte[] p) throws IOException {
    Blob b = Blob.WRSEC;
    ByteBuffer f = le(p);
    long sector = f.getInt(b.offset("sector")) & 0xffffffffL;
    int cmd = p[b.offset("cmd")] & 0xff;
    int seq = f.getShort(b.offset("seq")) & 0xffff;
    int lastSeq = (peekMemory(HyppoSession.LAST_WRITE) & 0xff) | (peekMemory(HyppoSession.LAST_WRITE + 1) & 0xff) << 8;
    if (seq != lastSeq) {
      int status = 0x10;                                // SDHC
      if (failNextWrite) {
        failNextWrite = false;
        status |= 0x40;
      } else {
        long at = switch (cmd) {
          case 0x03 -> {
            if (multiNext >= 0) {
              errors.add("single write while a multi-block write is open");
            }
            yield sector;
          }
          case 0x04 -> {
            multiRuns++;
            yield sector;
          }
          case 0x05, 0x06 -> {
            if (multiNext < 0) {
              errors.add("multi-block write continued without a start");
              yield sector;
            }
            if (sector != multiNext) {
              errors.add("block for sector " + sector + " goes to " + multiNext);
            }
            yield multiNext;
          }
          default -> {
            errors.add("wrsec: unknown command " + cmd);
            yield -1L;
          }
        };
        if (at >= 0) {
          var buf = ByteBuffer.wrap(p, b.offset("data"), BlockDevice.SECTOR_SIZE).slice();
          dev.write(at, buf);
          wrsecs++;
        }
        multiNext = cmd == 0x04 || cmd == 0x05 ? at + 1 : -1;
        pokeMemory(HyppoSession.MULTI_OPEN, (byte) (multiNext >= 0 ? 1 : 0));
      }
      pokeMemory(HyppoSession.LAST_WRITE, (byte) seq);
      pokeMemory(HyppoSession.LAST_WRITE + 1, (byte) (seq >> 8));
      pokeMemory(HyppoSession.LAST_WRITE + 2, (byte) status);
      if (afterWrite != null) {
        afterWrite.run();
      }
    }
    int status = peekMemory(HyppoSession.LAST_WRITE + 2) & 0xff;
    byte[] r = new byte[6];
    System.arraycopy(tag(p, b), 0, r, 0, 2);
    r[2] = (byte) status;
    r[4] = (byte) ~status;
    r[5] = (byte) 0xff;
    return r;
  }

  private byte[] regs(byte[] p) {
    Blob b = Blob.REGS;
    int count = p[b.offset("count")] & 0xff;
    if (count >= 0x3f) {
      errors.add("regs: would write $D67F");
      return null;
    }
    for (int i = 0; i < count; i++) {
      pokeMemory(HyppoSession.SHADOW + i, p[b.offset("data") + i]);
    }
    return tag(p, b);
  }

  private int reg(int i) {
    return peekMemory(HyppoSession.SHADOW + i) & 0xff;
  }

  private void setReg(int i, int v) {
    pokeMemory(HyppoSession.SHADOW + i, (byte) v);
  }

  /** call.a: the CPU leaves hypervisor mode with the shadow registers; true for a DOS call. */
  private boolean leave(byte[] p) throws IOException {
    inLoop = false;
    int pc = reg(8) | reg(9) << 8;
    if (pc == Frames.callStubAddress()) {
      dosCall(p);
      return true;
    }
    resumes++;
    boolean clean = true;
    for (int i = 0; i < PROGRAM_REGS.length; i++) {
      clean &= reg(i) == (PROGRAM_REGS[i] & 0xff);
    }
    for (int i = 0; i < programSectorBuffer.length; i++) {
      clean &= peekMemory(HyppoSession.SECTOR_BUFFER + i) == programSectorBuffer[i];
    }
    for (int i = 0; i < 4; i++) {
      clean &= peekMemory(HyppoSession.SECTOR_NUMBER + i) == 0x40 + i;
    }
    for (int i = 0; i < 64; i++) {
      clean &= peekMemory(HyppoSession.NAME_BUFFER + i) == (byte) (0xc0 + i);
    }
    clean &= !bufferMapped;                              // the program had it unmapped
    if (!clean) {
      dirtyResumes++;
    }
    return false;
  }

  /** The stub's {@code sta $d640}: the hypervisor's DOS call, results in the shadow registers. */
  private void dosCall(byte[] p) throws IOException {
    dosCalls++;
    int a = reg(0);
    int x = reg(1);
    int y = reg(2);
    boolean ok;
    int ra = a;
    int rx = x;
    int ry = y;
    int rz = reg(3);
    switch (a) {
      case 0x00 -> { ra = 1; rx = 3; ry = 1; rz = 3; ok = true; }             // version
      case 0x04 -> { ra = cwdDrive; ok = true; }                               // current drive
      case 0x3c -> { cwdCluster = root(); ok = true; }                         // cdroot
      case 0x2e -> {                                                           // setname
        var name = new StringBuilder();
        int at = y << 8;                     // the stub's MAP: below $6000 bank 0 RAM
        while (at < (y << 8) + 64 && peekMemory(at) != 0) {
          name.append((char) (peekMemory(at++) & 0xff));
        }
        ok = y < 0x60 && at < (y << 8) + 64;
        if (ok) {
          dosName = name.toString();
        } else {
          ra = 0x81;                         // name_too_long: no NUL in 64 bytes
        }
      }
      case 0x34 -> {                                                           // findfile
        found = find(dosName);
        ok = found != null;
        if (!ok) {
          ra = 0x88;
        }
      }
      case 0x0c -> {                                                           // chdir
        ok = found != null && found.isDirectory();
        if (ok) {
          cwdCluster = found.firstCluster() == 0 ? root() : found.firstCluster();
        }
      }
      case 0x0a -> {                                                           // getcwd
        ok = cwdSupported;
        if (ok) {
          ra = cwdCluster & 0xff; rx = (cwdCluster >> 8) & 0xff; ry = (cwdCluster >> 16) & 0xff; rz = cwdCluster >>> 24;
        } else {
          ra = 0x81;
        }
      }
      case 0x4a -> {                                                           // attach (DOS 1.3)
        ok = (x & 0x80) != 0;
        if (ok) {
          detaches++;
        } else {
          errors.add("attach $4A without detach (X=$" + Integer.toHexString(x) + ")");
        }
      }
      case 0x40 -> {                                                           // attach drive 0
        DirEntry e = attachAnyName ? null : find(dosName);
        ok = mountSucceeds && (attachAnyName || e != null && e.isRegularFile());
        if (ok) {
          mounted.add(dosName);
        }
      }
      default -> {
        errors.add("unknown DOS call $" + Integer.toHexString(a));
        ok = false;
      }
    }
    setReg(0, ra);
    setReg(1, rx);
    setReg(2, ry);
    setReg(3, rz);
    setReg(7, ok ? reg(7) | 1 : reg(7) & ~1);
  }

  private int root() throws IOException {
    return Fat32Volume.open(dev).root().firstCluster();
  }

  /** The entry {@code name} (long or 8.3 name, ignoring case) in the working directory. */
  private DirEntry find(String name) throws IOException {
    Fat32Volume volume = Fat32Volume.open(dev);
    DirEntry dir = volume.root();
    if (cwdCluster != 0 && cwdCluster != dir.firstCluster()) {
      var path = volume.directoryPath(cwdCluster);
      dir = path.getLast();
    }
    if (name.equals("..")) {
      var path = volume.directoryPath(dir.firstCluster());
      return path.size() < 2 ? volume.root() : path.get(path.size() - 2);
    }
    return volume.list(dir).stream()
        .filter(e -> e.name().equalsIgnoreCase(name) || e.shortName().equalsIgnoreCase(name))
        .findFirst().orElse(null);
  }

  @Override
  public void close() throws IOException {
    running.set(false);
    ch.close();
    try {
      thread.join(1000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
