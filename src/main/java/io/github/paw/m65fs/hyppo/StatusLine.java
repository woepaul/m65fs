package io.github.paw.m65fs.hyppo;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/**
 * The top row of the paused program's text screen, where a session that takes longer shows what
 * it is doing: the addresses of its screen codes and colours, from the VIC's registers.
 *
 * <p>Red on black. The VIC has one background colour for the whole screen, but a character with the
 * attributes bold and reverse takes all its pixels, the background's too, from the alternate
 * palette: there (in a bank that is not in use) the background colour becomes black. Without
 * attributes (C64 mode): plain red if the background is black, else reversed in white or black.
 *
 * @param colour the colour RAM's value for the whole row
 * @param reversed whether to show the characters reversed
 * @param bank the palette bank to use as the alternate one, -1: none
 * @param background the screen's background colour
 */
record StatusLine(int screen, int colours, int columns, byte colour, boolean reversed, int bank, int background) {

  /** The palette banks: 7-6 mapped at $D100, 5-4 text, 3-2 sprites, 1-0 alternate. */
  static final int PALETTE_BANKS = 0xffd3070;
  /** 256 bytes each of red, green and blue of the mapped bank. */
  static final int PALETTE = 0xffd3100;
  private static final int RED = 2;
  private static final int BOLD_REVERSE = 0x60;
  /** Bold adds 16 to the colour. */
  static final int TEXT_COLOUR = 0x10 | RED;

  private static final int VIC = 0xffd3000;
  private static final int COLOUR_RAM = 0xff80000;
  private static final int COLOUR_RAM_SIZE = 0x8000;
  private static final int CHIP_RAM_SIZE = 0x60000;
  /** The ROM's character sets: as the VIC maps them ($1000, $9000), and in the ROM. */
  private static final Set<Integer> ROM_FONTS =
      Set.of(0x1000, 0x1800, 0x9000, 0x9800, 0x29000, 0x29800, 0x2d000, 0x2d800, 0x3d000, 0x3d800);

  interface Memory {
    byte[] read(int address, int count) throws IOException;
  }

  /**
   * The row, or null if the screen is not plain text in the ROM's font (bitmap, multicolour,
   * full-colour or 16-bit characters, a font of the program's own, switched off). Reads only
   * registers that a read doesn't change.
   */
  static StatusLine of(Memory m) throws IOException {
    int d011 = m.read(VIC + 0x11, 1)[0];
    int d016 = m.read(VIC + 0x16, 1)[0];
    int d031 = m.read(VIC + 0x31, 1)[0];
    int d054 = m.read(VIC + 0x54, 1)[0];
    if ((d011 & 0x70) != 0x10                   // ECM, bitmap, or the screen off
        || (d016 & 0x10) != 0                   // multicolour
        || (d031 & 0x10) != 0                   // bitplanes
        || (d054 & 0x07) != 0) {                // full colour, 16-bit characters
      return null;
    }
    byte[] r = m.read(VIC + 0x58, 0x6b - 0x58);
    int step = u(r, 0x58) | u(r, 0x59) << 8;
    int columns = Math.min(80, Math.min(step, u(r, 0x5e) | (u(r, 0x63) & 0x30) << 4));
    int screen = u(r, 0x60) | u(r, 0x61) << 8 | u(r, 0x62) << 16 | (u(r, 0x63) & 0x0f) << 24;
    int colours = u(r, 0x64) | u(r, 0x65) << 8;
    int font = u(r, 0x68) | u(r, 0x69) << 8 | u(r, 0x6a) << 16;
    if (columns < 20 || !ROM_FONTS.contains(font) || screen + columns > CHIP_RAM_SIZE
        || colours + columns > COLOUR_RAM_SIZE
        || overlaps(screen, columns, HyppoSession.NAME_BUFFER, 64)) {   // used for DOS calls
      return null;
    }
    int background = m.read(VIC + 0x21, 1)[0] & 0xff;
    boolean attributes = (d031 & 0x20) != 0 && (m.read(VIC + 0x53, 1)[0] & 0x10) == 0;   // bold isn't "alternate"
    boolean ownPalette = (m.read(VIC + 0x30, 1)[0] & 0x04) != 0;     // else colours 0-15 are always bank 3's
    if (attributes && (ownPalette || background > 15) && background != TEXT_COLOUR) {
      int banks = m.read(PALETTE_BANKS, 1)[0];
      int bank = 2;                                                  // not 3, the default palette
      while (bank == (banks >> 4 & 3) || bank == (banks >> 2 & 3)) {
        bank--;
      }
      return new StatusLine(screen, COLOUR_RAM + colours, columns, (byte) (BOLD_REVERSE | RED), false, bank, background);
    }
    return background == 0
        ? new StatusLine(screen, COLOUR_RAM + colours, columns, (byte) RED, false, -1, background)
        : new StatusLine(screen, COLOUR_RAM + colours, columns, (byte) (background == 1 ? 0 : 1), true, -1, background);
  }

  /** $D070 with {@link #bank} mapped and as the alternate palette; text and sprites keep theirs. */
  byte paletteBanks(byte program) {
    return (byte) (bank << 6 | program & 0x3c | bank);
  }

  private static int u(byte[] r, int register) {
    return r[register - 0x58] & 0xff;
  }

  private static boolean overlaps(int a, int n, int b, int m) {
    return a < b + m && b < a + n;
  }

  /** The row's screen codes: {@code text} left, {@code right} at the right end. */
  byte[] render(String text, String right) {
    int room = columns - (right.isEmpty() ? 0 : right.length() + 1);
    if (room < 0) {
      right = "";
      room = columns;
    }
    byte[] line = new byte[columns];
    Arrays.fill(line, (byte) ' ');
    put(line, 0, shorten(text, room));
    put(line, columns - right.length(), right);
    if (reversed) {
      for (int i = 0; i < columns; i++) {
        line[i] |= (byte) 0x80;
      }
    }
    return line;
  }

  /** Too long: the first word (the command) and the end (the file's name) stay. */
  static String shorten(String text, int room) {
    if (text.length() <= room) {
      return text;
    }
    String head = text.substring(0, text.indexOf(' ') + 1) + "..";
    return head.length() >= room ? text.substring(0, room)
        : head + text.substring(text.length() - (room - head.length()));
  }

  private static void put(byte[] line, int at, String s) {
    String upper = s.toUpperCase(Locale.ROOT);
    for (int i = 0; i < upper.length() && at + i < line.length; i++) {
      line[at + i] = (byte) screenCode(upper.charAt(i));
    }
  }

  /** Readable in both character sets: letters come out as capitals in one, small in the other. */
  private static int screenCode(char c) {
    if (c >= ' ' && c <= '?') {
      return c;
    }
    if (c >= '@' && c <= '[' || c == ']') {
      return c - '@';
    }
    return c == '_' ? 0x64 : '.';
  }
}
