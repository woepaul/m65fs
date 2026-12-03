package io.github.paw.m65fs.launch;

import io.github.paw.m65fs.transport.Target;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Objects;

/**
 * The screen mirror: BASIC 65's text screen, sent to this computer as UDP datagrams whenever it
 * changes, shown by {@code m65.mirror}. {@code m65.run} loads it with the network printer
 * ({@link NetPrint}, whose frame header it shares) in MEGA65 mode; {@code --mirror} switches it on
 * (it costs the program about a tenth of the CPU), {@code POKE $1600,N} does so later (0: off).
 * The bank 0 part also types the keys of {@code m65.run -i} ({@link #bank0(int, int)}).
 *
 * <p>Two parts: {@code src/main/asm/mirror0.a} at $1600 in bank 0 (control block, interrupt hook,
 * the loops over the screen bytes) and {@code src/main/asm/mirror.a} in colour RAM at $FF84000
 * (everything else, mapped in while it runs).
 *
 * <p>Every {@link #EVERY}-th interrupt each row gets a hash; the rows that changed since they were
 * last sent are sent; a scroll is sent as such, followed by the rows that are really new; and one
 * row is sent again each time in turn, so a lost datagram heals. Payload, big-endian: {@code
 * "mir1"}, sequence number (16 bits), bytes per row, rows, first, count, top, bottom; then, if
 * first is a row, count rows of screen codes followed by their colours; if first is $FF, rows top
 * to bottom scroll by count (signed: up if positive, row r gets row r + count).
 */
public final class Mirror {

  /** The UDP port m65.mirror listens on (the MEGA65 sends from {@code Target.MEGA65_PORT}). */
  public static final int PORT = 4512;

  /** Payload magic. */
  public static final byte[] MAGIC = {'m', 'i', 'r', '1'};

  /** Payload bytes before the rows. */
  public static final int HEADER = 12;

  /** The control block (mirror_defs.a: M_CTRL). */
  public static final int CONTROL = 0x1600;

  /** Offset of the byte that switches it on: a tick every N-th interrupt, 0 = off. */
  public static final int EVERY = 0;

  /** The tick interval the mirror starts with: every second interrupt (25 per second, PAL). */
  public static final int DEFAULT_EVERY = 2;

  /** Ticks a second m65.run --mirror asks for (m65.run --ticks, m65.mirror --ticks). */
  public static final int DEFAULT_TICKS = 25;

  /** The most ticks a second (one every interrupt: 50 PAL, 60 NTSC). */
  public static final int MAX_TICKS = 60;

  /** Offset in the colour RAM part of the ticks a second wanted (mirror_defs.a: M_RATE). */
  private static final int RATE = 3;

  /** The payload of a control datagram: "mirc", ticks a second, the same xor $FF (mirror.a). */
  private static final byte[] CONTROL_MAGIC = {'m', 'i', 'r', 'c'};

  /** Offset of the count of keys still to type (16 bits, little-endian; m65.run -i). */
  public static final int KEYS = 14;

  /** Where the keys to type go (mirror_defs.a: KEYS), in colour RAM. */
  public static final int KEYS_AT = 0xff84800;

  /** The most keys there is room for (up to mirror_defs.a's KEYS_END). */
  public static final int MAX_KEYS = 0xff87c00 - KEYS_AT;

  /** Where the bank 0 part goes (mirror0.a). */
  public static final int BANK0 = 0x1600;

  /** Where the colour RAM part goes (mirror_defs.a: M_CRAM). */
  public static final int COLOUR_RAM = 0xff84000;

  private static final int COLOUR_RAM_LOAD = 0x4000;  // M_WIN: where it runs, mapped
  private static final int INSTALL = 0x1619;           // M_INSTALL, called by netprint.a

  private Mirror() {}

  /** The bank 0 part, switched on with a tick every {@code every}-th interrupt (0: off). */
  public static byte[] bank0(int every) {
    return bank0(every, 0);
  }

  /**
   * The bank 0 part, switched on with a tick every {@code every}-th interrupt (0: off), that
   * types {@code keys} keys from {@link #KEYS_AT} after the reset: whenever BASIC 65's keyboard
   * buffer is empty, the interrupt puts up to 10 more into it.
   */
  public static byte[] bank0(int every, int keys) {
    if (every < 0 || every > 255) {
      throw new IllegalArgumentException("every " + every);
    }
    if (keys < 0 || keys > MAX_KEYS) {
      throw new IllegalArgumentException(keys + " keys to type (at most " + MAX_KEYS + ")");
    }
    byte[] code = blob("mirror0.prg", BANK0);
    if ((code[INSTALL - BANK0] & 0xff) != 0x4c) {
      throw new IllegalStateException("mirror0.prg doesn't match Mirror");
    }
    code[CONTROL - BANK0 + EVERY] = (byte) every;
    code[CONTROL - BANK0 + KEYS] = (byte) keys;
    code[CONTROL - BANK0 + KEYS + 1] = (byte) (keys >> 8);
    return code;
  }

  /** The colour RAM part. */
  public static byte[] colourRam() {
    return colourRam(0);
  }

  /**
   * The colour RAM part, whose first tick sets the interval for {@code ticks} ticks a second
   * (1-{@link #MAX_TICKS}; rounded to every N-th interrupt: 50 a second PAL, 60 NTSC), or 0: as
   * set in the bank 0 part.
   */
  public static byte[] colourRam(int ticks) {
    checkTicks(ticks, true);
    byte[] code = blob("mirror.prg", COLOUR_RAM_LOAD);
    if ((code[0] & 0xff) != 0x4c || code[RATE] != 0) {
      throw new IllegalStateException("mirror.prg doesn't match Mirror");
    }
    code[RATE] = (byte) ticks;
    return code;
  }

  private static void checkTicks(int ticks, boolean zero) {
    if (ticks < (zero ? 0 : 1) || ticks > MAX_TICKS) {
      throw new IllegalArgumentException("ticks a second " + ticks + " (1-" + MAX_TICKS + ")");
    }
  }

  /**
   * The control datagram that sets a running mirror to {@code ticks} ticks a second: to all nodes
   * ({@code ff02::1}, as the key frames: while a program runs nothing on the MEGA65 answers
   * neighbor solicitations) on port {@link Target#MEGA65_PORT}. The mirror takes it at its next
   * tick; its row datagrams then show the new interval ({@link Screen#every}).
   */
  public static void sendTicks(Target target, int ticks) throws IOException {
    checkTicks(ticks, false);
    sendControl(target, ticks);
  }

  /**
   * The control datagram that asks a running mirror for every row at its next tick (for a
   * receiver that just started or lost a datagram; otherwise the rows come only as they change,
   * and one a tick in turn). Mirrors loaded before m65fs knew it ignore it.
   */
  public static void sendAll(Target target) throws IOException {
    sendControl(target, 0);
  }

  private static void sendControl(Target target, int n) throws IOException {
    Objects.requireNonNull(target.networkInterface(), "the MEGA65's network interface");
    byte[] allNodes = {(byte) 0xff, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};
    var to = new java.net.InetSocketAddress(
        java.net.Inet6Address.getByAddress(null, allNodes, target.networkInterface()), Target.MEGA65_PORT);
    byte[] d = Arrays.copyOf(CONTROL_MAGIC, 6);
    d[4] = (byte) n;
    d[5] = (byte) ~n;
    try (var socket = new java.net.DatagramSocket()) {
      socket.send(new java.net.DatagramPacket(d, d.length, to));
    }
  }

  /** The interval for {@code ticks} ticks a second at {@code fps} interrupts a second, as mirror.a rounds it. */
  public static int every(int ticks, int fps) {
    return Math.max(1, (fps + ticks / 2) / ticks);
  }

  private static byte[] blob(String resource, int load) {
    String path = "/io/github/paw/m65fs/blobs/" + resource;
    try (InputStream in = Objects.requireNonNull(Mirror.class.getResourceAsStream(path), "missing resource " + path)) {
      byte[] prg = in.readAllBytes();
      if (prg.length < 3 || ((prg[0] & 0xff) | (prg[1] & 0xff) << 8) != load) {
        throw new IllegalStateException(resource + " doesn't match Mirror");
      }
      return Arrays.copyOfRange(prg, 2, prg.length);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The receiver's copy of the screen, kept up to date by {@link #apply}. */
  public static final class Screen {
    private int step;
    private int rows;
    private byte[] chars = new byte[0];
    private byte[] colours = new byte[0];
    private int expected = -1;
    private long datagrams;
    private int every;
    private int fps;
    private long lost;
    private long scrolls;
    private final java.util.ArrayDeque<byte[][]> scrolledOff = new java.util.ArrayDeque<>();
    private final int keep;
    private final java.util.BitSet pending = new java.util.BitSet();  // rows a scroll left to be sent
    private final java.util.BitSet known = new java.util.BitSet();    // rows received (or scrolled from such)
    private long unsettledSince;

    /** A copy that keeps no rows scrolled off the top. */
    public Screen() {
      this(0);
    }

    /** A copy that keeps up to {@code keep} rows scrolled off the top, for {@link #takeScrolledOff}. */
    public Screen(int keep) {
      this.keep = keep;
    }

    /** Bytes per row (0 before the first datagram). */
    public int step() {
      return step;
    }

    public int rows() {
      return rows;
    }

    /** Screen codes, {@link #step} per row. */
    public byte[] chars() {
      return chars;
    }

    /** Colours (low nibble), as {@link #chars}. */
    public byte[] colours() {
      return colours;
    }

    /** Whether every row has come (since the screen's size last changed); blank until then. */
    public boolean complete() {
      return rows > 0 && known.cardinality() == rows;
    }

    /** The mirror's interval: a tick every so many interrupts (0: not known, an older mirror). */
    public int every() {
      return every;
    }

    /** Interrupts a second on the MEGA65: 50 (PAL) or 60 (NTSC), 0 if not known. */
    public int fps() {
      return fps;
    }

    /** Ticks a second (0 if not known). */
    public double ticks() {
      return every == 0 || fps == 0 ? 0 : (double) fps / every;
    }

    public long datagrams() {
      return datagrams;
    }

    /**
     * Whether the rows a scroll left behind have come: a tick sends the scroll first, then the new
     * rows (8 to a datagram); in between the copy shows the old rows where the new ones go.
     */
    public boolean settled() {
      return pending.isEmpty();
    }

    /** When (System.nanoTime() in ms) the copy stopped being {@link #settled}, if it isn't. */
    public long unsettledSince() {
      return unsettledSince;
    }

    /** Datagrams missed, by their sequence numbers. */
    public long lost() {
      return lost;
    }

    public long scrolls() {
      return scrolls;
    }

    /**
     * The rows that scrolled off the top of the screen since the last call, oldest first: each
     * its screen codes and its colours. Only scroll messages that start at the top row count
     * (as the editor scrolls the whole screen); a cleared screen isn't scrolled off.
     */
    public java.util.List<byte[][]> takeScrolledOff() {
      var rows = new java.util.ArrayList<>(scrolledOff);
      scrolledOff.clear();
      return rows;
    }

    /**
     * Applies one datagram's payload; false if it isn't one (wrong magic, inconsistent sizes),
     * then nothing changes. A new size clears the copy; sequence number 0 is an install (m65.run),
     * not a loss.
     */
    public boolean apply(byte[] d, int length) {
      if (length < HEADER || !Arrays.equals(d, 0, 4, MAGIC, 0, 4)) {
        return false;
      }
      int st = d[6] & 0xff;
      int rw = d[7] & 0xff;
      int first = d[8] & 0xff;
      int n = d[9];  // signed for scrolls
      int top = d[10] & 0xff;
      int bot = d[11] & 0xff;
      if (st == 0 || rw == 0) {
        return false;
      }
      if (first == 0xff) {
        if (length != HEADER || n == 0 || top > bot || bot >= rw || Math.abs(n) > bot - top) {
          return false;
        }
      } else if (first + (n & 0xff) > rw || length != HEADER + 2 * (n & 0xff) * st) {
        return false;
      }
      int seq = (d[4] & 0xff) << 8 | (d[5] & 0xff);
      if (expected >= 0 && seq != expected && seq != 0) {
        lost += (seq - expected) & 0xffff;
      }
      expected = (seq + 1) & 0xffff;
      datagrams++;
      if (first != 0xff) {  // rows: top and bottom carry the rate (0: an older mirror)
        every = top;
        fps = bot;
      }
      if (st != step || rw != rows) {
        step = st;
        rows = rw;
        chars = new byte[st * rw];
        Arrays.fill(chars, (byte) ' ');  // rows not received yet: blank (screen code 32)
        colours = new byte[st * rw];
        pending.clear();
        known.clear();
      }
      if (first == 0xff) {
        scrolls++;
        for (int r = 0; top == 0 && r < n && keep > 0; r++) {
          scrolledOff.add(new byte[][] {Arrays.copyOfRange(chars, r * st, (r + 1) * st),
              Arrays.copyOfRange(colours, r * st, (r + 1) * st)});
          if (scrolledOff.size() > keep) {
            scrolledOff.removeFirst();
          }
        }
        // up by n: rows top .. bot-n get rows top+n .. bot; down: rows top+|n| .. bot get top .. bot-|n|
        int from = n > 0 ? top + n : top;
        int to = n > 0 ? top : top - n;
        int count = (bot - top + 1 - Math.abs(n)) * st;
        System.arraycopy(chars, from * st, chars, to * st, count);
        System.arraycopy(colours, from * st, colours, to * st, count);
        var moved = known.get(from, from + count / st);
        known.clear(to, to + count / st);
        for (int r = moved.nextSetBit(0); r >= 0; r = moved.nextSetBit(r + 1)) {
          known.set(to + r);
        }
        if (pending.isEmpty()) {
          unsettledSince = System.nanoTime() / 1_000_000;
        }
        pending.set(n > 0 ? bot - n + 1 : top, n > 0 ? bot + 1 : top - n);  // the rows that follow
      } else {
        pending.clear(first, first + (n & 0xff));
        known.set(first, first + (n & 0xff));
        int count = (n & 0xff) * st;
        System.arraycopy(d, HEADER, chars, first * st, count);
        System.arraycopy(d, HEADER + count, colours, first * st, count);
      }
      return true;
    }
  }
}
