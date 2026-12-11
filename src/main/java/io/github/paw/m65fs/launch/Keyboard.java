package io.github.paw.m65fs.launch;

import io.github.paw.m65fs.transport.Target;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Typing on the MEGA65's keyboard from this computer, with no code on the MEGA65 and nothing
 * stopped: the Ethernet controller takes frames with {@code $65 "GSKEYCODE"} at frame offset 100
 * as PS/2 key events and puts them into the keyboard matrix, as a PS/2 keyboard would
 * ({@code mega65-core/src/vhdl/ethernet.vhdl}, {@code ps2_to_matrix.vhdl}). It needs Ethernet
 * remote control (SHIFT+£), as the rest of m65fs. The key code $8000 in such a frame is the
 * hypervisor trap (the frame loop's trigger, {@code HyppoSession}); every other one is a key.
 *
 * <p>A key code is a PS/2 set 2 scan code, bit 8 for an extended one ($E0 prefix) and bit 12 for
 * a release. The keys and their codes are those of {@code ps2_to_matrix.vhdl}'s case statements:
 * the C64 matrix plus the MEGA65's extra row, with the PS/2 keyboard's own layout for the keys a
 * PC keyboard lacks (Insert = £, Delete = ↑, Home = CLR/HOME, PgUp = RESTORE, Esc = RUN/STOP).
 *
 * <p>The keyboard scanner needs a key down for about 20 ms and up as long (measured: 10 ms loses
 * or mixes up keys), so {@link Sender} types at most 25 keys a second, one at a time; RUN/STOP and
 * RESTORE stay down 100 ms, as the KERNAL looks at them only once per interrupt. A lost
 * release would leave a key held down: each frame goes out twice (a second press or release
 * changes nothing), and {@link Sender#close} releases every key it pressed.
 */
public final class Keyboard {

  /** The payload offset of the magic (frame offset 100, as in the trigger frame). */
  static final int MAGIC_OFFSET = 0x24;

  /** Payload bytes of a key frame. */
  static final int FRAME_LEN = 128;

  private static final byte[] MAGIC = {0x65, 'G', 'S', 'K', 'E', 'Y', 'C', 'O', 'D', 'E'};

  /** Key code bit: a release. */
  public static final int RELEASE = 0x1000;

  // keys (PS/2 set 2; 0x1xx = extended), as ps2_to_matrix.vhdl maps them
  static final int DEL = 0x66;
  public static final int RETURN = 0x5a;
  static final int CRSR_RIGHT = 0x174;
  /**
   * PS/2 left and up: not sent (m65.mirror -i sends SHIFT+CRSR→ and SHIFT+CRSR↓ instead, see
   * {@link Decoder}), but released, as older versions sent them.
   */
  static final int CRSR_LEFT = 0x16b;
  static final int CRSR_UP = 0x175;
  static final int CRSR_DOWN = 0x172;
  static final int F1 = 0x05;
  static final int F3 = 0x04;
  static final int F5 = 0x03;
  static final int F7 = 0x83;
  static final int F9 = 0x01;
  static final int F11 = 0x78;
  static final int F13 = 0x07;
  static final int LSHIFT = 0x12;
  static final int CTRL = 0x14;
  static final int MEGA = 0x11f;     // C= / MEGA
  static final int SPACE = 0x29;
  static final int RUN_STOP = 0x76;
  static final int HOME = 0x16c;
  static final int RESTORE = 0x17d;
  static final int TAB = 0x0d;
  static final int POUND = 0x170;    // £
  static final int UP_ARROW = 0x171; // ↑
  static final int LEFT_ARROW = 0x0e; // ←

  /** One key typed: modifiers held while it is pressed (none, SHIFT, CTRL or MEGA), then the key. */
  public record Stroke(int modifier, int key) {
    public static Stroke of(int key) {
      return new Stroke(0, key);
    }

    static Stroke shifted(int key) {
      return new Stroke(LSHIFT, key);
    }
  }

  /** The characters there are keys for (C64 layout), unshifted. */
  private static final Map<Integer, Integer> KEYS = new HashMap<>();
  /** The characters typed with SHIFT. */
  private static final Map<Integer, Integer> SHIFTED = new HashMap<>();

  static {
    String letters = "abcdefghijklmnopqrstuvwxyz";
    int[] letterKeys = {0x1c, 0x32, 0x21, 0x23, 0x24, 0x2b, 0x34, 0x33, 0x43, 0x3b, 0x42, 0x4b, 0x3a, 0x31,
        0x44, 0x4d, 0x15, 0x2d, 0x1b, 0x2c, 0x3c, 0x2a, 0x1d, 0x22, 0x35, 0x1a};
    for (int i = 0; i < 26; i++) {
      KEYS.put((int) letters.charAt(i), letterKeys[i]);
      SHIFTED.put((int) Character.toUpperCase(letters.charAt(i)), letterKeys[i]);
    }
    int[] digitKeys = {0x45, 0x16, 0x1e, 0x26, 0x25, 0x2e, 0x36, 0x3d, 0x3e, 0x46};
    for (int d = 0; d < 10; d++) {
      KEYS.put('0' + d, digitKeys[d]);
    }
    String shiftedDigits = "!\"#$%&'()";  // SHIFT+1 .. SHIFT+9
    for (int d = 0; d < shiftedDigits.length(); d++) {
      SHIFTED.put((int) shiftedDigits.charAt(d), digitKeys[d + 1]);
    }
    KEYS.put((int) ' ', SPACE);
    KEYS.put((int) '+', 0x4e);
    KEYS.put((int) '-', 0x55);
    KEYS.put((int) '.', 0x49);
    KEYS.put((int) ':', 0x4c);
    KEYS.put((int) '@', 0x54);
    KEYS.put((int) ',', 0x41);
    KEYS.put((int) '*', 0x5b);
    KEYS.put((int) ';', 0x52);
    KEYS.put((int) '=', 0x5d);
    KEYS.put((int) '/', 0x4a);
    KEYS.put((int) '£', POUND);
    KEYS.put((int) '\\', POUND);      // PETSCII $5C
    KEYS.put((int) '↑', UP_ARROW);
    KEYS.put((int) '^', UP_ARROW);    // PETSCII $5E
    KEYS.put((int) '←', LEFT_ARROW);
    KEYS.put((int) '_', LEFT_ARROW);  // PETSCII $5F
    SHIFTED.put((int) '[', 0x4c);     // SHIFT+:
    SHIFTED.put((int) ']', 0x52);     // SHIFT+;
    SHIFTED.put((int) '<', 0x41);     // SHIFT+,
    SHIFTED.put((int) '>', 0x49);     // SHIFT+.
    SHIFTED.put((int) '?', 0x4a);     // SHIFT+/
    SHIFTED.put((int) 'π', UP_ARROW); // SHIFT+↑
  }

  private Keyboard() {}

  /**
   * The keystroke that types {@code c} (C64 layout: lower case letters unshifted, upper case with
   * SHIFT, as on the machine), or empty if no key types it.
   */
  public static Optional<Stroke> forChar(int c) {
    Integer k = KEYS.get(c);
    if (k != null) {
      return Optional.of(Stroke.of(k));
    }
    k = SHIFTED.get(c);
    return k == null ? Optional.empty() : Optional.of(Stroke.shifted(k));
  }

  /**
   * Presses RUN/STOP once, as by hand: down for {@link Sender#LONG_HOLD_MS} (the KERNAL looks at
   * it once per interrupt), then up; each frame twice, as {@link Sender} sends them. Stops what
   * BASIC runs (BREAK) and LIST, DIR and the like; returns when the key is up again.
   */
  public static void pressRunStop(Target target) throws IOException {
    try (var s = new Sender(target)) {
      s.type(Stroke.of(RUN_STOP));
      s.awaitTyped(Duration.ofSeconds(1));
    }
  }

  /** The payload of the frame that sends {@code keycode} (a key code, {@link #RELEASE} for a release). */
  public static byte[] frame(int keycode) {
    if (keycode < 0 || keycode > 0xffff || keycode == 0x8000) {
      throw new IllegalArgumentException(String.format("key code $%04X", keycode));
    }
    byte[] p = new byte[FRAME_LEN];
    System.arraycopy(MAGIC, 0, p, MAGIC_OFFSET, MAGIC.length);
    p[MAGIC_OFFSET + MAGIC.length] = (byte) keycode;
    p[MAGIC_OFFSET + MAGIC.length + 1] = (byte) (keycode >> 8);
    return p;
  }

  /**
   * Turns what a terminal sends into keystrokes. Characters as {@link #forChar}; RETURN,
   * Backspace (DEL), Tab, Esc (RUN/STOP), the cursor keys, Home (with Shift: CLR), Insert (£),
   * Delete (↑), PgUp (RESTORE), F1-F8 (F2 = SHIFT+F1, as on the machine), F9-F12 (F9, F10 = SHIFT+F9,
   * F11, F12 = SHIFT+F11); Ctrl+letter: CTRL+letter; Alt+key (Esc first): MEGA+key. Ctrl+C is
   * RUN/STOP as well (as in m65.cmd), Ctrl+D {@link #QUIT}. A sequence must come in one read, as
   * terminals send them.
   */
  public static final class Decoder {
    /** Ctrl+D: the user wants to quit. */
    public static final Stroke QUIT = new Stroke(-1, -1);

    private static final Map<String, Stroke> SEQUENCES = new HashMap<>();

    static {
      // Up and left as on the C64's matrix, SHIFT first: the core turns PS/2 up and left into
      // RIGHT SHIFT + CRSR↓/→ in the matrix, and its key converter, scanning one key a cycle, may
      // find CRSR before SHIFT and type down or right (seen: about every third press)
      for (String p : List.of("[", "O")) {
        SEQUENCES.put(p + "A", Stroke.shifted(CRSR_DOWN));
        SEQUENCES.put(p + "B", Stroke.of(CRSR_DOWN));
        SEQUENCES.put(p + "C", Stroke.of(CRSR_RIGHT));
        SEQUENCES.put(p + "D", Stroke.shifted(CRSR_RIGHT));
        SEQUENCES.put(p + "H", Stroke.of(HOME));
      }
      SEQUENCES.put("[1;2H", Stroke.shifted(HOME));  // Shift+Home: CLR
      SEQUENCES.put("[1~", Stroke.of(HOME));
      SEQUENCES.put("[7~", Stroke.of(HOME));
      SEQUENCES.put("[2~", Stroke.of(POUND));        // Insert
      SEQUENCES.put("[3~", Stroke.of(UP_ARROW));     // Delete
      SEQUENCES.put("[5~", Stroke.of(RESTORE));      // PgUp
      Stroke[] f = {Stroke.of(F1), Stroke.shifted(F1), Stroke.of(F3), Stroke.shifted(F3), Stroke.of(F5),
          Stroke.shifted(F5), Stroke.of(F7), Stroke.shifted(F7), Stroke.of(F9), Stroke.shifted(F9), Stroke.of(F11),
          Stroke.shifted(F11)};
      String[] csi = {"[11~", "[12~", "[13~", "[14~", "[15~", "[17~", "[18~", "[19~", "[20~", "[21~", "[23~", "[24~"};
      for (int i = 0; i < f.length; i++) {
        SEQUENCES.put(csi[i], f[i]);
      }
      SEQUENCES.put("OP", f[0]);
      SEQUENCES.put("OQ", f[1]);
      SEQUENCES.put("OR", f[2]);
      SEQUENCES.put("OS", f[3]);
    }

    private final byte[] pending = new byte[4];  // an unfinished UTF-8 character
    private int pendingLength;
    private static void typed(int c, List<Stroke> out) {
      forChar(c).ifPresent(out::add);
    }

    /** The keystrokes in {@code n} bytes read from the terminal; unknown input is dropped. */
    public List<Stroke> decode(byte[] b, int n) {
      var out = new ArrayList<Stroke>();
      int i = 0;
      while (i < n) {
        int c = b[i] & 0xff;
        if (pendingLength > 0 || c >= 0x80) {
          i = utf8(b, i, n, out);
          continue;
        }
        i++;
        if (c == 0x1b) {
          i = escape(b, i, n, out);
        } else if (c == 0x03) {
          out.add(Stroke.of(RUN_STOP));
        } else if (c == 0x04) {
          out.add(QUIT);
        } else if (c == '\r' || c == '\n') {
          out.add(Stroke.of(RETURN));
        } else if (c == 0x7f || c == 0x08) {
          out.add(Stroke.of(DEL));
        } else if (c == '\t') {
          out.add(Stroke.of(TAB));
        } else if (c >= 1 && c <= 26) {
          out.add(new Stroke(CTRL, KEYS.get('a' + c - 1)));
        } else {
          typed(c, out);
        }
      }
      return out;
    }

    private int escape(byte[] b, int i, int n, List<Stroke> out) {
      if (i >= n) {
        out.add(Stroke.of(RUN_STOP));  // Esc alone
        return i;
      }
      int c = b[i] & 0xff;
      if (c == '[' || c == 'O') {
        int end = i + 1;
        while (end < n && ((b[end] >= '0' && b[end] <= '9') || b[end] == ';')) {
          end++;
        }
        if (end < n) {
          String seq = new String(b, i, end + 1 - i, StandardCharsets.US_ASCII);
          Stroke s = SEQUENCES.get(seq);
          if (s == null && seq.matches("\\[1;\\d+[ABCD]")) {  // a cursor key with a modifier
            s = SEQUENCES.get("[" + seq.charAt(seq.length() - 1));
          }
          if (s != null) {
            out.add(s);
          }
          return end + 1;
        }
        return n;
      }
      if (c == 0x1b) {
        out.add(Stroke.of(RUN_STOP));
        return i;  // the second Esc starts anew
      }
      // Alt+key: MEGA+key (the C= graphics, MEGA+digit colours)
      forChar(c).ifPresent(s -> out.add(s.modifier() == 0 ? new Stroke(MEGA, s.key()) : s));
      return i + 1;
    }

    private int utf8(byte[] b, int i, int n, List<Stroke> out) {
      pending[pendingLength++] = b[i++];
      int lead = pending[0] & 0xff;
      int need = lead >= 0xf0 ? 4 : lead >= 0xe0 ? 3 : lead >= 0xc0 ? 2 : 1;
      if (pendingLength >= need) {
        String s = new String(pending, 0, pendingLength, StandardCharsets.UTF_8);
        pendingLength = 0;
        s.codePoints().forEach(cp -> typed(cp, out));
      }
      return i;
    }
  }

  /**
   * Sends keystrokes to the MEGA65, one at a time, at the speed its keyboard scanner takes them,
   * from a thread of its own; {@link #type} queues them.
   */
  /** Every key code a {@link Sender} may press: the characters' keys, the special keys, the modifiers. */
  static java.util.SortedSet<Integer> sendable() {
    var keys = new java.util.TreeSet<Integer>(KEYS.values());
    keys.addAll(SHIFTED.values());
    keys.addAll(List.of(DEL, RETURN, CRSR_RIGHT, CRSR_LEFT, CRSR_UP, CRSR_DOWN, F1, F3, F5, F7, F9, F11, F13,
        LSHIFT, CTRL, MEGA, SPACE, RUN_STOP, HOME, RESTORE, TAB, POUND, UP_ARROW, LEFT_ARROW));
    return keys;
  }

  public static final class Sender implements AutoCloseable {
    static final long HOLD_MS = 20;
    /**
     * RUN/STOP and RESTORE: the KERNAL reads RUN/STOP from the matrix once per interrupt (every
     * 20 ms in PAL), not from the typing queue, so it stays down over several interrupts.
     */
    static final long LONG_HOLD_MS = 100;
    static final long GAP_MS = 20;
    static final long MODIFIER_MS = 5;
    /** After this long without typing, every key is released again. */
    static final long IDLE_MS = 1000;

    private final DatagramSocket socket;
    private final InetSocketAddress to;
    private final LinkedBlockingQueue<Stroke> queue = new LinkedBlockingQueue<>();
    private final Thread thread;
    private volatile IOException failure;

    /** Sends to all nodes ({@code ff02::1}) on {@code target}'s network interface, port {@link Target#MEGA65_PORT}. */
    public Sender(Target target) throws IOException {
      Objects.requireNonNull(target.networkInterface(), "the MEGA65's network interface");
      byte[] allNodes = {(byte) 0xff, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};
      to = new InetSocketAddress(Inet6Address.getByAddress(null, allNodes, target.networkInterface()),
          Target.MEGA65_PORT);
      socket = new DatagramSocket();
      releaseAll();  // keys left down by an earlier sender
      thread = new Thread(this::run, "m65 keys");
      thread.setDaemon(true);
      thread.start();
    }

    /** Queues {@code s} to be typed. */
    public void type(Stroke s) throws IOException {
      if (failure != null) {
        throw failure;
      }
      busy = true;
      queue.add(Objects.requireNonNull(s));
    }

    /** Keystrokes queued and not yet typed. */
    public int queued() {
      return queue.size();
    }

    private volatile boolean busy;

    /** Waits until every queued keystroke is typed (its key up again), at most {@code timeout}. */
    public void awaitTyped(Duration timeout) throws IOException {
      long until = System.nanoTime() + timeout.toNanos();
      try {
        while ((!queue.isEmpty() || busy) && System.nanoTime() < until) {
          Thread.sleep(5);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new java.io.InterruptedIOException();
      }
      if (failure != null) {
        throw failure;
      }
    }

    private void run() {
      try {
        boolean typed = false;
        while (true) {
          Stroke s = queue.poll(IDLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
          if (s == null) {
            if (typed) {
              releaseAll();  // a release lost on the way would leave its key down
              typed = false;
            }
            continue;
          }
          typed = true;
          if (s.modifier() != 0) {
            send(s.modifier());
            Thread.sleep(MODIFIER_MS);
          }
          send(s.key());
          Thread.sleep(holdMillis(s));
          send(s.key() | RELEASE);
          if (s.modifier() != 0) {
            Thread.sleep(MODIFIER_MS);
            send(s.modifier() | RELEASE);
          }
          Thread.sleep(GAP_MS);
          if (queue.isEmpty()) {
            busy = false;                // (awaitTyped also looks at the queue)
          }
        }
      } catch (InterruptedException e) {
        // closed
      } catch (IOException e) {
        failure = e;
      }
    }

    /** How long {@code s}'s key stays down. */
    static long holdMillis(Stroke s) {
      return s.key() == RUN_STOP || s.key() == RESTORE ? LONG_HOLD_MS : HOLD_MS;
    }

    /**
     * Releases every key a {@link Sender} can press ({@link #sendable}). A key stays down in the
     * core's matrix until its release comes, across resets; one left down (a lost frame, a sender
     * killed) hides RUN/STOP from the KERNAL, which takes a key in column 1 or 6 as SHIFT+RUN/STOP.
     * Releasing a key that is up changes nothing, for these keys (not Caps Lock or HELP, whose
     * release toggles a state).
     */
    private void releaseAll() throws IOException {
      for (int k : sendable()) {
        send(k | RELEASE);
      }
    }

    private void send(int keycode) throws IOException {
      byte[] f = frame(keycode);
      var p = new DatagramPacket(f, f.length, to);
      socket.send(p);
      socket.send(p);  // a lost release would leave the key down
    }

    /** Stops typing (what is queued is dropped) and releases every key. */
    @Override
    public void close() {
      thread.interrupt();
      try {
        thread.join(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      try {
        releaseAll();
      } catch (IOException e) {
        // nothing more to do
      } finally {
        socket.close();
      }
    }
  }
}
