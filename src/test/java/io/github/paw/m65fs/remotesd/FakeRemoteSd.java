package io.github.paw.m65fs.remotesd;

import io.github.paw.m65fs.block.BlockDevice;
import io.github.paw.m65fs.fat32.DirEntry;
import io.github.paw.m65fs.fat32.Fat32Volume;
import io.github.paw.m65fs.transport.Target;
import io.github.paw.m65fs.transport.WindowProtocol;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Simulates the transfer helper (src/main/asm/helper/helper.a) on {@code [::1]}, backed by a
 * {@link BlockDevice}. It mirrors the helper's state machine (session lock on hello, single vs. batch writes,
 * batch counters, one read batch at a time, read/write mixing) and records every condition where
 * the real helper would call {@code stop_fatal()} in {@link #fatalErrors()} — after which it stops
 * answering, like the real thing.
 *
 * <p>Packets are dropped in both directions with probability {@code loss} and answers duplicated
 * with probability {@code dup}.
 */
public final class FakeRemoteSd implements AutoCloseable {

  private static final int SECTOR = BlockDevice.SECTOR_SIZE;

  /** Memory the client poked (reads see it). */
  private final java.util.Map<Integer, Byte> memory = new java.util.concurrent.ConcurrentHashMap<>();
  private final BlockDevice dev;
  private final DatagramChannel ch;
  private final Thread thread;
  private final AtomicBoolean running = new AtomicBoolean(true);
  private final Random rnd;
  private final double loss;
  private final double dup;
  private final List<String> fatal = Collections.synchronizedList(new ArrayList<>());
  private final List<String> mounted = Collections.synchronizedList(new ArrayList<>());
  /** The version the hello answer reports. */
  public volatile int helperVersion = RemoteSdSession.HELPER_VERSION;
  /** Sessions locked (hellos from an unlocked state) and releases so far. */
  public volatile int hellos;
  public volatile int releases;
  private final List<byte[]> texts = Collections.synchronizedList(new ArrayList<>());

  volatile int modelId = 0x03;
  public volatile int mountStatus = 0;
  /** Freeze slot 0's first sector (0: no slot) and the region list the hypervisor copies out. */
  public volatile long freezeSlotSector = 0;
  public volatile byte[] freezeRegions = {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0, 0, 0, (byte) 0xff};
  /** Whether the simulated hypervisor has trap_dos_getcwd (opcode 0x13 answers an error otherwise). */
  public volatile boolean cwdSupported = true;
  /** The simulated hypervisor's working directory cluster (0 = root) and drive. */
  public volatile int cwdCluster = 0;
  public volatile int cwdDrive = 0;
  public volatile boolean quit;
  /** The last quit asked to stay if nothing frozen can continue ("resume or stay"). */
  public volatile boolean quitStay;
  /** Ignores every packet (the MEGA65 hangs or the cable is pulled). */
  public volatile boolean silent;
  volatile int sectorsWritten;
  volatile int readRequests;

  // session
  private SocketAddress client;
  private InetAddress owner;
  private long lastClientRequest;
  /** A session of the same computer silent for this long counts as ended (helper: 5 s). */
  public volatile Duration staleAfter = Duration.ofSeconds(5);
  public volatile int busyAnswers;
  // write state
  private int currentBatchCounter = 0xff;
  private boolean writeBatchActive;
  private int writeBatchMaxId;
  private int batchLeft;
  private long sectorNumberWrite;
  private final boolean[] slotReceived = new boolean[256];
  private final byte[][] cache = new byte[128][];

  public FakeRemoteSd(BlockDevice dev, double loss, double dup, long seed) throws IOException {
    this.dev = dev;
    this.loss = loss;
    this.dup = dup;
    this.rnd = new Random(seed);
    ch = DatagramChannel.open(StandardProtocolFamily.INET6);
    ch.bind(new InetSocketAddress(InetAddress.getByName("::1"), 0));
    thread = Thread.ofPlatform().daemon().name("fake-remotesd").start(this::run);
  }

  public Target target() throws IOException {
    var local = (InetSocketAddress) ch.getLocalAddress();
    return new Target((Inet6Address) local.getAddress(), local.getPort(), null);
  }

  public List<String> fatalErrors() {
    return List.copyOf(fatal);
  }

  public List<String> mounted() {
    return List.copyOf(mounted);
  }

  /** The log on the helper's screen, as screen codes turned back into text (lower case set). */
  public List<String> texts() {
    synchronized (texts) {
      return texts.stream().map(b -> {
        StringBuilder sb = new StringBuilder();
        for (byte c : b) {
          int v = c & 0xff;
          sb.append((char) (v >= 1 && v <= 26 ? 'a' + v - 1 : v));
        }
        return sb.toString();
      }).toList();
    }
  }

  private void run() {
    ByteBuffer buf = ByteBuffer.allocate(2048);
    while (running.get()) {
      try {
        buf.clear();
        SocketAddress from = ch.receive(buf);
        buf.flip();
        byte[] p = new byte[buf.remaining()];
        buf.get(p);
        if (silent || !fatal.isEmpty() || rnd.nextDouble() < loss) {
          continue;
        }
        handle(p, from);
      } catch (IOException e) {
        if (running.get()) {
          fatal.add("I/O: " + e);
        }
      }
    }
  }

  private void handle(byte[] p, SocketAddress from) throws IOException {
    if (p.length < 7 || p[0] != 'm' || p[1] != 'r' || p[2] != 'e' || p[3] != 'q') {
      return;
    }
    int op = p[6] & 0xff;
    if (op == Request.OP_HELLO) {
      hello(p, from);
      return;
    }
    if (client == null || !client.equals(from)) {
      return; // only the session's client
    }
    lastClientRequest = System.nanoTime();
    switch (op) {
      case Request.OP_RELEASE -> {
        reply(header(p, 7), from);
        client = null;
        releases++;
      }
      case Request.OP_QUIT -> {
        quit = true;
        quitStay = p.length > 7 && p[7] == 1;
        reply(header(p, 7), from);
        // the MEGA65 resets; the next session starts a new helper, owned by nobody
        client = null;
        owner = null;
        currentBatchCounter = 0xff;
        writeBatchActive = false;
      }
      case Request.OP_READ_MEMORY -> {
        if (p.length != 12) {
          return;
        }
        int n = (p[7] & 0xff) + 1;
        int addr = (int) WindowProtocol.le32(p, 8);
        byte[] r = header(p, 12 + n);
        System.arraycopy(p, 7, r, 7, 5);
        for (int i = 0; i < n; i++) {
          r[12 + i] = memory.getOrDefault(addr + i, (byte) (addr + i == RemoteSdSession.MODEL_ID_ADDRESS ? modelId : 0));
        }
        reply(r, from);
      }
      case Request.OP_WRITE_MEMORY -> {
        int n = (p[7] & 0xff) + 1;
        if (p.length != 12 + n || n > 128) {
          return;
        }
        int addr = (int) WindowProtocol.le32(p, 8);
        for (int i = 0; i < n; i++) {
          memory.put(addr + i, p[12 + i]);
        }
        byte[] r = header(p, 12);
        System.arraycopy(p, 7, r, 7, 5);
        reply(r, from);
      }
      case Request.OP_MOUNT -> {
        int end = 7;
        while (end < p.length && p[end] != 0) {
          end++;
        }
        if (end == p.length) {
          return; // not null-terminated
        }
        mounted.add(new String(p, 7, end - 7, java.nio.charset.StandardCharsets.ISO_8859_1));
        byte[] r = header(p, 8);
        r[7] = (byte) mountStatus;
        cwdCluster = rootCluster(); // the helper's mount changes to the root directory
        reply(r, from);
      }
      case Request.OP_FREEZE_SLOT -> {
        if (p.length != 7) {
          return;
        }
        byte[] r = header(p, 12 + 256);
        r[7] = 0;
        WindowProtocol.putLe32(r, 8, freezeSlotSector);
        System.arraycopy(freezeRegions, 0, r, 12, Math.min(256, freezeRegions.length));
        reply(r, from);
      }
      case Request.OP_CWD -> cwd(p, from);
      case Request.OP_TEXT -> {
        if (p.length < 9 || p.length > 9 + Request.Text.COLUMNS) {
          return;
        }
        byte[] line = java.util.Arrays.copyOfRange(p, 9, p.length);
        if (p[8] == 1 && !texts.isEmpty()) {
          texts.removeLast();
        }
        texts.add(line);
        reply(header(p, 7), from);
      }
      case Request.OP_READ_SECTORS -> readSectors(p, from);
      case Request.OP_WRITE_SECTOR -> writeSector(p, from);
      default -> { }
    }
  }

  /** Like the helper: the session's client, the owner (a computer), or busy. */
  private void hello(byte[] p, SocketAddress from) throws IOException {
    InetAddress computer = ((InetSocketAddress) from).getAddress();
    int busyStatus = 0;
    if (client != null && !client.equals(from)) {
      if (!((InetSocketAddress) client).getAddress().equals(computer)) {
        busyStatus = 2;
      } else if (System.nanoTime() - lastClientRequest < staleAfter.toNanos()) {
        busyStatus = 1;
      }
    } else if (client == null && owner != null && !owner.equals(computer)) {
      busyStatus = 3;
    }
    if (busyStatus != 0) {
      busyAnswers++;
      byte[] r = header(p, 25);
      r[7] = (byte) helperVersion;
      r[8] = (byte) busyStatus;
      System.arraycopy(owner.getAddress(), 0, r, 9, 16);
      reply(r, from);
      return;
    }
    if (!from.equals(client)) {
      // a new session, perhaps not the first of this helper: no earlier batch counts
      currentBatchCounter = 0xff;
      writeBatchActive = false;
      hellos++;
    }
    client = from;
    owner = computer;
    lastClientRequest = System.nanoTime();
    byte[] r = header(p, 8);
    r[7] = (byte) helperVersion;
    reply(r, from);
  }

  /** Simulates another computer ({@code fe80::99}) that owns the idle helper. */
  public void reservedForAnotherComputer() {
    owner = ANOTHER_COMPUTER.getAddress();
    client = null;
  }

  /** Simulates a session of another computer ({@code fe80::99}) that is running. */
  public void sessionOfAnotherComputer() {
    owner = ANOTHER_COMPUTER.getAddress();
    client = ANOTHER_COMPUTER;
    lastClientRequest = System.nanoTime();
  }

  static final InetSocketAddress ANOTHER_COMPUTER = new InetSocketAddress(
      InetAddress.ofLiteral("fe80::99"), 4510);

  /**
   * Like the hypervisor: cdroot, then setname/findfile/chdir for each name, compared ignoring case
   * with the long name if there is one, otherwise with the 8.3 name.
   */
  private void cwd(byte[] p, SocketAddress from) throws IOException {
    if (p.length < 8 || p[7] > 1 || (p[7] == 1 && (p.length < 9 || p[p.length - 1] != 0))) {
      return;
    }
    byte[] r = header(p, 13);
    int status = cwdSupported ? 0 : 0x81;
    if (status == 0 && p[7] == 1) {
      Fat32Volume volume = Fat32Volume.open(dev);
      DirEntry cur = volume.root();
      String path = new String(p, 8, p.length - 9, java.nio.charset.StandardCharsets.ISO_8859_1);
      for (String n : path.split("/")) {
        if (n.isEmpty()) {
          continue;
        }
        DirEntry d = cur;
        cur = volume.list(d).stream().filter(e -> e.name().equalsIgnoreCase(n)).findFirst().orElse(null);
        if (cur == null || !cur.isDirectory()) {
          status = 0x88; // file not found
          break;
        }
      }
      if (cur != null) {
        cwdCluster = cur.firstCluster();
      }
    }
    r[7] = (byte) status;
    if (status == 0) {
      r[8] = (byte) cwdDrive;
      for (int i = 0; i < 4; i++) {
        r[9 + i] = (byte) (cwdCluster >>> (8 * i));
      }
    }
    reply(r, from);
  }

  /** The root directory cluster, or 0 if the device holds no FAT32 file system. */
  private int rootCluster() {
    try {
      return Fat32Volume.open(dev).root().firstCluster();
    } catch (IOException | RuntimeException e) {
      return 0;
    }
  }

  private void readSectors(byte[] p, SocketAddress from) throws IOException {
    if (writeBatchActive) {
      fatal.add("error: read/write requests mixed up");
      return;
    }
    if (p.length != 13) {
      return;
    }
    if (p[8] != 0) {
      fatal.add("error: sector count > 255 not supported");
      return;
    }
    int n = (p[7] & 0xff) + 1;
    if (n > 128) {
      fatal.add("batchleft out of bounds");
      return;
    }
    readRequests++;
    long sector = WindowProtocol.le32(p, 9);
    int seq = WindowProtocol.le16(p, 4);
    for (int i = 0; i < n; i++) {
      ByteBuffer data = ByteBuffer.allocate(SECTOR);
      dev.read(sector + i, data);
      byte[] r = new byte[13 + SECTOR];
      r[0] = 'm'; r[1] = 'r'; r[2] = 's'; r[3] = 'p';
      WindowProtocol.putLe16(r, 4, seq + i);
      r[6] = Request.OP_READ_SECTORS;
      WindowProtocol.putLe32(r, 9, sector + i);
      System.arraycopy(data.array(), 0, r, 13, SECTOR);
      reply(r, from);
    }
  }

  private void writeSector(byte[] p, SocketAddress from) throws IOException {
    if (p.length != 14 + SECTOR) {
      return;
    }
    int counter = p[7] & 0xff;
    int nm1 = p[8] & 0xff;
    int slot = p[9] & 0xff;
    long start = WindowProtocol.le32(p, 10);
    byte[] data = Arrays.copyOfRange(p, 14, 14 + SECTOR);

    if (nm1 == 0) {
      if (writeBatchActive) {
        if (outdated(currentBatchCounter, counter)) {
          return; // late retransmit of an old batch: ignored, no answer
        }
        fatal.add("error: single/multi write conflict");
        return;
      }
      if (outdated(currentBatchCounter, counter)) {
        return; // late retransmission: the host has the answer already, ignored
      }
      currentBatchCounter = counter;
      dev.write(start + slot, ByteBuffer.wrap(data));
      sectorsWritten++;
      byte[] r = header(p, 14);
      r[7] = (byte) counter;
      r[8] = 0;
      r[9] = 0;
      WindowProtocol.putLe32(r, 10, start + slot);
      reply(r, from);
      return;
    }

    if (!writeBatchActive) {
      if (counter != currentBatchCounter) {
        int size = nm1 + 1;
        if (size < 2 || size > 128) {
          fatal.add("error: batch size out of bounds");
          return;
        }
        writeBatchActive = true;
        writeBatchMaxId = nm1;
        batchLeft = size;
        sectorNumberWrite = start;
        currentBatchCounter = counter;
        Arrays.fill(slotReceived, false);
      }
    }
    if (counter == currentBatchCounter && writeBatchActive) {
      if (slot > writeBatchMaxId) {
        fatal.add("error: slots written out of bounds");
        return;
      }
      if (slotReceived[slot]) {
        if (!Arrays.equals(cache[slot], data)) {
          fatal.add("duplicate packet with different data");
          return;
        }
      } else {
        slotReceived[slot] = true;
        cache[slot] = data;
        if (--batchLeft == 0) {
          for (int i = 0; i <= writeBatchMaxId; i++) {
            dev.write(sectorNumberWrite + i, ByteBuffer.wrap(cache[i]));
            sectorsWritten++;
          }
          writeBatchActive = false;
        }
      }
    }
    byte[] r = header(p, 14);
    r[7] = (byte) counter;
    r[8] = (byte) nm1;
    r[9] = (byte) slot;
    WindowProtocol.putLe32(r, 10, start);
    reply(r, from);
  }

  static boolean outdated(int previous, int received) {
    if (received == previous) {
      return false;
    }
    return ((previous - received) & 0xff) < 0x80;
  }

  private static byte[] header(byte[] request, int len) {
    byte[] r = new byte[len];
    r[0] = 'm'; r[1] = 'r'; r[2] = 's'; r[3] = 'p';
    r[4] = request[4];
    r[5] = request[5];
    r[6] = request[6];
    return r;
  }

  private void reply(byte[] r, SocketAddress to) throws IOException {
    if (rnd.nextDouble() < loss) {
      return;
    }
    ch.send(ByteBuffer.wrap(r), to);
    if (rnd.nextDouble() < dup) {
      ch.send(ByteBuffer.wrap(r), to);
    }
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
