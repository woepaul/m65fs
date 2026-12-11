package io.github.paw.m65fs.launch;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/** The small programs that load and start a program from the mounted disk. */
final class BootLoaders {

  /** BASIC token of RUN (BASIC 2 and BASIC 65). */
  private static final int TOKEN_RUN = 0x8a;
  private static final int MAX_NAME = 16;

  private BootLoaders() {}

  /**
   * C64 mode: the bundled {@code c64boot.prg} (source: src/main/asm/c64boot.a), which does
   * {@code LOAD"name",8,1} and {@code RUN}. Its last 17 bytes are the name length and the name.
   */
  static byte[] c64(byte[] name) {
    checkName(name);
    byte[] prg = blob();
    int field = prg.length - 1 - MAX_NAME;
    prg[field] = (byte) name.length;
    Arrays.fill(prg, field + 1, prg.length, (byte) 0xa0);
    System.arraycopy(name, 0, prg, field + 1, name.length);
    return prg;
  }

  /**
   * MEGA65 mode: the BASIC 65 program {@code 0 SYS addr:RUN"name"} at $2001, followed by the
   * machine code it calls and the image name.
   *
   * <p>The code attaches the image as drive 0 through the hypervisor (setname, attach), as the
   * freezer does; the hypervisor looks the name up in its working directory, the image's. Not
   * BASIC's MOUNT: after a MOUNT from a subdirectory the next reset ends in ?FILE NOT FOUND.
   */
  static byte[] mega65(byte[] name, String image) {
    checkName(name);
    noQuote(name, "program name");
    int start = Mega65Launcher.BASIC65_START;
    // the line's length doesn't depend on the address's value: SYS takes 4 decimal digits here
    int lineLen = 2 + 2 + 1 + 4 + 1 + 1 + name.length + 2 + 1;
    int code = start + lineLen + 2;      // after the end marker
    int namePage = (code + CODE.length + 0xff) & ~0xff;  // setname reads from a page start
    if (namePage > 0x7e00) {
      throw new IllegalStateException("Loader too long");
    }

    var line = new ByteArrayOutputStream();
    line.write(TOKEN_SYS);
    line.writeBytes(Integer.toString(code).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    line.write(':');
    line.write(TOKEN_RUN);
    quoted(line, name);
    line.write(0);                      // end of line

    var out = new ByteArrayOutputStream();
    le16(out, start);                   // load address
    le16(out, start + 4 + line.size()); // link to the next line (the end marker)
    le16(out, 0);                       // line number 0
    out.writeBytes(line.toByteArray());
    le16(out, 0);                       // end of program
    if (start + out.size() - 2 != code) {
      throw new IllegalStateException("Loader layout");
    }
    byte[] c = CODE.clone();
    c[CODE_NAME_PAGE] = (byte) (namePage >> 8);
    out.writeBytes(c);
    while (start + out.size() - 2 < namePage) {
      out.write(0);
    }
    byte[] img = new byte[image.length() + 1];
    putImageName(img, image);
    out.writeBytes(img);
    return out.toByteArray();
  }

  /** The hypervisor's setname, called by the loader: PETSCII, letters with their case swapped, NUL-terminated. */
  static void putImageName(byte[] p, String name) {
    Mega65Launcher.checkImageName(name);
    for (int i = 0; i < name.length(); i++) {
      int c = name.charAt(i);
      int upper = c & 0xdf;
      p[i] = (byte) (upper >= 'A' && upper <= 'Z' ? c ^ 0x20 : c);
    }
    p[name.length()] = 0;
  }

  /** BASIC token of SYS (BASIC 2 and BASIC 65). */
  private static final int TOKEN_SYS = 0x9e;

  /**
   * The code SYS calls (BASIC 65's bank 128: RAM here, I/O at $D000):
   * <pre>
   *   LDY #>name  ; setname: the name at the start of that page
   *   LDA #$2E
   *   STA $D640
   *   CLV         ; the hypervisor returns to the instruction after STA
   *   BCC done
   *   LDA #$40    ; attach as drive 0
   *   STA $D640
   *   CLV
   * done:
   *   LDZ #$00    ; Z = 0 for the ROM
   *   RTS
   * </pre>
   */
  private static final byte[] CODE = {
      (byte) 0xa0, 0x00,
      (byte) 0xa9, 0x2e, (byte) 0x8d, 0x40, (byte) 0xd6, (byte) 0xb8,
      (byte) 0x90, 0x06,
      (byte) 0xa9, 0x40, (byte) 0x8d, 0x40, (byte) 0xd6, (byte) 0xb8,
      (byte) 0xa3, 0x00,
      0x60};
  private static final int CODE_NAME_PAGE = 1;

  private static void quoted(ByteArrayOutputStream out, byte[] s) {
    out.write('"');
    out.writeBytes(s);
    out.write('"');
  }

  private static void noQuote(byte[] s, String what) {
    for (byte b : s) {
      if (b == '"') {
        throw new IllegalArgumentException("A " + what + " with a quote cannot be used in MEGA65 mode");
      }
    }
  }

  private static void checkName(byte[] name) {
    if (name.length == 0 || name.length > MAX_NAME) {
      throw new IllegalArgumentException("Program name must have 1.." + MAX_NAME + " characters");
    }
    for (byte b : name) {
      if (b == 0) {
        throw new IllegalArgumentException("Program name contains a NUL byte");
      }
    }
  }

  private static void le16(ByteArrayOutputStream out, int v) {
    out.write(v & 0xff);
    out.write(v >> 8 & 0xff);
  }

  private static byte[] blob() {
    try (var in = BootLoaders.class.getResourceAsStream("/io/github/paw/m65fs/blobs/c64boot.prg")) {
      if (in == null) {
        throw new IllegalStateException("Missing resource c64boot.prg");
      }
      return in.readAllBytes();
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }
}
