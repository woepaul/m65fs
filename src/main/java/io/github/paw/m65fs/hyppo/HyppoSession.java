package io.github.paw.m65fs.hyppo;

import io.github.paw.m65fs.block.BlockDevice;
import io.github.paw.m65fs.transport.Mega65BusyException;
import io.github.paw.m65fs.transport.Mega65TimeoutException;
import io.github.paw.m65fs.transport.Target;
import io.github.paw.m65fs.transport.UdpLink;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.net.Inet6Address;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * A session with the frame loop in hypervisor mode (src/main/asm/hyppo/), on a core with the
 * run-and-continue trap: one trigger freezes the running program, requests read and write
 * memory and SD sectors and make hypervisor DOS calls, and {@link #close()} lets the program
 * continue where it stopped. Nothing of the program is changed: its SD sector buffer and sector
 * number and its registers are saved at the start and restored at the end.
 *
 * <p>Every request carries a tag that comes back in its reply, and is repeated when the reply
 * does not come (all requests can be repeated). Not thread-safe beyond the synchronized methods.
 */
public final class HyppoSession implements AutoCloseable {

  private static final Logger LOG = System.getLogger(HyppoSession.class.getName());

  /** The frozen program's registers (A, X, Y, Z, B, SP, P, PC, MAP, CPU port, I/O mode). */
  public static final int SHADOW = 0xffd3640;
  private static final int SHADOW_SIZE = 19;
  /** The SD controller's sector buffer and sector number ($D681-$D684). */
  public static final int SECTOR_BUFFER = 0xffd6e00;
  public static final int SECTOR_NUMBER = 0xffd3681;
  /** The border colour register; grey while the loop runs, the program's is at {@link #SAVED_BORDER}. */
  public static final int BORDER = 0xffd3020;
  /** loop.a's BORDER ($BE5F in HYPPO RAM): restored to $D020 when the program continues. */
  public static final int SAVED_BORDER = 0xfffbe5f;
  /** wrsec.a's MULTI ($BE5E): nonzero while a multi-block write is open, kept across sessions. */
  public static final int MULTI_OPEN = 0xfffbe5e;
  /** wrsec.a's LAST ($BE68): the number of the last write done. */
  public static final int LAST_WRITE = 0xfffbe68;

  /** Where notes for the user go (the CLI prints them as one line); default: the log. */
  private static volatile java.util.function.Consumer<String> notices = m -> LOG.log(Level.WARNING, m);

  /** Sets where notes for the user go (things repaired on the way, worth knowing about). */
  public static void setNoticeHandler(java.util.function.Consumer<String> handler) {
    notices = java.util.Objects.requireNonNull(handler);
  }

  /** Sessions to close when the program is stopped (Ctrl-C). */
  private static final java.util.Set<HyppoSession> OPEN = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private static final java.util.concurrent.atomic.AtomicBoolean HOOK = new java.util.concurrent.atomic.AtomicBoolean();
  /** The SD controller's command / status register; status bit 3: buffer mapped at $DE00. */
  public static final int SD_CONTROL = 0xffd3680;
  /**
   * Where setname reads a file name from (Y = its page): the frozen program's RAM, saved before
   * the first name and restored on close. setname reads up to 64 bytes.
   */
  public static final int NAME_BUFFER = 0x5f00;
  private static final int NAME_SIZE = 64;

  /**
   * The first wait for a reply; it doubles with every repetition (a round trip takes 0.2 ms,
   * an SD command a few ms, rarely much more).
   */
  private static final Duration REPLY_TIMEOUT = Duration.ofMillis(20);
  private static final int ATTEMPTS = 7;
  /** The loop leaves by itself after about 4 s without a request. */
  private static final Duration WATCHDOG = Duration.ofMillis(4500);
  private static final int TRIGGER_ATTEMPTS = 3;
  /**
   * After a trigger, RX stays blocked until the bootstrap has ACKed the trap: requests sent at
   * once would be lost.
   */
  /** How long {@link #answers} and {@link #romHeader} wait for the loop's "ready" after a trigger. */
  private static final Duration READY_TIMEOUT = Duration.ofSeconds(1);
  /**
   * A "ready" later than this may have left a second trap behind (again.a): the core signals a
   * trigger again after 84 ms.
   */
  private static final Duration LATE = Duration.ofMillis(60);
  private static final int AGAIN_ATTEMPTS = 5;
  private static final Duration AGAIN_REPLY = Duration.ofMillis(50);
  /**
   * How long a DOS call may take (the stub reports its end). Without the report the host must
   * not trigger: a trigger while the CPU is in the hypervisor's trap blocks the RX window.
   */
  private static final Duration CALL_TIMEOUT = Duration.ofSeconds(3);
  /** The first wait for a DOS call's "done" (calls take ~1 ms, attach ~200 ms), then the call frame again. */
  private static final Duration CALL_FIRST_WAIT = Duration.ofMillis(500);

  private final UdpLink link;
  private final Frames frames;
  private final boolean multicast;
  private int tag;
  private byte[] programRegs;
  private byte[] programSectorBuffer;
  private byte[] programSectorNumber;
  private byte[] programNameBuffer;
  private boolean closed;
  private IOException failure;
  private long retransmissions;
  private Duration replyTimeout = REPLY_TIMEOUT;
  /** M65_STATS=1: per kind of request the count and time, printed to stderr on close. */
  private final java.util.Map<String, long[]> stats =
      System.getenv("M65_STATS") != null ? new java.util.LinkedHashMap<>() : null;
  private final long started = System.nanoTime();
  private Duration watchdog = WATCHDOG;
  /** Held while the session is open: the next session on this computer waits for it. */
  private SessionLock lock;

  private HyppoSession(UdpLink link, Frames frames, boolean multicast) {
    this.link = link;
    this.frames = frames;
    this.multicast = multicast;
  }

  /**
   * Whether the frame loop answers on {@code target} within {@code timeout}: one trigger and one
   * peek, then the program continues (nothing of it is changed: a peek touches no registers).
   *
   * @throws Mega65BusyException if another session on this computer does not end in time
   */
  public static boolean answers(Target target, Duration timeout) throws Mega65BusyException {
    try (SessionLock lock = SessionLock.acquire(target); UdpLink link = UdpLink.open(target)) {
      var s = new HyppoSession(link, frames(target, link.localPort()), target.networkInterface() != null);
      s.replyTimeout = timeout;
      if (!s.trigger(READY_TIMEOUT)) {
        return false;                // no request: see start()
      }
      s.exchange(t -> s.frames.peek(SHADOW, 1, t), 1, 1, "probe");
      s.send(s.frames.call(s.nextTag()));
      return true;
    } catch (Mega65BusyException e) {
      throw e;                                               // it is there
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  /**
   * The first 32 bytes of the ROM in RAM on {@code target} ($20000, for
   * {@link io.github.paw.m65fs.launch.RomInfo#ofHeader}): one trigger and one peek, then the
   * program continues. Empty if the frame loop does not answer the trigger: a core without the
   * run-and-continue trap (where that trigger has started {@code ETHLOAD.M65}).
   *
   * @throws Mega65BusyException if another session on this computer does not end in time
   */
  public static java.util.Optional<byte[]> romHeader(Target target) throws IOException {
    try (SessionLock lock = SessionLock.acquire(target); UdpLink link = UdpLink.open(target)) {
      var s = new HyppoSession(link, frames(target, link.localPort()), target.networkInterface() != null);
      if (!s.trigger(READY_TIMEOUT)) {
        return java.util.Optional.empty();   // no request: see start()
      }
      byte[] header = s.exchange(t -> s.frames.peek(ROM_ADDRESS, 32, t), 32, "rom");
      s.send(s.frames.call(s.nextTag()));    // the program continues (a peek changes nothing)
      return java.util.Optional.of(header);
    }
  }

  /** Freezes the program on {@code target} and saves its state. */
  public static HyppoSession connect(Target target) throws IOException {
    return connect(target, WATCHDOG);
  }

  /** As above; {@code watchdog}: how long to wait before repeating an unanswered trigger. */
  static HyppoSession connect(Target target, Duration watchdog) throws IOException {
    SessionLock lock = SessionLock.acquire(target);
    UdpLink link;
    try {
      link = UdpLink.open(target);
    } catch (IOException | RuntimeException e) {
      lock.close();
      throw e;
    }
    try {
      var s = new HyppoSession(link, frames(target, link.localPort()), target.networkInterface() != null);
      s.lock = lock;
      s.watchdog = watchdog;
      s.start();
      if (HOOK.compareAndSet(false, true)) {
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("m65-session").unstarted(() -> {
          for (HyppoSession open : OPEN) {
            open.abort();
            try {
              open.close();   // waits for the request under way: a multi-block write ends first
            } catch (IOException e) {
              LOG.log(Level.DEBUG, "closing on exit: {0}", e.toString());
            }
          }
        }));
      }
      OPEN.add(s);
      return s;
    } catch (IOException | RuntimeException e) {
      link.close();
      lock.close();
      throw e;
    }
  }

  private static Frames frames(Target target, int pcPort) throws IOException {
    byte[] m65Ip = target.address().getAddress();
    NetworkInterface nif = target.networkInterface();
    if (nif == null) {
      // a simulated MEGA65 on the loopback interface: it ignores the reply headers, but checks
      // the MAC address in triggers and requests as a MEGA65 does
      return new Frames(new byte[6], new byte[16], Frames.macOfLinkLocal(m65Ip), m65Ip, pcPort);
    }
    byte[] mac = nif.getHardwareAddress();
    byte[] pcIp = nif.inetAddresses().filter(a -> a instanceof Inet6Address i && i.isLinkLocalAddress())
        .findFirst().map(a -> a.getAddress())
        .orElseThrow(() -> new IOException("No IPv6 link-local address on " + nif.getName()));
    if (mac == null || mac.length != 6) {
      throw new IOException("No MAC address on " + nif.getName());
    }
    return new Frames(mac, pcIp, Frames.macOfLinkLocal(m65Ip), m65Ip, pcPort);
  }

  public Target target() {
    return link.target();
  }

  public long retransmissions() {
    return retransmissions;
  }

  /** Trigger until the loop answers, then save the program's state. */
  private void start() throws IOException {
    for (int attempt = 1; ; attempt++) {
      try {
        if (!trigger(attempt < TRIGGER_ATTEMPTS ? watchdog : READY_TIMEOUT)) {
          // no request unless the loop has said it runs: a core without the trap has started
          // ETHLOAD.M65, which would run the requests as its own code and crash the MEGA65
          throw new Mega65TimeoutException("No answer to the trigger");
        }
        programRegs = exchange(t -> frames.peek(SHADOW, SHADOW_SIZE, t), SHADOW_SIZE, 3, "trigger");
        break;
      } catch (Mega65TimeoutException e) {
        if (attempt == TRIGGER_ATTEMPTS) {
          throw new Mega65TimeoutException("MEGA65 at " + target() + " does not answer the trigger"
              + ". Is remote mode on? Is it a core with the run-and-continue trap?");
        }
        // lost, or it reached a loop already running (a second trigger blocks its RX until
        // its watchdog lets it go): that has been waited out
        LOG.log(Level.DEBUG, "no answer to trigger {0}", attempt);
      }
    }
    if (((programRegs[8] & 0xff) | (programRegs[9] & 0xff) << 8) == Frames.callStubAddress()) {
      // an earlier session ended inside a DOS call: the program's registers are gone with it
      throw new IOException("The MEGA65 at " + target() + " was left in a DOS call by an earlier session;"
          + " reset it");
    }
    programSectorBuffer = peek(SECTOR_BUFFER, BlockDevice.SECTOR_SIZE);
    programSectorNumber = peek(SECTOR_NUMBER, 4);
    if (peek(MULTI_OPEN, 1)[0] != 0) {
      notices.accept("the SD card was left in a multi-block write by an earlier session; reset it");
      repairSd();
    }
    LOG.log(Level.DEBUG, "frame loop on {0}; program PC ${1}", target(),
        Integer.toHexString((programRegs[8] & 0xff) | (programRegs[9] & 0xff) << 8));
  }

  /**
   * The paused program's registers as the trigger saved them (the hypervisor's shadow of
   * $D640-$D652: A, X, Y, Z, B, SP, P, PC, MAP, CPU port): a copy.
   */
  public synchronized byte[] programRegisters() throws IOException {
    ensureOpen();
    return programRegs.clone();
  }

  /**
   * Sets the registers the program continues with when the session ends (as
   * {@link #programRegisters} gives them).
   */
  public synchronized void setProgramRegisters(byte[] regs) throws IOException {
    ensureOpen();
    if (regs.length != SHADOW_SIZE) {
      throw new IllegalArgumentException("Registers: " + SHADOW_SIZE + " bytes, not " + regs.length);
    }
    programRegs = regs.clone();
  }

  /** Reads {@code count} bytes of MEGA65 memory (28-bit address). */
  public synchronized byte[] peek(int address, int count) throws IOException {
    ensureOpen();
    byte[] out = new byte[count];
    guarded(() -> {
      for (int done = 0; done < count; ) {
        int a = address + done;
        int n = Frames.piece(a, count - done, Frames.MAX_PEEK);
        System.arraycopy(exchange(t -> frames.peek(a, n, t), n, "peek"), 0, out, done, n);
        done += n;
      }
      if (covers(address, count, BORDER)) {        // the program's border, not the loop's grey
        out[BORDER - address] = exchange(t -> frames.peek(SAVED_BORDER, 1, t), 1, "peek")[0];
      }
    });
    return out;
  }

  /** Writes MEGA65 memory (28-bit address). */
  public synchronized void poke(int address, byte[] data) throws IOException {
    ensureOpen();
    guarded(() -> {
      pokePieces(address, data, "poke");
      if (covers(address, data.length, BORDER)) {  // else the loop's exit restores the old one
        byte[] b = {data[BORDER - address]};
        exchange(t -> frames.poke(SAVED_BORDER, b, t), 0, "poke");
      }
    });
  }

  private void pokePieces(int address, byte[] data, String what) throws IOException {
    for (int done = 0; done < data.length; ) {
      int a = address + done;
      int n = Frames.piece(a, data.length - done, Frames.MAX_POKE);
      byte[] part = Arrays.copyOfRange(data, done, done + n);
      exchange(t -> frames.poke(a, part, t), 0, what);
      done += n;
    }
  }

  // ---------------------------------------------------------------- status line

  /** A status line appears after this long: short sessions show none (no flicker, no delay). */
  Duration statusDelay = Duration.ofMillis(300);
  Duration statusInterval = Duration.ofMillis(500);
  private String statusText;
  private java.util.function.Supplier<String> statusRight;
  private long statusNext;
  /** The row of the screen the line is on, and what the program had there; null: not shown. */
  private StatusLine row;
  private byte[] rowChars;
  private byte[] rowColours;
  private byte[] rowShown;
  /** The program's $D070, and its colours in the bank used (text, background: red, green, blue). */
  private byte[] rowBanks;
  private byte[][] rowPalette;

  /**
   * Shows {@code text} in the top row of the MEGA65's screen while the program is paused, with
   * {@code right} (asked twice a second) at its right end; null ends it. It appears with a sector
   * transfer 0.3 s after the first call or later, only on text screens with the ROM's font, and
   * the row is restored when the session ends.
   */
  public synchronized void showStatus(String text, java.util.function.Supplier<String> right) throws IOException {
    ensureOpen();
    if (text == null) {
      hideStatus();
    } else if (statusText == null) {
      statusNext = System.nanoTime() + statusDelay.toNanos();
    }
    statusText = text;
    statusRight = right;
  }

  /** Puts the program's row back now (e.g. to look at its memory); the line comes back later. */
  public synchronized void hideStatus() throws IOException {
    ensureOpen();
    guarded(this::restoreRow);
    statusNext = System.nanoTime() + statusInterval.toNanos();
  }

  private void restoreRow() throws IOException {
    if (row != null) {
      pokePieces(row.screen(), rowChars, "status");
      pokePieces(row.colours(), rowColours, "status");
      if (rowPalette != null) {
        pokePalette(StatusLine.TEXT_COLOUR, rowPalette[0]);
        pokePalette(row.background(), rowPalette[1]);
      }
      if (rowBanks != null) {
        pokePieces(StatusLine.PALETTE_BANKS, rowBanks, "status");
      }
      rowPalette = null;
      rowBanks = null;
      row = null;
    }
  }

  private byte[] peekPalette(int colour) throws IOException {
    byte[] rgb = new byte[3];
    for (int i = 0; i < 3; i++) {
      rgb[i] = peek(StatusLine.PALETTE + (i << 8) + colour, 1)[0];
    }
    return rgb;
  }

  private void pokePalette(int colour, byte... rgb) throws IOException {
    for (int i = 0; i < 3; i++) {
      pokePieces(StatusLine.PALETTE + (i << 8) + colour, new byte[] {rgb[i]}, "status");
    }
  }

  /** Between transfers (never inside a multi-block write): draws the line if it is due. */
  private void drawStatus() throws IOException {
    if (statusText == null || aborting || System.nanoTime() - statusNext < 0) {
      return;
    }
    guarded(() -> {
      if (row == null) {
        StatusLine r = StatusLine.of(this::peek);
        if (r == null) {
          statusNext = Long.MAX_VALUE / 2 + System.nanoTime();   // no text screen: never
          return;
        }
        rowChars = peek(r.screen(), r.columns());
        rowColours = peek(r.colours(), r.columns());
        rowShown = null;
        row = r;                                                // from here on close restores it
        if (r.bank() >= 0) {
          rowBanks = peek(StatusLine.PALETTE_BANKS, 1);
          pokePieces(StatusLine.PALETTE_BANKS, new byte[] {r.paletteBanks(rowBanks[0])}, "status");
          rowPalette = new byte[][] {peekPalette(StatusLine.TEXT_COLOUR), peekPalette(r.background())};
          pokePalette(StatusLine.TEXT_COLOUR, (byte) 0xff, (byte) 0, (byte) 0);
          pokePalette(r.background(), (byte) 0, (byte) 0, (byte) 0);
        }
        byte[] colours = new byte[r.columns()];
        Arrays.fill(colours, r.colour());
        pokePieces(r.colours(), colours, "status");
      }
      byte[] line = row.render(statusText, statusRight == null ? "" : statusRight.get());
      if (!Arrays.equals(line, rowShown)) {
        pokePieces(row.screen(), line, "status");
        rowShown = line;
      }
      statusNext = System.nanoTime() + statusInterval.toNanos();
    });
  }

  /**
   * Whether rdsec.a works (the SD buffer can be mapped at $DE00): null until the first sector
   * read finds out. {@link #programBufferMapped}: the mapping when the program stopped.
   */
  private Boolean rdsec;
  private boolean programBufferMapped;

  /** Sectors per rdsec.a request: the card reads the next while one goes out. */
  private static final int MAX_RUN = 32;
  /** Time allowed per sector of a run, on top of the reply timeout (they take ~0.5 ms). */
  private static final long RUN_SECTOR_NANOS = Duration.ofMillis(1).toNanos();

  /** {@code count} sectors with rdsec.a; lost answers are asked for again. */
  private byte[][] readRun(long first, int count) throws IOException {
    long t0 = System.nanoTime();
    byte[][] got = new byte[count][];
    for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
      int lo = 0;
      while (got[lo] != null) {
        lo++;
      }
      int hi = count - 1;
      while (got[hi] != null) {
        hi--;
      }
      if (attempt > 0) {
        retransmissions++;
      }
      int c = hi - lo + 1;
      int base = tagBlock(c);
      send(frames.rdsec(first + lo, c, base));
      long deadline = System.nanoTime() + (replyTimeout.toNanos() << attempt) + c * RUN_SECTOR_NANOS;
      if (awaitRun(base, c, got, lo, deadline)) {
        count("read sector (rdsec)", t0);
        return got;
      }
    }
    throw new Mega65TimeoutException("No answer from the MEGA65 at " + target() + " (read sector)");
  }

  /** Tags {@code t .. t + n - 1} with the same high byte (rdsec.a adds to the low byte). */
  private int tagBlock(int n) {
    int t = (tag + 1) & 0xffff;
    if ((t & 0xff) + n > 0x100) {
      t = (t + 0x100) & 0xff00;
    }
    tag = (t + n - 1) & 0xffff;
    return t;
  }

  /** Collects the answers tagged {@code base + k} into {@code got[at + k]}: true when all are in. */
  private boolean awaitRun(int base, int n, byte[][] got, int at, long deadline) throws IOException {
    for (long left; (left = deadline - System.nanoTime()) > 0; ) {
      link.awaitReadable(left);
      for (ByteBuffer rx; (rx = link.poll()) != null; ) {
        int k = ((rx.getShort(0) & 0xffff) - base) & 0xffff;
        if (k < n && rx.remaining() >= 2 + BlockDevice.SECTOR_SIZE && got[at + k] == null) {
          byte[] data = new byte[BlockDevice.SECTOR_SIZE];
          rx.get(2, data);
          got[at + k] = data;
        }
      }
      boolean all = true;
      for (byte[] g : got) {
        all &= g != null;
      }
      if (all) {
        return true;
      }
    }
    return false;
  }

  private static boolean covers(int address, int count, int at) {
    return at >= address && at - address < count;
  }

  /** Reads {@code dst.remaining() / 512} sectors starting at {@code lba}. */
  public synchronized void readSectors(long lba, ByteBuffer dst) throws IOException {
    ensureOpen();
    drawStatus();
    int n = BlockDevice.sectors(lba, dst);
    guarded(() -> {
      if (rdsec == null) {
        // the controller refuses to map while the program has colour RAM at $DC00 or C64 I/O
        programBufferMapped = (peek(SD_CONTROL, 1)[0] & 0x08) != 0;
        poke(SD_CONTROL, new byte[] {(byte) 0x81});
        rdsec = (peek(SD_CONTROL, 1)[0] & 0x08) != 0;
      }
      for (int i = 0; i < n; i++) {
        if (aborting) {
          throw new InterruptedIOException("Interrupted");
        }
        long sector = lba + i;
        if (rdsec) {
          int c = Math.min(MAX_RUN, n - i);
          for (byte[] s : readRun(sector, c)) {
            dst.put(s);
          }
          i += c - 1;
          continue;
        }
        exchange(t -> frames.sdcmd(sector, 0x41, 0x02, t), 0, "read sector");
        for (int half = 0; half < 2; half++) {
          int a = SECTOR_BUFFER + half * 256;
          dst.put(exchange(t -> frames.peek(a, 256, t), 256, "read sector"));
        }
      }
    });
  }

  /**
   * Writes {@code src.remaining() / 512} sectors starting at {@code lba}: more than one as a
   * multi-block write (the card commits them together: about three times as fast). Stopped
   * (Ctrl-C) in the middle, the run ends with the next sector as its last block.
   */
  public synchronized void writeSectors(long lba, ByteBuffer src) throws IOException {
    ensureOpen();
    drawStatus();
    int n = BlockDevice.sectors(lba, src);
    guarded(() -> {
      if (writeSeq < 0) {
        byte[] last = peek(LAST_WRITE, 2);
        writeSeq = (last[0] & 0xff) | (last[1] & 0xff) << 8;
      }
      boolean open = false;
      try {
        for (int i = 0; i < n; i++) {
          if (aborting && !open) {
            throw new InterruptedIOException("Interrupted");
          }
          byte[] sector = new byte[BlockDevice.SECTOR_SIZE];
          src.get(sector);
          int cmd = n == 1 ? 0x03 : i == 0 ? 0x04 : i == n - 1 ? 0x06 : 0x05;
          boolean stop = aborting && cmd == 0x05;
          if (stop) {
            cmd = 0x06;
          }
          open = cmd == 0x04 || cmd == 0x05;
          writeSector(lba + i, cmd, sector);
          if (stop) {
            throw new InterruptedIOException("Interrupted");
          }
        }
      } catch (IOException e) {
        if (open) {
          try {
            repairSd();                  // don't leave the card waiting for blocks
          } catch (IOException e2) {
            e.addSuppressed(e2);
          }
        }
        throw e;
      }
    });
  }

  private void writeSector(long sector, int cmd, byte[] data) throws IOException {
    writeSeq = (writeSeq + 1) & 0xffff;
    int seq = writeSeq;
    byte[] r = exchange(t -> frames.wrsec(sector, cmd, seq, data, t), 4, "write sector");
    int status = r[0] & 0xff;
    if ((r[2] & 0xff) != (~status & 0xff)) {
      throw new IOException("Garbled answer to an SD card write");
    }
    if ((status & 0x60) != 0) {
      throw new IOException(String.format("SD card write error at sector %d (status $%02x)", sector, status));
    }
  }

  /** HYPPO's SD reset sequence ($00, $01, wait until ready); clears wrsec.a's MULTI. */
  private void repairSd() throws IOException {
    exchange(t -> frames.sdcmd(0, 0x00, 0x01, t), 0, "repair");
    exchange(t -> frames.poke(MULTI_OPEN, new byte[] {0}, t), 0, "repair");
  }

  /** The flash controller's 512-byte buffer, and its status, flash size (MB) and erase block sizes. */
  static final int FLASH_BUFFER = 0xffd6a00;
  static final int FLASH_STATUS = 0xffd36c1;
  /** The hardware model ($D629). */
  static final int MODEL = 0xffd3629;
  /** The DIP switches ($D69D; bit 3: switch 4). */
  static final int DIP_SWITCHES = 0xffd369d;

  /**
   * The core slots in the MEGA65's flash (only read). Needs a core with the flash controller of
   * 2026 (commands $60-$6A) and a board with 8 MB slots (R3 to R6).
   */
  public synchronized List<CoreSlot> coreSlots() throws IOException {
    ensureOpen();
    int mb = checkFlash()[1] & 0xff;
    var slots = new java.util.ArrayList<CoreSlot>();
    guarded(() -> {
      byte[] buffer = peek(FLASH_BUFFER, BlockDevice.SECTOR_SIZE);
      try {
        for (int i = 0; i < mb * (1 << 20) / CoreSlot.SIZE; i++) {
          slots.add(CoreSlot.of(i, readFlash((long) i * CoreSlot.SIZE)));
        }
      } finally {
        pokePieces(FLASH_BUFFER, buffer, "restore");
      }
    });
    // MEGAFLASH's rule without a default flag: slot 1, or slot 2 with DIP switch 4 on
    int fallback = 1 + ((peek(DIP_SWITCHES, 1)[0] >> 3) & 1);
    return CoreSlot.withEffectiveFlags(slots, fallback);
  }

  /** $D6C1-$D6C3 (status, megabytes, erase block sizes) of a flash controller we know. */
  private byte[] checkFlash() throws IOException {
    int model = peek(MODEL, 1)[0] & 0xff;
    if (model < 3 || model > 6) {
      throw new IOException(String.format("Core slots: only on a MEGA65 R3 to R6 (this is model $%02x)", model));
    }
    // older cores: other registers here, and other commands to $D680. $61 only if this is it
    byte[] c = peek(FLASH_STATUS, 3);
    int mb = c[1] & 0xff;
    int erase = c[2] & 0xff;
    if ((c[0] & 0xfe) != 0 || (mb != 16 && mb != 32 && mb != 64) || (erase != 0x40 && erase != 0x11)) {
      throw new IOException(String.format("This core has no flash controller m65fs can use"
          + " ($D6C1-$D6C3: %02x %02x %02x)", c[0] & 0xff, mb, erase));
    }
    return c;
  }

  /** FPGA boot address ($D6C8-$D6CB, in 256 bytes) and trigger ($D6CF: $42). */
  static final int FPGA_BOOT_ADDRESS = 0xffd36c8;
  static final int FPGA_BOOT = 0xffd36cf;
  /** The bitstream in a slot, after the header. */
  private static final int BITSTREAM_OFFSET = 4096;

  /**
   * Starts the core in {@code slot}: the FPGA loads it, as after switching the MEGA65 on (a power
   * cycle starts the default core again). The running program is gone and the session has ended.
   *
   * @return the core started
   */
  public synchronized CoreSlot bootCore(int slot) throws IOException {
    List<CoreSlot> slots = coreSlots();
    if (slot < 0 || slot >= slots.size()) {
      throw new IOException("There is no slot " + slot + " (0 to " + (slots.size() - 1) + ")");
    }
    CoreSlot core = slots.get(slot);
    if (core.state() != CoreSlot.State.CORE) {
      throw new IOException("Slot " + slot + " holds no core");
    }
    int model = peek(MODEL, 1)[0] & 0xff;
    if (core.model() != model) {
      throw new IOException(String.format("The core in slot %d is for another model ($%02x, this MEGA65 is $%02x)",
          slot, core.model(), model));
    }
    int address = (slot * CoreSlot.SIZE + BITSTREAM_OFFSET) >> 8;
    poke(FPGA_BOOT_ADDRESS, new byte[] {(byte) address, (byte) (address >> 8), (byte) (address >> 16), 0});
    programRegs = null;                              // nothing to go back to: close restores nothing
    for (int attempt = 0; attempt < 3; attempt++) {
      int t = nextTag();
      send(frames.poke(FPGA_BOOT, new byte[] {0x42}, t));
      awaitReply(t, 0, Duration.ofMillis(50).toNanos());   // it may or may not get to answer
      try {
        exchange(u -> frames.peek(MODEL, 1, u), 1, 3, "boot");
      } catch (Mega65TimeoutException e) {
        return core;                                 // gone: the FPGA loads the core
      }
    }
    throw new IOException("The MEGA65 at " + target() + " did not start the core");
  }

  /** A MEGA65 ROM: 128 KiB, in RAM at $20000-$3FFFF. */
  public static final int ROM_SIZE = io.github.paw.m65fs.launch.RomInfo.SIZE;
  private static final int ROM_ADDRESS = 0x20000;
  /** The character WOM, which the hypervisor fills from the ROM's $2D000-$2DFFF. */
  private static final int CHARACTER_WOM = 0xff7e000;
  private static final int ROM_CHARSET = 0xd000;
  private static final int CHARSET_SIZE = 0x1000;
  private static final int VIC_IV_CONTROL = 0xffd3054;
  /** The hypervisor's feature enables; bit 2: the ROM in RAM is write protected. */
  public static final int FEATURE_ENABLES = 0xffd367d;
  private static final int ROM_PROTECTED = 0x04;

  /** The ROM in RAM ($20000-$3FFFF), as the machine runs it: see {@link io.github.paw.m65fs.launch.RomInfo}. */
  public synchronized byte[] rom() throws IOException {
    return peek(ROM_ADDRESS, ROM_SIZE);
  }

  /**
   * Whether programs can write to the ROM in RAM. Off when the hypervisor has loaded the ROM; a
   * program that uses the ROM's memory for itself switches it on first ($D641 with A = 2).
   */
  public synchronized boolean romWritable() throws IOException {
    return (peek(FEATURE_ENABLES, 1)[0] & ROM_PROTECTED) == 0;
  }

  /** Write protects the ROM in RAM, as the hypervisor leaves it. */
  public synchronized void protectRom() throws IOException {
    poke(FEATURE_ENABLES, new byte[] {(byte) (peek(FEATURE_ENABLES, 1)[0] | ROM_PROTECTED)});
  }

  /**
   * Replaces the ROM in RAM with {@code rom} and write protects it; like the hypervisor's own
   * loading, the ROM's character set goes into the character WOM too. Extended graphics modes
   * are switched off. Only a reset can follow: the running program may need the old ROM.
   */
  public synchronized void loadRom(byte[] rom) throws IOException {
    if (rom.length != ROM_SIZE) {
      throw new IllegalArgumentException("A ROM has 128 KiB, not " + rom.length + " bytes");
    }
    ensureOpen();
    poke(ROM_ADDRESS, rom);
    poke(CHARACTER_WOM, Arrays.copyOfRange(rom, ROM_CHARSET, ROM_CHARSET + CHARSET_SIZE));
    byte[] vic = peek(VIC_IV_CONTROL, 1);
    poke(VIC_IV_CONTROL, new byte[] {(byte) (vic[0] & 0x20)});   // extended graphics off, PALEMU kept
    protectRom();
  }

  /** Tells the user something worth knowing (see {@link #setNoticeHandler}). */
  public static void notice(String text) {
    notices.accept(text);
  }

  /**
   * Replaces the ROM in RAM with {@code rom} and resets through its reset vector, as the freeze
   * menu's "load ROM" and reset do (see {@link #loadRom}). The running program is gone and the session has ended. The
   * ROM stays until the hypervisor loads {@code MEGA65.ROM} again (power-on, the reset button).
   */
  public synchronized void resetIntoRom(byte[] rom) throws IOException {
    loadRom(rom);
    byte[] regs = programRegs.clone();
    regs[7] = (byte) 0xe7;                           // P: interrupts off, decimal mode off
    regs[8] = rom[0x1fffc];                          // PC: the reset vector at $FFFC
    regs[9] = rom[0x1fffd];
    Arrays.fill(regs, 0x0a, 0x10, (byte) 0);         // no MAP
    regs[0x10] = 0x3f;                               // CPU port $00/$01
    regs[0x11] = 0x3f;
    programRegs = regs;                              // close "continues" into the reset
    close();
  }

  private static final int FLASH_VERIFY = 0x62;
  private static final int FLASH_PROGRAM = 0x63;
  private static final int FLASH_ERASE_256K = 0x6a;
  private static final int ERASE_BLOCK = 256 << 10;
  /** qspi.a's LAST ($BE78): the number of the last flash command started. */
  static final int LAST_FLASH = 0xfffbe78;
  /** A 256K erase takes about 0.5 s, 2.6 s at most by the data sheet. */
  private static final Duration FLASH_TIMEOUT = Duration.ofSeconds(10);
  private static final int FLASH_TRIES = 3;
  private int flashSeq = -1;

  /**
   * Writes the core file {@code file} into core slot {@code slot} (not 0, the factory core) and
   * verifies it. Blocks that already hold the right data are left alone. The block with the
   * core's header is erased first and written last, so a slot left half-written has no core.
   *
   * @param progress told the bytes done so far (of the core's length, rounded up to 512)
   * @return whether anything had to be written
   */
  public synchronized boolean flashCore(int slot, byte[] file, java.util.function.LongConsumer progress)
      throws IOException {
    ensureOpen();
    byte[] c = checkFlash();
    if (slot < 1 || slot >= (c[1] & 0xff) * (1 << 20) / CoreSlot.SIZE) {
      throw new IOException("Cannot flash slot " + slot);
    }
    if (c[2] != 0x40) {
      throw new IOException("Flashing: only flash chips with 256K blocks (R4 to R6) so far");
    }
    CoreSlot core = CoreSlot.check(file, peek(MODEL, 1)[0] & 0xff);
    int sectors = (int) ((core.length() + 511) / 512);
    byte[] image = new byte[sectors * 512];
    Arrays.fill(image, (byte) 0xff);
    System.arraycopy(file, 0, image, 0, (int) core.length());
    boolean[] written = new boolean[1];
    guarded(() -> {
      byte[] last = peek(LAST_FLASH, 2);
      flashSeq = (last[0] & 0xff) | (last[1] & 0xff) << 8;
      byte[] buffer = peek(FLASH_BUFFER, BlockDevice.SECTOR_SIZE);
      try {
        written[0] = flashImage(slot, image, progress);
      } finally {
        awaitFlash();                                // also when stopped: an erase may still run
        pokePieces(FLASH_BUFFER, buffer, "restore");
      }
    });
    return written[0];
  }

  /**
   * The core in {@code slot} (0 too: only read), as its .cor file: as many bytes as its header
   * says, checked by its CRC.
   *
   * @param progress told the bytes read so far
   */
  public synchronized byte[] readCore(int slot, java.util.function.LongConsumer progress) throws IOException {
    ensureOpen();
    List<CoreSlot> slots = coreSlots();
    if (slot < 0 || slot >= slots.size()) {
      throw new IOException("There is no slot " + slot);
    }
    CoreSlot core = slots.get(slot);
    if (core.state() != CoreSlot.State.CORE) {
      throw new IOException("Slot " + slot + " holds no core");
    }
    if (core.length() < 4096 || core.length() > CoreSlot.SIZE) {
      throw new IOException("Slot " + slot + ": the core's length (" + core.length() + " bytes) can't be right");
    }
    byte[][] result = new byte[1][];
    guarded(() -> {
      byte[] buffer = peek(FLASH_BUFFER, BlockDevice.SECTOR_SIZE);
      try {
        byte[] header = readFlash((long) slot * CoreSlot.SIZE);
        byte[] file = new byte[(int) core.length()];
        System.arraycopy(header, 0, file, 0, 512);
        progress.accept(512);
        for (int a = 512; a < file.length; a += 512) {
          stopIfAborting();
          drawStatus();
          byte[] d = readFlash((long) slot * CoreSlot.SIZE + a);
          System.arraycopy(d, 0, file, a, Math.min(512, file.length - a));
          progress.accept(Math.min(file.length, a + 512));
        }
        result[0] = file;
      } finally {
        pokePieces(FLASH_BUFFER, buffer, "restore");
      }
    });
    try {
      CoreSlot.check(result[0], CoreSlot.of(slot, result[0]).model());
    } catch (IOException e) {
      throw new IOException("Slot " + slot + ": " + e.getMessage(), e);
    }
    return result[0];
  }

  /**
   * Empties {@code slot} (not 0): erases its first block, with the header, so it holds no core
   * any more (the rest of the slot is left as it is; nothing boots it).
   */
  public synchronized void eraseCore(int slot) throws IOException {
    ensureOpen();
    byte[] c = checkFlash();
    if (slot < 1 || slot >= (c[1] & 0xff) * (1 << 20) / CoreSlot.SIZE) {
      throw new IOException("Cannot erase slot " + slot);
    }
    if (c[2] != 0x40) {
      throw new IOException("Erasing: only flash chips with 256K blocks (R4 to R6) so far");
    }
    guarded(() -> {
      byte[] last = peek(LAST_FLASH, 2);
      flashSeq = (last[0] & 0xff) | (last[1] & 0xff) << 8;
      byte[] buffer = peek(FLASH_BUFFER, BlockDevice.SECTOR_SIZE);
      try {
        if (flash(slot, 0, FLASH_ERASE_256K, new byte[512]) != 0) {
          throw new IOException("Slot " + slot + ": erase error");
        }
        awaitFlash();
        if (CoreSlot.of(slot, readFlash((long) slot * CoreSlot.SIZE)).state() != CoreSlot.State.EMPTY) {
          throw new IOException("Slot " + slot + " isn't empty after the erase");
        }
      } finally {
        awaitFlash();
        pokePieces(FLASH_BUFFER, buffer, "restore");
      }
    });
  }

  /** Blocks per flsd.a request: well under a second of SD writes, so a lost reply costs little. */
  private static final int FLSD_BLOCKS = 64;

  /**
   * Copies the core in {@code slot} (its length from the header, rounded up to 512) to the SD card
   * sectors from {@code lba}, all on the MEGA65 (flsd.a): the data never crosses the network.
   * The sectors must be the caller's (e.g. a new file's run); nothing else is checked.
   *
   * @param multi one multi-block SD write per request (faster) instead of single writes
   * @param progress told the bytes copied so far
   * @return the core's length
   */
  public synchronized long copyCoreToCard(int slot, long lba, boolean multi, java.util.function.LongConsumer progress)
      throws IOException {
    ensureOpen();
    List<CoreSlot> slots = coreSlots();
    if (slot < 0 || slot >= slots.size()) {
      throw new IOException("There is no slot " + slot);
    }
    CoreSlot core = slots.get(slot);
    if (core.state() != CoreSlot.State.CORE) {
      throw new IOException("Slot " + slot + " holds no core");
    }
    if (core.length() < 4096 || core.length() > CoreSlot.SIZE) {
      throw new IOException("Slot " + slot + ": the core's length (" + core.length() + " bytes) can't be right");
    }
    int blocks = (int) ((core.length() + 511) / 512);
    guarded(() -> {
      byte[] buffer = peek(FLASH_BUFFER, BlockDevice.SECTOR_SIZE);
      try {
        for (int done = 0; done < blocks; ) {
          stopIfAborting();
          drawStatus();
          int n = Math.min(FLSD_BLOCKS, blocks - done);
          int address = slot * CoreSlot.SIZE + done * 512;
          long sector = lba + done;
          byte[] r = exchange(t -> frames.flsd(address, sector, n, multi, t), 4, ATTEMPTS, "flash to card",
              Duration.ofSeconds(2));
          int k = r[0] & 0xff;
          int e = r[1] & 0xff;
          if ((r[2] & 0xff) != (~k & 0xff) || (r[3] & 0xff) != (~e & 0xff)) {
            throw new IOException("Garbled answer to a flash-to-card copy");
          }
          if (e != 0 || k != n) {
            if (multi) {
              repairSd();
            }
            String why = switch (e) {
              case 1 -> "the flash read didn't finish";
              case 2 -> "flash read error";
              case 3 -> "the SD card write didn't finish";
              case 4 -> "SD card write error";
              default -> "stopped after " + k + " of " + n + " blocks";
            };
            throw new IOException(String.format("Slot %d to the card: %s at flash $%07X, sector %d",
                slot, why, address + k * 512, sector + k));
          }
          done += n;
          progress.accept(Math.min(core.length(), done * 512L));
        }
      } finally {
        pokePieces(FLASH_BUFFER, buffer, "restore");
      }
    });
    return core.length();
  }

  private boolean flashImage(int slot, byte[] image, java.util.function.LongConsumer progress) throws IOException {
    int blocks = (image.length + ERASE_BLOCK - 1) / ERASE_BLOCK;
    boolean[] same = new boolean[blocks];
    boolean all = true;
    for (int b = 0; b < blocks; b++) {
      same[b] = verifyBlock(slot, image, b, n -> {});
      all &= same[b];
    }
    if (all) {
      return false;
    }
    flash(slot, 0, FLASH_ERASE_256K, image);         // no core there from here on
    same[0] = false;
    long done = 0;
    for (int b = blocks - 1; b >= 0; b--) {
      int size = Math.min(ERASE_BLOCK, image.length - b * ERASE_BLOCK);
      long before = done;
      for (int t = 1; !same[b]; t++) {
        programBlock(slot, image, b, n -> progress.accept(before + n / 2));
        same[b] = verifyBlock(slot, image, b, n -> progress.accept(before + (size + n) / 2));
        if (!same[b] && t == FLASH_TRIES) {
          throw new IOException(String.format("Slot %d: block at $%06X doesn't verify after %d tries",
              slot, b * ERASE_BLOCK, FLASH_TRIES));
        }
      }
      done += size;
      progress.accept(done);
    }
    return true;
  }

  private void programBlock(int slot, byte[] image, int block, java.util.function.IntConsumer progress)
      throws IOException {
    int start = block * ERASE_BLOCK;
    int end = Math.min(image.length, start + ERASE_BLOCK);
    stopIfAborting();
    if (flash(slot, start, FLASH_ERASE_256K, image) != 0) {
      throw new IOException(String.format("Slot %d: erase error at $%06X", slot, start));
    }
    for (int a = end - 512; a >= start; a -= 512) {  // downwards: the header last
      stopIfAborting();
      drawStatus();
      if (flash(slot, a, FLASH_PROGRAM, image) != 0) {
        LOG.log(Level.DEBUG, "slot {0}: program error at {1}", slot, a);
        return;                                      // the verify finds it
      }
      progress.accept(end - a);
    }
  }

  private boolean verifyBlock(int slot, byte[] image, int block, java.util.function.IntConsumer progress)
      throws IOException {
    int start = block * ERASE_BLOCK;
    int end = Math.min(image.length, start + ERASE_BLOCK);
    for (int a = start; a < end; a += 512) {
      stopIfAborting();
      drawStatus();
      if (flash(slot, a, FLASH_VERIFY, image) != 0) {
        return false;
      }
      progress.accept(a + 512 - start);
    }
    return true;
  }

  private void stopIfAborting() throws InterruptedIOException {
    if (aborting) {
      throw new InterruptedIOException("Interrupted");
    }
  }

  /** One command at {@code offset} in {@code slot} with the image's data there; the error bit of $D6C1. */
  private int flash(int slot, int offset, int cmd, byte[] image) throws IOException {
    if (slot < 1 || offset < 0 || offset >= CoreSlot.SIZE) {
      throw new IllegalArgumentException("flash slot " + slot + " offset " + offset);
    }
    flashSeq = (flashSeq + 1) & 0xffff;
    int seq = flashSeq;
    byte[] data = Arrays.copyOfRange(image, offset, offset + 512);
    byte[] r = exchange(t -> frames.qspi(slot * CoreSlot.SIZE + offset, cmd, seq, data, t), 4, "flash");
    if (r[2] != (byte) ~r[0] || r[3] != (byte) ~r[1]) {
      throw new IOException("Garbled answer to a flash command");
    }
    int status = r[1];
    if ((r[0] & 0x01) != 0) {                        // an erase: still busy
      awaitFlash();
      status = peek(FLASH_STATUS, 1)[0];
    }
    if ((status & 0x06) != 0) {
      throw new IOException(String.format("Flash controller error (status $%02x)", status & 0xff));
    }
    return status & 0x01;
  }

  private void awaitFlash() throws IOException {
    long deadline = System.nanoTime() + FLASH_TIMEOUT.toNanos();
    while ((exchange(t -> frames.peek(SD_CONTROL, 1, t), 1, "flash busy")[0] & 0x01) != 0) {
      if (System.nanoTime() - deadline > 0) {
        throw new Mega65TimeoutException("The flash controller of the MEGA65 at " + target() + " stays busy");
      }
      sleep(Duration.ofMillis(5));
    }
  }

  /** 512 bytes of the flash. The controller takes the address from the SD sector number (close restores it). */
  private byte[] readFlash(long address) throws IOException {
    exchange(t -> frames.sdcmd(address, 0x41, 0x61, t), 0, "read flash");
    byte[] data = peek(FLASH_BUFFER, BlockDevice.SECTOR_SIZE);
    if ((peek(SD_CONTROL, 1)[0] & 0x01) != 0 || (peek(FLASH_STATUS, 1)[0] & 0x07) != 0) {
      throw new IOException(String.format("Flash read error at $%07X", address));
    }
    return data;
  }

  /** The number of the last write sent (wrsec.a recognizes a repeat by it), -1 until known. */
  private int writeSeq = -1;
  /** Stopping (Ctrl-C): long operations end at the next request. */
  private volatile boolean aborting;

  /** Makes long operations stop at the next request (what Ctrl-C does). */
  void abort() {
    aborting = true;
  }

  /** The hypervisor's registers after a DOS call. */
  public record CallResult(int a, int x, int y, int z, boolean carry) {
    /** Q (A, X, Y, Z) as a 32-bit value. */
    public long q() {
      return (a & 0xff) | (x & 0xff) << 8 | (y & 0xff) << 16 | (long) (z & 0xff) << 24;
    }
  }

  /**
   * Makes a hypervisor DOS call (call.a) with A = {@code call}, X, Y and Z. The calls are numbered
   * in steps of 2 (HYPPO's dos.asm jump table: $40 d81attach0, $42 d81detach, $4A attach): an odd
   * number is the call below it.
   */
  public synchronized CallResult dosCall(int call, int x, int y, int z) throws IOException {
    ensureOpen();
    CallResult[] result = new CallResult[1];
    long t0 = System.nanoTime();
    guarded(() -> result[0] = call(call, x, y, z));
    count(String.format("DOS call $%02x total", call), t0);
    return result[0];
  }

  /** setname: the hypervisor's file name for the next call (at most 63 characters). */
  public synchronized CallResult setName(String name) throws IOException {
    byte[] b = name.getBytes(StandardCharsets.ISO_8859_1);
    if (b.length >= NAME_SIZE) {
      throw new IOException("Name too long for the hypervisor (at most " + (NAME_SIZE - 1) + " characters): " + name);
    }
    ensureOpen();
    guarded(() -> {
      if (programNameBuffer == null) {
        byte[] saved = peek(NAME_BUFFER, NAME_SIZE);
        programNameBuffer = saved;
      }
      poke(NAME_BUFFER, Arrays.copyOf(b, b.length + 1));
    });
    return dosCall(0x2e, 0, NAME_BUFFER >> 8, 0);
  }

  private CallResult call(int call, int x, int y, int z) throws IOException {
    byte[] regs = programRegs.clone();
    regs[0] = (byte) call;
    regs[1] = (byte) x;
    regs[2] = (byte) y;
    regs[3] = (byte) z;
    regs[7] |= 0x04;                                          // P: I
    int stub = Frames.callStubAddress();
    regs[8] = (byte) stub;
    regs[9] = (byte) (stub >> 8);
    regs[10] = (byte) 0x8d;                                   // MAPLO: $FFDE000 at $6000
    regs[11] = (byte) 0x80;
    regs[12] = (byte) 0x8c;                                   // MAPHI: $E000 -> $FFDC900, so
    regs[13] = (byte) 0xe9;                                   // $FFFA is call.a's vectors
    regs[14] = (byte) 0xff;                                   // megabytes
    regs[15] = (byte) 0xff;
    regs[16] |= 0x07;                                         // CPU port: I/O visible
    regs[17] = (byte) ((regs[17] & 0xf8) | 0x05);
    regs[18] = (byte) ((regs[18] & 0xfc) | 0x03);             // MEGA65 I/O personality
    exchange(t -> frames.regs(regs, t), 0, "DOS call");
    int done = nextTag();
    byte[] leave = frames.call(done);
    send(leave);                                              // the loop ends, the stub calls
    if (awaitReply(done, 0, CALL_FIRST_WAIT.toNanos()) == null) {
      // the call frame lost: the loop still runs (its watchdog would make the call too); the
      // "done" lost: the stub spins, the frame goes nowhere; a slow call: wait longer
      retransmissions++;
      send(leave);
      if (awaitReply(done, 0, watchdog.plus(CALL_TIMEOUT).toNanos()) == null) {
        // by now the call has ended and its "done" was lost: a trigger is safe again (never
        // while the CPU is in the DOS trap: that blocks RX until reset)
        LOG.log(Level.DEBUG, "DOS call ${0}: no end reported, assuming the report was lost",
            Integer.toHexString(call));
      }
    }
    byte[] after = null;
    for (int attempt = 1; after == null; attempt++) {
      trigger(watchdog);
      try {
        after = exchange(t -> frames.peek(SHADOW, 10, t), 10, 3, "DOS call");
      } catch (Mega65TimeoutException e) {
        if (attempt == TRIGGER_ATTEMPTS) {
          throw e;
        }
        sleep(watchdog);                                      // see start()
      }
    }
    // back to the program's registers at once: if the loop left by its watchdog now, the
    // program would continue instead of the call being made again
    exchange(t -> frames.regs(programRegs, t), 0, "DOS call");
    return new CallResult(after[0] & 0xff, after[1] & 0xff, after[2] & 0xff, after[3] & 0xff, (after[7] & 1) != 0);
  }

  /** The hypervisor's working directory: drive and cluster. */
  public record WorkingDirectory(int drive, int cluster) {}

  /** The hypervisor's working directory, if it keeps one (getcwd is not implemented everywhere). */
  public synchronized Optional<WorkingDirectory> workingDirectory() throws IOException {
    CallResult cwd = dosCall(0x0a, 0, 0, 0);                  // getcwd: cluster in Q
    if (!cwd.carry()) {
      return Optional.empty();
    }
    int drive = dosCall(0x04, 0, 0, 0).a();                   // current drive
    return Optional.of(new WorkingDirectory(drive, (int) cwd.q()));
  }

  /**
   * Changes the hypervisor's working directory to the path {@code names} from the root (cdroot,
   * then setname, findfile and chdir for each name), like CHDIR in BASIC.
   */
  public synchronized WorkingDirectory changeWorkingDirectory(List<String> names) throws IOException {
    int drive = dosCall(0x04, 0, 0, 0).a();
    check(dosCall(0x3c, drive, 0, 0), "cdroot");
    for (String n : names) {
      enter(n);
    }
    return workingDirectory().orElse(new WorkingDirectory(drive, 0));
  }

  private void enter(String name) throws IOException {
    check(setName(name), "setname " + name);
    check(dosCall(0x34, 0, 0, 0), "findfile " + name);
    check(dosCall(0x0c, 0, 0, 0), "chdir " + name);
  }

  /**
   * Mounts the D81 image {@code path} (directories and name, separated by '/') as drive 0: the
   * hypervisor changes into the directories, then attaches the image there by name.
   *
   * @return whether the hypervisor reports success
   */
  public synchronized boolean mount(String path) throws IOException {
    List<String> names = List.of(path.split("/"));
    changeWorkingDirectory(names.subList(0, names.size() - 1));
    if (!setName(names.getLast()).carry()) {
      return false;
    }
    return dosCall(0x40, 0, 0, 0).carry();                    // attach as drive 0
  }

  /**
   * Detaches the disk images of both drives and attaches the real drives again, as BASIC 65's
   * {@code MOUNT} without arguments does (attach, DOS 1.3; else the older d81detach, which leaves
   * the real drives detached).
   *
   * @return whether the hypervisor reports success
   */
  public synchronized boolean detach() throws IOException {
    if (dosCall(0x4a, 0b1000_0011, 0, 0).carry()) {             // attach: detach both, real drives
      return true;
    }
    return dosCall(0x42, 0, 0, 0).carry();                      // d81detach
  }

  private static void check(CallResult r, String what) throws IOException {
    if (!r.carry()) {
      throw new IOException("Hypervisor: " + what + " failed (error $" + Integer.toHexString(r.a()) + ")");
    }
  }

  /**
   * Restores the program's SD sector buffer, sector number and registers and lets it continue.
   * After a failure this is tried once, best effort; the loop's watchdog lets the program
   * continue anyway.
   */
  @Override
  public synchronized void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    OPEN.remove(this);
    try {
      if (programRegs != null) {
        try {
          restoreRow();
          if (programNameBuffer != null) {
            exchange(t -> frames.poke(NAME_BUFFER, programNameBuffer, t), 0, "restore");
          }
          if (programSectorBuffer != null) {
            exchange(t -> frames.poke(SECTOR_BUFFER, programSectorBuffer, t), 0, "restore");
            exchange(t -> frames.poke(SECTOR_NUMBER, programSectorNumber, t), 0, "restore");
          }
          if (rdsec != null && !programBufferMapped) {
            exchange(t -> frames.poke(SD_CONTROL, new byte[] {(byte) 0x82}, t), 0, "restore");   // unmap
          }
          exchange(t -> frames.regs(programRegs, t), 0, "restore");
          send(frames.call(nextTag()));                          // back into the program
        } catch (IOException e) {
          if (failure == null) {
            throw e;
          }
          LOG.log(Level.DEBUG, "restoring after a failure failed: {0}", e.toString());
        }
      }
    } finally {
      printStats();
      link.close();
      if (lock != null) {
        lock.close();
      }
      LOG.log(Level.DEBUG, "session with {0} closed ({1} retransmissions)", target(), retransmissions);
    }
  }

  // ---------------------------------------------------------------- transport

  private int nextTag() {
    tag = (tag + 1) & 0xffff;
    return tag;
  }

  /**
   * Sends a trigger and waits up to {@code wait} for the loop's "ready": no request may arrive
   * while the trigger is still being handled (RX suspended). It comes late when the hypervisor is
   * busy (a program loads a file). No "ready" (lost, or the trigger reached a loop already
   * running, or a core without the trap): false.
   *
   * <p>After a late "ready" a second trap may be pending, which would start ETHLOAD.M65 when the
   * program continues: another trigger takes its place (again.a).
   */
  private boolean trigger(Duration wait) throws IOException {
    long t0 = System.nanoTime();
    boolean ready = triggerOnce(wait);
    for (int i = 0; ready && System.nanoTime() - t0 > LATE.toNanos() && i < AGAIN_ATTEMPTS; i++) {
      LOG.log(Level.DEBUG, "trigger answered after {0} ms: once more", (System.nanoTime() - t0) / 1_000_000);
      // not repeated: a second copy would wait in the ring and run after the trigger. If this one
      // is lost, the loop ends by its watchdog, and the trigger is answered then
      int t = nextTag();
      send(frames.again(t));
      awaitReply(t, 0, AGAIN_REPLY.toNanos());
      t0 = System.nanoTime();
      ready = triggerOnce(watchdog);
    }
    return ready;
  }

  private boolean triggerOnce(Duration wait) throws IOException {
    long t0 = System.nanoTime();
    int t = nextTag();
    send(frames.trigger(t));
    boolean ready = awaitReply(t, 0, wait.toNanos()) != null;
    count(ready ? "trigger" : "trigger (no ready)", t0);
    return ready;
  }

  private void count(String key, long t0) {
    if (stats != null) {
      long[] c = stats.computeIfAbsent(key, k -> new long[2]);
      c[0]++;
      c[1] += System.nanoTime() - t0;
    }
  }

  private static String kind(byte[] request) {
    for (Blob b : List.of(Blob.PEEK, Blob.POKE, Blob.SDCMD, Blob.REGS, Blob.RDSEC, Blob.WRSEC, Blob.QSPI)) {
      if (request.length >= 12 && Arrays.equals(request, 0, 12, b.code(), 0, 12)) {
        return "(" + b.name() + ")";
      }
    }
    return "";
  }

  private void printStats() {
    if (stats == null) {
      return;
    }
    var out = new StringBuilder(String.format("m65fs session: %.1f ms, %d retransmissions%n",
        (System.nanoTime() - started) / 1e6, retransmissions));
    stats.forEach((k, c) -> out.append(String.format("  %-28s %5d  %8.2f ms  %6.3f ms each%n", k, c[0], c[1] / 1e6,
        c[1] / 1e6 / c[0])));
    System.err.print(out);
  }

  private void send(byte[] payload) throws IOException {
    if (multicast) {
      link.sendAllNodes(payload);
    } else {
      link.send(payload);
    }
  }

  /**
   * Sends the request {@code build} makes for a new tag until its reply (the tag and {@code n}
   * data bytes) comes; returns the data.
   */
  private byte[] exchange(java.util.function.IntFunction<byte[]> build, int n, String what) throws IOException {
    return exchange(build, n, ATTEMPTS, what);
  }

  private byte[] exchange(java.util.function.IntFunction<byte[]> build, int n, int attempts, String what)
      throws IOException {
    return exchange(build, n, attempts, what, replyTimeout);
  }

  /** As {@link #exchange(java.util.function.IntFunction, int, int, String)}, first waiting {@code first}. */
  private byte[] exchange(java.util.function.IntFunction<byte[]> build, int n, int attempts, String what,
      Duration first) throws IOException {
    int t = nextTag();
    byte[] request = build.apply(t);
    long t0 = System.nanoTime();
    for (int attempt = 0; attempt < attempts; attempt++) {
      if (attempt > 0) {
        retransmissions++;
      }
      send(request);
      byte[] data = awaitReply(t, n, first.toNanos() << attempt);
      if (data != null) {
        count(what + " " + kind(request), t0);
        return data;
      }
    }
    throw new Mega65TimeoutException(what + ": no reply from the MEGA65 at " + target());
  }

  /** The data of the reply with tag {@code t} (and {@code n} data bytes), or null after {@code nanos}. */
  private byte[] awaitReply(int t, int n, long nanos) throws IOException {
    long deadline = System.nanoTime() + nanos;
    for (long left; (left = deadline - System.nanoTime()) > 0; ) {
      link.awaitReadable(left);
      for (ByteBuffer rx; (rx = link.poll()) != null; ) {
        if (rx.remaining() >= 2 + n && (rx.getShort(0) & 0xffff) == t) {
          byte[] data = new byte[n];
          rx.get(2, data);
          return data;
        }
      }
    }
    return null;
  }

  private static void sleep(Duration d) throws IOException {
    try {
      Thread.sleep(d);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new java.io.InterruptedIOException("Interrupted while talking to the MEGA65");
    }
  }

  @FunctionalInterface
  private interface IoAction {
    void run() throws IOException;
  }

  private void guarded(IoAction action) throws IOException {
    try {
      action.run();
    } catch (IOException e) {
      if (failure == null) {
        failure = e;
      }
      throw e;
    }
  }

  private void ensureOpen() throws IOException {
    if (closed) {
      throw new IOException("Session closed");
    }
    if (failure != null) {
      throw new IOException("Session with MEGA65 at " + target() + " failed earlier (" + failure.getMessage()
          + "); close it and connect again", failure);
    }
  }
}
