package io.github.paw.m65fs.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.cbm.Petscii;
import java.io.IOException;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class PetsciiShotTest {

  /** $0000-$03FF as on the MEGA65 (the bytes that matter, from snapshots in each mode). */
  private static byte[] low(boolean c64, int d7) {
    byte[] low = new byte[1024];
    low[0x288] = 0x04;                                  // KERNAL's HIBASE (both modes)
    byte[] vectors = c64 ? new byte[] {(byte) 0x8b, (byte) 0xe3, (byte) 0x83, (byte) 0xa4}
        : new byte[] {0x6b, 0x30, 0x1f, 0x31};
    System.arraycopy(vectors, 0, low, 0x300, 4);
    low[0xd7] = (byte) d7;
    return low;
  }

  private static byte[] vic() {
    byte[] vic = new byte[128];
    vic[0x21] = 6;                                      // blue background
    return vic;
  }

  @Test
  void layoutsOfTheModes() {
    var c64 = PetsciiShot.Layout.of(low(true, 0x4f), vic());
    assertTrue(c64.c64());
    assertEquals(0x0400, c64.screen());
    assertEquals(40, c64.columns());
    assertEquals(25, c64.rows());
    assertEquals(6, c64.background());

    var m80 = PetsciiShot.Layout.of(low(false, 0x00), vic());
    assertFalse(m80.c64());
    assertEquals(0x0800, m80.screen());
    assertEquals(80, m80.columns());
    assertEquals(25, m80.rows());

    var m40 = PetsciiShot.Layout.of(low(false, 0x80), vic());
    assertEquals(0x0800, m40.screen());
    assertEquals(40, m40.columns());
    assertEquals(40, m40.lineStep());

    var m50 = PetsciiShot.Layout.of(low(false, 0x40), vic());
    assertEquals(0x40800, m50.screen());
    assertEquals(80, m50.columns());
    assertEquals(50, m50.rows());
  }

  @Test
  void rendersPlainTextWithReverseAsBlocks() throws IOException {
    byte[] screen = new byte[40 * 25];
    Arrays.fill(screen, (byte) 0x20);
    screen[0] = 18;                                     // R
    screen[1] = 5;                                      // E
    screen[2] = (byte) 0xa0;                            // reversed space
    screen[40] = 0x62;                                  // lower half block
    screen[41] = (byte) 0xe2;                           // reversed: upper half block
    String[] lines = PetsciiShot.shoot(memory(low(true, 0), screen, 0x0400, false), false, null).split("\n", -1);
    assertEquals(26, lines.length, "25 rows and the final newline");
    assertEquals("RE█", lines[0]);
    assertEquals("▄▀", lines[1]);
  }

  @Test
  void lowerCaseOnRequest() throws IOException {
    byte[] screen = new byte[80 * 25];
    Arrays.fill(screen, (byte) 0x20);
    screen[0] = 8;                                      // h (lower case set) / H (upper)
    screen[1] = 0x45;                                   // E (lower case set) / a line graphic
    var mem = memory(low(false, 0), screen, 0x0800, false);
    String upper = PetsciiShot.shoot(mem, false, null).lines().findFirst().orElseThrow();
    assertEquals('H', upper.charAt(0), "upper case/graphics by default");
    assertTrue(upper.codePointAt(1) > 0x2000, "a graphic, not a letter: " + upper);
    assertEquals("hE", PetsciiShot.shoot(mem, false, Petscii.Charset.LOWER).lines().findFirst().orElseThrow());
  }

  @Test
  void coloursAsAnsi() throws IOException {
    byte[] screen = new byte[40 * 25];
    Arrays.fill(screen, (byte) 0x20);
    screen[0] = 1;                                      // A
    String text = PetsciiShot.shoot(memory(low(true, 0), screen, 0x0400, false), true, null);
    assertTrue(text.startsWith("\u001b[38;2;"), text.substring(0, 20));
    assertTrue(text.contains("A"));
  }

  @Test
  void refusesWithoutASavedScreen() {
    byte[] screen = new byte[1000];
    assertThrows(IOException.class, () -> PetsciiShot.shoot(memory(low(true, 0), screen, 0x0400, true), false, null));
  }

  @Test
  void screenCodes() {
    assertEquals(0x41, PetsciiShot.screenCodeToPetscii(1));      // A
    assertEquals(0x20, PetsciiShot.screenCodeToPetscii(0x20));
    assertEquals(0xc0, PetsciiShot.screenCodeToPetscii(0x40));   // horizontal line
    assertEquals(0xa2, PetsciiShot.screenCodeToPetscii(0x62));   // lower half block
  }

  private static PetsciiShot.Memory memory(byte[] low, byte[] screen, int at, boolean noMark) {
    return (address, count) -> {
      byte[] b = new byte[count];
      if (address == PetsciiShot.SHOT_MARK && !noMark) {
        System.arraycopy("SHOT".getBytes(), 0, b, 0, 4);
      } else if (address == PetsciiShot.SHOT_VIC) {
        System.arraycopy(vic(), 0, b, 0, Math.min(count, 128));
      } else if (address >= PetsciiShot.SHOT_LOW && address < PetsciiShot.SHOT_LOW + 1024) {
        System.arraycopy(low, address - PetsciiShot.SHOT_LOW, b, 0, count);
      } else if (address >= at && address < at + screen.length) {
        System.arraycopy(screen, address - at, b, 0, Math.min(count, screen.length - (address - at)));
      } else if (address >= PetsciiShot.SHOT_COLOURS && address < PetsciiShot.SHOT_COLOURS + 4096) {
        Arrays.fill(b, (byte) 14);                      // light blue
      } else if (address >= 0xffd3100) {
        for (int i = 0; i < count; i++) {
          b[i] = (byte) (i * 17);
        }
      }
      return b;
    };
  }
}
