package io.github.paw.m65fs.launch;

import io.github.paw.m65fs.hyppo.HyppoSession;
import io.github.paw.m65fs.hyppo.Starter;
import io.github.paw.m65fs.transport.Target;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Starts programs on a MEGA65 through the frame loop ({@link HyppoSession}): loads them into
 * memory, attaches disk images and resets the machine ({@link Starter}). Needs remote mode
 * (DIP switch 2 on, and SHIFT+£ since the last reset) and a core with the run-and-continue trap.
 *
 * <p>Every call takes over the machine: whatever is running is replaced, and the MEGA65 is
 * reset into C64 mode (as with {@code GO64}) or MEGA65 mode. A running m65fs file system session
 * must be closed first ({@code Mega65FileSystem.closeAndBoot} / {@code closeAndRun} do that).
 */
public final class Mega65Launcher {

  private static final Logger LOG = System.getLogger(Mega65Launcher.class.getName());

  private Mega65Launcher() {}

  /** Load address of a C64 BASIC program. */
  public static final int BASIC_START = 0x0801;
  /** Load address of a MEGA65 (BASIC 65) program. */
  public static final int BASIC65_START = 0x2001;
  /** Longest disk image name the hypervisor takes. */
  public static final int MAX_IMAGE_NAME = 63;

  /** The load address of a program file; checks that it fits below $10000. */
  public static int loadAddress(byte[] prg) {
    if (prg.length < 3) {
      throw new IllegalArgumentException("Program file too short");
    }
    int load = (prg[0] & 0xff) | (prg[1] & 0xff) << 8;
    if (load + prg.length - 2 > 0x10000) {
      throw new IllegalArgumentException(String.format("program at $%04X with %d bytes extends beyond $FFFF",
          load, prg.length - 2));
    }
    return load;
  }

  /** Validates a disk image name (printable ASCII, at most {@link #MAX_IMAGE_NAME} characters). */
  public static void checkImageName(String name) {
    if (name.isEmpty() || name.length() > MAX_IMAGE_NAME || !name.chars().allMatch(c -> c >= 0x20 && c < 0x7f)) {
      throw new IllegalArgumentException("Disk image name must be 1.." + MAX_IMAGE_NAME
          + " printable ASCII characters: " + name);
    }
  }

  /**
   * Options for {@link #runPrg}.
   *
   * @param mount D81 image in the SD card root to attach as drive 0, or {@code null}
   * @param video video standard to switch to on reset
   * @param run RUN the program after the reset (otherwise it is only loaded)
   * @param jumpAddress instead of resetting, jump to this address after loading (machine code
   *     that initialises the machine itself)
   * @param mode with {@code jumpAddress}: reset into this mode first and start the code from a
   *     BASIC line ({@code SYS}), or {@code null} to jump without a reset
   * @param netprint install the network printer on device 4 ({@link NetPrint}, shown by
   *     m65.tail; MEGA65 and C64 mode, not with a jump address); in MEGA65 mode the screen mirror
   *     ({@link Mirror}) comes with it
   * @param mirror with the network printer in MEGA65 mode: the screen mirror's ticks a second
   *     (1-{@link Mirror#MAX_TICKS}; 0: loaded, but off)
   * @param keys with the network printer in MEGA65 mode: keys (PETSCII) to type after the reset
   *     instead of RUN, as if typed ahead on the keyboard, or {@code null}; see {@link Mirror}
   */
  public record Options(String mount, Video video, boolean run, OptionalInt jumpAddress, MachineMode mode,
      boolean netprint, int mirror, byte[] keys) {
    public Options {
      Objects.requireNonNull(video);
      Objects.requireNonNull(jumpAddress);
      if (mirror < 0 || mirror > Mirror.MAX_TICKS) {
        throw new IllegalArgumentException("mirror ticks a second " + mirror + " (0-" + Mirror.MAX_TICKS + ")");
      }
      if (mount != null) {
        checkImageName(mount);
      }
      if (keys != null) {
        if (keys.length > Mirror.MAX_KEYS) {
          throw new IllegalArgumentException(keys.length + " keys to type (at most " + Mirror.MAX_KEYS + ")");
        }
        keys = keys.clone();
      }
    }

    public static Options defaults() {
      return new Options(null, Video.UNCHANGED, true, OptionalInt.empty(), null, true, 0, null);
    }

    @Override
    public byte[] keys() {
      return keys == null ? null : keys.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Options p && Objects.equals(mount, p.mount) && video == p.video && run == p.run
          && jumpAddress.equals(p.jumpAddress) && mode == p.mode && netprint == p.netprint && mirror == p.mirror
          && Arrays.equals(keys, p.keys);
    }

    @Override
    public int hashCode() {
      return Objects.hash(mount, video, run, jumpAddress, mode, netprint, mirror, Arrays.hashCode(keys));
    }

    @Override
    public String toString() {
      return "Options[mount=" + mount + ", video=" + video + ", run=" + run + ", jumpAddress=" + jumpAddress
          + ", mode=" + mode + ", netprint=" + netprint + ", mirror=" + mirror
          + ", keys=" + (keys == null ? "none" : keys.length) + "]";
    }

    public Options withMount(String image) {
      return new Options(image, video, run, jumpAddress, mode, netprint, mirror, keys);
    }

    public Options withVideo(Video v) {
      return new Options(mount, v, run, jumpAddress, mode, netprint, mirror, keys);
    }

    public Options withRun(boolean r) {
      return new Options(mount, video, r, jumpAddress, mode, netprint, mirror, keys);
    }

    public Options withJump(int address) {
      return new Options(mount, video, run, OptionalInt.of(address), mode, netprint, mirror, keys);
    }

    /** With a jump address: reset into {@code m} first (see {@link Options}). */
    public Options withMode(MachineMode m) {
      return new Options(mount, video, run, jumpAddress, m, netprint, mirror, keys);
    }

    public Options withNetprint(boolean n) {
      return new Options(mount, video, run, jumpAddress, mode, n, mirror, keys);
    }

    /** The screen mirror ticks {@code ticks} times a second (0: off); see {@link Options}. */
    public Options withMirror(int ticks) {
      return new Options(mount, video, run, jumpAddress, mode, netprint, ticks, keys);
    }

    /** Types {@code k} (PETSCII) after the reset instead of RUN; see {@link Options}. */
    public Options withKeys(byte[] k) {
      return new Options(mount, video, run, jumpAddress, mode, netprint, mirror, k);
    }
  }

  /**
   * What a disk boot does: mount {@code image}, reset into {@code mode}, load {@code program}
   * from drive 8 and run it.
   *
   * @param program the file name as in the disk directory (PETSCII)
   * @param loadAddress the program's load address
   */
  public record Boot(String image, MachineMode mode, byte[] program, int loadAddress) {
    public Boot {
      Objects.requireNonNull(image);
      Objects.requireNonNull(mode);
      checkImageName(image);
      program = program.clone();
    }

    @Override
    public byte[] program() {
      return program.clone();
    }

    public String programName() {
      return Petscii.toAscii(program);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Boot b && image.equals(b.image) && mode == b.mode && Arrays.equals(program, b.program)
          && loadAddress == b.loadAddress;
    }

    @Override
    public int hashCode() {
      return Objects.hash(image, mode, Arrays.hashCode(program), loadAddress);
    }

    @Override
    public String toString() {
      return String.format("boot %s: \"%s\" ($%04X) in %s mode", image, programName(), loadAddress, mode);
    }
  }

  /**
   * Decides how to boot a disk.
   *
   * @param image the image's name in the hypervisor's working directory
   * @param disk the image's directory
   * @param mode the mode, or {@code null} to choose by the program's load address ($2001 =
   *     MEGA65, anything else C64)
   * @param program the program to start (PETSCII), or {@code null} for the first program on the
   *     disk
   */
  public static Boot plan(String image, D81Image disk, MachineMode mode, byte[] program) throws IOException {
    D81Image.Entry entry = (program == null ? disk.firstProgram() : disk.program(program))
        .orElseThrow(() -> new IOException(program == null
            ? "no program on disk image " + image
            : "no program \"" + Petscii.toAscii(program) + "\" on disk image " + image));
    int load = disk.loadAddress(entry);
    return new Boot(image, mode != null ? mode : MachineMode.forLoadAddress(load), entry.name(), load);
  }

  /**
   * Boots a disk: mounts the image (in the hypervisor's working directory, contiguous),
   * resets into the boot's mode and loads and runs its program.
   *
   * <p>C64 mode: the reset mounts the image, then a small loader does
   * {@code LOAD"name",8,1} and {@code RUN}. MEGA65 mode: the reset happens without a disk (with
   * one the ROM would not start the program in memory) and a one-line BASIC 65 program does
   * {@code SYS addr:RUN"name"}, where the code at addr attaches the image through the hypervisor
   * (see {@link BootLoaders#mega65}).
   */
  public static void boot(Target target, Boot boot, Video video) throws IOException {
    boolean c64 = boot.mode() == MachineMode.C64;
    byte[] loader = loader(boot);
    LOG.log(Level.DEBUG, "{0} on {1}", boot, target);
    try (var s = HyppoSession.connect(target)) {
      requireMega65Rom(s);
      int end = writeProgram(s, loader);
      start(s, boot.mode(), Starter.FLAG_RUN, video, end, c64 ? boot.image() : null);
    }
  }

  /**
   * Loads a program file straight into memory (nothing is written to the SD card) and starts
   * it: a program at $0801 in C64 mode, one at $2001 in MEGA65 mode. Programs at other addresses
   * need {@link Options#withJump}.
   *
   * <p>With {@link Options#keys} (MEGA65 mode, with the network printer) the keys are typed
   * after the reset instead of RUN. {@code prg} may be {@code null} (with the network printer):
   * a reset into MEGA65 mode without a program, with the printer and the screen mirror (on with
   * {@link Options#mirror}) and the keys, if any.
   *
   * @return the mode the program was started in, or {@code null} for a jump
   * @throws IllegalArgumentException for other load addresses without a jump address (before
   *     anything is sent to the MEGA65)
   */
  public static MachineMode runPrg(Target target, byte[] prg, Options options) throws IOException {
    if (prg == null) {
      if (!options.netprint() || options.jumpAddress().isPresent()) {
        throw new IllegalArgumentException("Without a program: a reset into MEGA65 mode with the network printer "
            + "(not without it, nor with a jump address)");
      }
      LOG.log(Level.DEBUG, "reset into MEGA65 mode on {0}, without a program", target);
      try (var s = HyppoSession.connect(target)) {
        requireMega65Rom(s);
        start(s, MachineMode.MEGA65, netprint(s, target, MachineMode.MEGA65, options), options.video(), 0,
            options.mount());
      }
      return MachineMode.MEGA65;
    }
    if (options.keys() != null) {
      if (!options.netprint() || options.jumpAddress().isPresent()) {
        throw new IllegalArgumentException("Keys are typed by the network printer's code: not with a jump address "
            + "or without the printer");
      }
      if (loadAddress(prg) != BASIC65_START) {
        throw new IllegalArgumentException("Keys are typed in MEGA65 mode only: the program must load at $2001");
      }
    }
    int load = loadAddress(prg);
    MachineMode mode = null;
    if (options.jumpAddress().isEmpty()) {
      mode = switch (load) {
        case BASIC_START -> MachineMode.C64;
        case BASIC65_START -> MachineMode.MEGA65;
        default -> throw new IllegalArgumentException(String.format(
            "The program loads at $%04X: only $0801 (C64) and $2001 (MEGA65) programs can be RUN; "
                + "give a jump address for machine code", load));
      };
    }
    byte[] starter = null;
    if (mode == null && options.mode() != null) {
      // reset into the mode, then RUN a BASIC line that calls the code (the start resets or
      // jumps, not both): 0 SYS addr (C64 BASIC), 0 BANK0:SYS addr (BASIC 65)
      mode = options.mode();
      if (mode == MachineMode.MEGA65 && (options.jumpAddress().getAsInt() >= 0xc000 || load + prg.length - 2 > 0xc000)) {
        // checked on an R6: code at $C100 survives the reset, but BASIC 65 calls SYS with ROM and
        // I/O at $C000-$FFFF, so the code isn't there
        throw new IllegalArgumentException(String.format("In MEGA65 mode $C000-$FFFF is ROM and I/O when BASIC "
            + "starts the code (SYS): load it below $C000 (it is at $%04X-$%04X)", load, load + prg.length - 3));
      }
      starter = starter(mode, options.jumpAddress().getAsInt());
      int from = loadAddress(starter);
      int to = from + starter.length - 2;
      if (load < to && load + prg.length - 2 > from) {
        throw new IllegalArgumentException(String.format("The code at $%04X-$%04X overlaps the BASIC line that would "
            + "start it at $%04X: start it without a mode (no reset)", load, load + prg.length - 3, from));
      }
    }
    LOG.log(Level.DEBUG, "run {0} bytes at ${1} on {2} ({3})", prg.length - 2, Integer.toHexString(load), target,
        mode == null ? "jump" : mode);
    try (var s = HyppoSession.connect(target)) {
      if (mode != null) {                            // a jump alone leaves the ROM alone
        requireMega65Rom(s);
      }
      int end = writeProgram(s, prg);
      if (starter != null) {
        end = writeProgram(s, starter);
        start(s, mode, Starter.FLAG_RUN, options.video(), end, options.mount());
      } else if (mode == null) {
        if (options.mount() != null) {
          attach(s, options.mount());
        }
        Starter.jump(s, options.jumpAddress().getAsInt());
      } else {
        int flags = netprint(s, target, mode, options) | (options.run() ? Starter.FLAG_RUN : 0);
        start(s, mode, flags, options.video(), end, options.mount());
      }
    }
    return mode;
  }

  /**
   * Runs a program without a reset (see {@link AtReady}): BASIC must wait at READY in the
   * program's mode ($2001 MEGA65, $0801 C64). The MEGA65 continues with RUN typed (with
   * {@link Options#run}) or at READY with the program loaded. With {@link Options#keys}
   * (PETSCII) those are typed instead of RUN, as if typed ahead: the first 10 with the program,
   * the rest whenever BASIC has read the keyboard buffer empty (see {@link #typeRest});
   * {@code prg} may then be null (only the keys, in {@link Options#mode}, by default MEGA65 mode). With
   * {@link Options#netprint} the network printer (and with {@link Options#mirror} the screen
   * mirror) is installed, see {@link #installAtReady}.
   *
   * @return the mode the program runs in
   * @throws AtReady.NeedsResetException if BASIC doesn't wait at READY in that mode (nothing changed)
   */
  public static MachineMode runAtReady(Target target, byte[] prg, Options options) throws IOException {
    return runAtReady(target, prg, options, s -> { });
  }

  /** Something done in the session, before the keys go into the keyboard buffer. */
  @FunctionalInterface
  public interface BeforeKeys {
    void run(HyppoSession s) throws IOException;
  }

  /**
   * {@link #runAtReady(Target, byte[], Options)}, with {@code before} done in the session after
   * the program and the printer are loaded and before the keys go into the keyboard buffer (an
   * exception from it: no keys typed).
   */
  public static MachineMode runAtReady(Target target, byte[] prg, Options options, BeforeKeys before)
      throws IOException {
    MachineMode mode = prg != null ? modeOf(prg) : options.mode() != null ? options.mode() : MachineMode.MEGA65;
    long until = System.nanoTime() + READY_RETRY.toNanos();
    int typed;
    while (true) {
      try (var s = HyppoSession.connect(target)) {
        AtReady.require(mode, s.programRegisters(), memory(s));
        typed = loadAtReady(s, mode, prg, options, before);
        break;
      } catch (AtReady.NeedsResetException e) {
        if (System.nanoTime() > until) {
          throw e;
        }
      }
      try {
        Thread.sleep(KEY_POLL);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new java.io.InterruptedIOException();
      }
    }
    afterAtReady(target, mode, options, typed);
    return mode;
  }

  /** How long {@link #runAtReady} looks again when BASIC isn't at READY (still busy with a line typed before). */
  private static final Duration READY_RETRY = Duration.ofSeconds(1);

  /**
   * In a session with BASIC at READY in {@code mode} (checked): loads {@code prg} (if any),
   * installs the printer and mirror as {@code options} say and puts the first keys into the
   * keyboard buffer (RUN, or the first 10 of {@link Options#keys}).
   *
   * @return how many of the keys are in the buffer (0 without keys)
   */
  public static int loadAtReady(HyppoSession s, MachineMode mode, byte[] prg, Options options) throws IOException {
    return loadAtReady(s, mode, prg, options, x -> { });
  }

  private static int loadAtReady(HyppoSession s, MachineMode mode, byte[] prg, Options options, BeforeKeys before)
      throws IOException {
    AtReady.Memory m = memory(s);
    byte[] keys = options.keys();
    if (prg != null) {
      AtReady.load(mode, prg, options.run() && keys == null, m);
    }
    installAtReady(s, mode, options);
    before.run(s);
    return keys == null ? 0 : AtReady.feed(mode, keys, 0, m);
  }

  /** After a session with {@link #loadAtReady}: the mirror's rate, the rest of the keys. */
  public static void afterAtReady(Target target, MachineMode mode, Options options, int typed) throws IOException {
    if (mode == MachineMode.MEGA65 && options.netprint() && options.mirror() > 0) {
      Mirror.sendTicks(target, options.mirror());   // (a mirror loaded now takes it from colour RAM too)
    }
    if (options.keys() != null) {
      typeRest(target, mode, options.keys(), typed);
    }
  }

  /**
   * Installs the network printer for {@code mode} (with {@link Options#netprint}), in MEGA65
   * mode with the screen mirror (on with {@link Options#mirror}), into the MEGA65 paused at READY,
   * as the reset does: loads the driver and has the CPU call its install routine once when it
   * continues ({@link AtReady#call}). A printer installed before (the KERNAL's CHROUT vector
   * points into its code, or a driver installed after it goes on to it: {@link #printerBelow})
   * stays, so that nothing is hooked twice: it gets this computer's frame header, and the mirror is
   * switched on in its control block.
   */
  public static void installAtReady(HyppoSession s, MachineMode mode, Options options) throws IOException {
    if (!options.netprint()) {
      return;
    }
    NetPrint.Driver driver = NetPrint.Driver.of(mode);
    Optional<byte[]> printer = NetPrint.program(s.target(), driver);
    if (printer.isEmpty()) {
      if (options.mirror() > 0) {
        throw new IOException("Can't start the screen mirror: it needs this computer's MAC and link-local address "
            + "on the interface to " + s.target());
      }
      LOG.log(Level.DEBUG, "no network printer: no MAC or link-local address for {0}", s.target());
      return;
    }
    byte[] code = printer.get();
    boolean mega65 = driver == NetPrint.Driver.MEGA65;
    byte[] v = s.peek(CHROUT_VECTOR, 2);
    int chrout = (v[0] & 0xff) | (v[1] & 0xff) << 8;
    boolean installed = mega65 ? chrout >= Mirror.BANK0 && chrout < NetPrint.Driver.MEGA65.load + code.length
        : chrout >= NETPRINT64_STUB && chrout < NETPRINT64_STUB_END;
    if (!installed && mega65 && chrout < KERNAL_START) {
      installed = printerBelow(code, s.peek(driver.address, driver.frame - driver.load), chrout);
    }
    if (installed) {
      int h = driver.frame - driver.load;
      s.poke(driver.address + h, Arrays.copyOfRange(code, h, h + NetPrint.FRAME_HEADER));
      if (mega65 && options.mirror() > 0) {
        s.poke(Mirror.CONTROL + Mirror.EVERY, new byte[] {(byte) Mirror.DEFAULT_EVERY});
      }
      LOG.log(Level.DEBUG, "network printer installed before (CHROUT ${0}): kept", Integer.toHexString(chrout));
      return;
    }
    s.poke(driver.address, code);
    s.poke(driver.capture, new byte[] {0});            // (install leaves it: m65.cmd may set it before)
    byte[] map = null;
    if (mega65) {
      s.poke(Mirror.COLOUR_RAM, Mirror.colourRam(options.mirror()));
      s.poke(Mirror.BANK0, Mirror.bank0(options.mirror() > 0 ? Mirror.DEFAULT_EVERY : 0, 0));
    } else {                                   // its window: $4000-$5FFF onto the driver
      int offset = driver.address - driver.load;
      map = new byte[] {(byte) (0x40 | offset >> 16), (byte) (offset >> 8), 0, 0};
    }
    s.setProgramRegisters(AtReady.call(s.programRegisters(), memory(s), driver.load, map));
  }

  /** The KERNAL's CHROUT vector (C64 and C65 KERNAL). */
  private static final int CHROUT_VECTOR = 0x326;
  /** Vectors from here up point into the ROM: no driver in RAM hooks them. */
  static final int KERNAL_START = 0x8000;

  /** netprint.a: its table of the vectors before install ({@code oldv}), and CHROUT's place in it. */
  static final int OLDV = 7;
  static final int OLDV_CHROUT = OLDV + 6;
  static final int OLDV_END = OLDV + 2 * 9;

  /**
   * Whether the MEGA65 printer is still hooked in below a driver installed after it (a BASIC wedge
   * such as a disk driver, whose CHROUT goes on to the printer's): its code is at its place
   * ({@code memory}: from its load address up to its frame header; the code after {@code oldv} as
   * in {@code code}), CHROUT points to RAM, and not to what the printer saved as the one before it.
   * Loading it again there would make the new printer's "before" the wedge, whose "before" is the
   * printer: the two would call each other until the stack overflows. After a reset the vectors
   * point into the ROM again: a printer left in memory is not hooked then.
   */
  static boolean printerBelow(byte[] code, byte[] memory, int chrout) {
    int end = memory.length;
    if (chrout >= KERNAL_START || end <= OLDV_END || code.length < end
        || !Arrays.equals(memory, 0, 3, code, 0, 3) || !Arrays.equals(memory, OLDV_END, end, code, OLDV_END, end)) {
      return false;
    }
    int saved = (memory[OLDV_CHROUT] & 0xff) | (memory[OLDV_CHROUT + 1] & 0xff) << 8;
    return saved != chrout;
  }

  /** netprint64.a's stub in C64 memory, where the KERNAL vectors point while it is installed. */
  private static final int NETPRINT64_STUB = 0x2a7;
  private static final int NETPRINT64_STUB_END = 0x300;

  /** How often {@link #typeRest} looks whether BASIC has read the keyboard buffer. */
  private static final Duration KEY_POLL = Duration.ofMillis(20);
  /** {@link #typeRest} gives up when BASIC reads no key for this long. */
  static final Duration KEY_STALL = Duration.ofSeconds(30);

  /**
   * Hands the keys from {@code from} on to the MEGA65 (MEGA65 mode), up to 10 whenever its
   * keyboard buffer is empty (a short pause each time, see {@link AtReady#feed}), and returns
   * when the last ones are in the buffer.
   *
   * @throws KeysNotTypedException if BASIC reads no key for {@link #KEY_STALL}
   */
  public static void typeRest(Target target, byte[] keys, int from) throws IOException {
    typeRest(target, MachineMode.MEGA65, keys, from);
  }

  /** {@link #typeRest(Target, byte[], int)} into the keyboard buffer of {@code mode}'s KERNAL. */
  public static void typeRest(Target target, MachineMode mode, byte[] keys, int from) throws IOException {
    long progress = System.nanoTime();
    while (from < keys.length) {
      try {
        Thread.sleep(KEY_POLL);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new java.io.InterruptedIOException("typing interrupted");
      }
      int before = from;
      try (var s = HyppoSession.connect(target)) {
        from = AtReady.feed(mode, keys, from, memory(s));
      }
      if (from > before) {
        progress = System.nanoTime();
      } else if (System.nanoTime() - progress > KEY_STALL.toNanos()) {
        throw new KeysNotTypedException(keys.length - from, keys.length);
      }
    }
  }

  /** The MEGA65 stopped reading keys: some of them were not typed. */
  public static final class KeysNotTypedException extends IOException {
    KeysNotTypedException(int left, int all) {
      super("The MEGA65 read no key for " + KEY_STALL.toSeconds() + " s: " + left + " of " + all
          + " keys not typed");
    }
  }

  /** The mode a BASIC program runs in: $0801 C64, $2001 MEGA65. */
  public static MachineMode modeOf(byte[] prg) {
    return switch (loadAddress(prg)) {
      case BASIC_START -> MachineMode.C64;
      case BASIC65_START -> MachineMode.MEGA65;
      default -> throw new IllegalArgumentException(String.format(
          "The program loads at $%04X: only $0801 (C64) and $2001 (MEGA65) programs can be RUN",
          loadAddress(prg)));
    };
  }

  /** The loader that starts {@code boot}'s program from its disk, as {@link #boot} uses it. */
  public static byte[] loader(Boot boot) {
    return boot.mode() == MachineMode.C64 ? BootLoaders.c64(boot.program) : BootLoaders.mega65(boot.program, boot.image());
  }

  /** {@code s}'s memory for {@link AtReady}. */
  public static AtReady.Memory memory(HyppoSession s) {
    return new AtReady.Memory() {
      @Override
      public byte[] peek(int address, int count) throws IOException {
        return s.peek(address, count);
      }

      @Override
      public void poke(int address, byte[] data) throws IOException {
        s.poke(address, data);
      }
    };
  }

  /**
   * Loads the network printer for {@code mode} (it survives the reset: MEGA65 mode below the
   * program at $2001, C64 mode at $50000), in MEGA65 mode with the screen mirror (bank 0 below
   * the printer, and colour RAM, with the keys to type), and returns the START flag that installs
   * them, or 0.
   */
  private static int netprint(HyppoSession s, Target target, MachineMode mode, Options options) throws IOException {
    if (!options.netprint()) {
      return 0;
    }
    NetPrint.Driver driver = NetPrint.Driver.of(mode);
    Optional<byte[]> printer = NetPrint.program(target, driver);
    if (printer.isEmpty()) {
      if (options.keys() != null) {
        throw new IOException("Can't type the keys: the network printer that types them needs this computer's MAC "
            + "and link-local address on the interface to " + target);
      }
      LOG.log(Level.DEBUG, "no network printer: no MAC or link-local address for {0}", target);
      return 0;
    }
    byte[] code = printer.get();
    s.poke(driver.address, code);
    s.poke(driver.capture, new byte[] {0});            // (RAM keeps it)
    if (driver == NetPrint.Driver.MEGA65) {
      s.poke(Mirror.COLOUR_RAM, Mirror.colourRam(options.mirror()));
      byte[] keys = options.keys() == null ? new byte[0] : options.keys();
      if (keys.length > 0) {
        s.poke(Mirror.KEYS_AT, keys);
      }
      s.poke(Mirror.BANK0, Mirror.bank0(options.mirror() > 0 ? Mirror.DEFAULT_EVERY : 0, keys.length));
    }
    return Starter.FLAG_NETPRINT;
  }

  /** The BASIC line that starts machine code at {@code address} in {@code mode}, as a program file. */
  static byte[] starter(MachineMode mode, int address) {
    try {
      return mode == MachineMode.C64
          ? io.github.paw.m65fs.cbm.BasicTokenizer.tokenize("0 SYS" + address,
              io.github.paw.m65fs.cbm.BasicLister.Dialect.BASIC_2, io.github.paw.m65fs.cbm.Petscii.Charset.UPPER)
          : io.github.paw.m65fs.cbm.BasicTokenizer.tokenize("0 BANK0:SYS" + address,
              io.github.paw.m65fs.cbm.BasicLister.Dialect.BASIC_65, io.github.paw.m65fs.cbm.Petscii.Charset.UPPER);
    } catch (io.github.paw.m65fs.cbm.BasicTokenizer.SyntaxException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * Resets the MEGA65 into {@code mode}, optionally mounting an image. A MEGA65-mode reset
   * without an image also detaches drive 0 (which the soft reset after a file system session
   * does not).
   */
  public static void reset(Target target, MachineMode mode, String mount, Video video) throws IOException {
    if (mount != null) {
      checkImageName(mount);
    }
    try (var s = HyppoSession.connect(target)) {
      requireMega65Rom(s);
      start(s, mode, 0, video, 0, mount);
    }
  }

  /** A program file into memory at its load address; returns its end address. */
  private static int writeProgram(HyppoSession s, byte[] prg) throws IOException {
    int load = loadAddress(prg);
    s.poke(load, Arrays.copyOfRange(prg, 2, prg.length));
    return load + prg.length - 2;
  }

  /** Attaches {@code image} (in the hypervisor's working directory) as drive 0. */
  private static void attach(HyppoSession s, String image) throws IOException {
    if (!s.setName(image).carry() || !s.dosCall(0x40, 0, 0, 0).carry()) {
      throw new IOException("The hypervisor could not attach " + image);
    }
  }

  /**
   * The reset: in MEGA65 mode the disk images are detached first (so a reset without
   * {@code mount} leaves drive 0 empty), then {@code mount} is attached as drive 0 (in the
   * working directory); ends the session.
   */
  private static void start(HyppoSession s, MachineMode mode, int flags, Video video, int programEnd, String mount)
      throws IOException {
    if (mode == MachineMode.MEGA65) {
      s.detach();
    }
    if (mount != null) {
      attach(s, mount);
    }
    Starter.reset(s, mode == MachineMode.C64 ? Starter.C64 : Starter.MEGA65, flags, video.code, programEnd);
  }

  /**
   * Refuses m65fs' reset ({@link Starter}) unless the MEGA65 runs a MEGA65 ROM: its hook is
   * made for BASIC 65 and a page only MEGA65 ROMs leave free, and would overwrite a C65 ROM's
   * code. Unchecked on a core without the run-and-continue trap. A ROM that a program has
   * overwritten is loaded again first (see {@link #restoreRom}).
   */
  static void requireMega65Rom(HyppoSession s) throws IOException {
    RomInfo rom = RomInfo.ofHeader(s.peek(0x20000, RomInfo.HEADER));
    if ((rom.kind() == RomInfo.Kind.MEGA65 || rom.kind() == RomInfo.Kind.UNKNOWN) && s.romWritable()) {
      restoreRom(s);
      return;
    }
    if (rom.kind() != RomInfo.Kind.MEGA65) {
      throw new NotMega65RomException(rom);
    }
  }

  /**
   * A program has made the ROM writable, so it may have used its memory for itself (the
   * header can be intact all the same). A reset into such a ROM runs whatever lies there, and
   * has damaged an SD card that way. Unless the ROM is still the card's {@code MEGA65.ROM},
   * loads that one, as the hypervisor does at the reset button.
   */
  private static void restoreRom(HyppoSession s) throws IOException {
    byte[] rom;
    try {
      rom = cardRom(s);
    } catch (IOException e) {
      throw new IOException("A program has made the ROM writable and may have overwritten it, and the card's "
          + CARD_ROM + " can't be read (" + e.getMessage() + "). Not reset: press the reset button", e);
    }
    RomInfo info = RomInfo.of(rom);
    if (info.kind() != RomInfo.Kind.MEGA65) {
      throw new NotMega65RomException(info);
    }
    if (Arrays.equals(rom, s.rom())) {
      s.protectRom();
      return;
    }
    s.loadRom(rom);
    HyppoSession.notice("a program had overwritten the ROM: the card's " + CARD_ROM + " (" + info.name()
        + ") loaded again");
  }

  /** The ROM the hypervisor loads at power-on, in the card's root directory. */
  private static final String CARD_ROM = "MEGA65.ROM";

  private static byte[] cardRom(HyppoSession s) throws IOException {
    // (not closed: that would end the session)
    var volume = io.github.paw.m65fs.fat32.Fat32Volume.open(
        io.github.paw.m65fs.block.BlockDevice.readOnly(new io.github.paw.m65fs.hyppo.HyppoBlockDevice(s)));
    var file = volume.resolve(java.util.List.of(CARD_ROM));
    if (file.isDirectory() || file.size() != RomInfo.SIZE) {
      throw new IOException("Not a file of 128 KiB");
    }
    var buf = java.nio.ByteBuffer.allocate(RomInfo.SIZE);
    while (buf.hasRemaining()) {
      if (volume.read(file, buf.position(), buf) <= 0) {
        throw new IOException("The file ends early");
      }
    }
    return buf.array();
  }

  static void requireMega65Rom(Target target) throws IOException {
    var header = HyppoSession.romHeader(target);
    if (header.isEmpty()) {
      LOG.log(Level.DEBUG, "ROM not checked: no frame loop on {0}", target);
      return;
    }
    RomInfo rom = RomInfo.ofHeader(header.get());
    if (rom.kind() != RomInfo.Kind.MEGA65) {
      throw new NotMega65RomException(rom);
    }
  }

  /** The MEGA65 runs another ROM than a MEGA65 ROM, which m65fs' reset needs. */
  public static final class NotMega65RomException extends IOException {
    private final RomInfo rom;

    NotMega65RomException(RomInfo rom) {
      super("The MEGA65 runs " + rom.name() + ", and m65fs' reset needs a MEGA65 ROM"
          + " (m65.reset --rom: the card's MEGA65.ROM again)");
      this.rom = rom;
    }

    public RomInfo rom() {
      return rom;
    }
  }

}
