package io.github.paw.m65fs.cbm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class PetsciiTest {

  static String convert(int... bytes) throws IOException {
    byte[] b = new byte[bytes.length];
    for (int i = 0; i < b.length; i++) {
      b[i] = (byte) bytes[i];
    }
    var out = new ByteArrayOutputStream();
    Petscii.copy(new ByteArrayInputStream(b), new PrintStream(out, true, StandardCharsets.UTF_8));
    return out.toString(StandardCharsets.UTF_8);
  }

  static int[] text(String s) {
    return s.chars().toArray();
  }

  private static final String RED = "\u001b[38;2;104;55;43m";
  private static final String WHITE = "\u001b[38;2;255;255;255m";

  @Test
  void colourCodesAsAnsi() {
    // red "HI", reverse "x", white "!", a cursor move (left out)
    byte[] name = {0x1c, 0x48, 0x49, 0x12, 0x58, (byte) 0x92, 0x05, 0x21, 0x1d};
    String ansi = Petscii.toAnsi(name, Petscii.Charset.LOWER);
    assertEquals(RED + "hi\u001b[7mx\u001b[27m" + WHITE + "!\u001b[0m", ansi);
    assertEquals(4, Petscii.displayWidth(ansi));
    assertEquals("plain", Petscii.toAnsi("PLAIN".getBytes(StandardCharsets.US_ASCII), Petscii.Charset.LOWER));  // no reset
    assertTrue(Petscii.hasControlCodes(Petscii.toName(name, Petscii.Charset.LOWER)));
    assertTrue(!Petscii.hasControlCodes("plain"));
  }

  @Test
  void textWithColoursForATerminal() throws IOException {
    // red, reverse "A", CR (reverse ends there, the colour goes on), "B"
    byte[] text = {0x1c, 0x12, 0x41, 0x0d, 0x42};
    var out = new ByteArrayOutputStream();
    Petscii.copyAnsi(new ByteArrayInputStream(text), new PrintStream(out, true, StandardCharsets.UTF_8),
        Petscii.Charset.LOWER);
    assertEquals(RED + "\u001b[7ma\u001b[27m\nb\u001b[0m", out.toString(StandardCharsets.UTF_8));
  }

  @Test
  void caseIsSwappedBackAndLinesEndWithLf() throws IOException {
    // "qUICK tIPS" as stored: PETSCII lower case at $41-$5A, upper case at $C1-$DA
    assertEquals("Quick Tips\n\nThis file\n", convert(0xd1, 'U', 'I', 'C', 'K', ' ', 0xd4, 'I', 'P', 'S', 0x0d, 0x0d,
        0xd4, 'H', 'I', 'S', ' ', 'F', 'I', 'L', 'E', 0x0d));
    assertEquals("Ab\n", convert(0x61, 'B', 0x0d));          // $61-$7A: upper case too
  }

  @Test
  void crLfCountsOnceAndControlCodesAreDropped() throws IOException {
    assertEquals("a\nb\n\n", convert('A', 0x0d, 0x0a, 'B', 0x0a, 0x0d));
    assertEquals("ab\n", convert(0x93, 0x05, 'A', 0x12, 'B', 0x92, 0x8d)); // clear, white, rvs on/off
  }

  @Test
  void symbolsAndGraphics() throws IOException {
    assertEquals("£↑←@[] 0123", convert(0x5c, 0x5e, 0x5f, '@', '[', ']', ' ', '0', '1', '2', '3'));
    assertEquals("─│┼┌┐└┘", convert(0xc0, 0xdd, 0xdb, 0xb0, 0xae, 0xad, 0xbd));
    assertEquals("▌▄", convert(0xe1, 0xe2));                 // $E0-$FE repeat $A0-$BE
  }

  @Test
  void upperCaseGraphicsSet() {
    assertEquals('A', Petscii.toUnicode(0x41, Petscii.Charset.UPPER));
    assertEquals('♠', Petscii.toUnicode(0xc1, Petscii.Charset.UPPER));
    assertEquals('♠', Petscii.toUnicode(0x61, Petscii.Charset.UPPER));
    assertEquals('♥', Petscii.toUnicode(0xd3, Petscii.Charset.UPPER));
    assertEquals('●', Petscii.toUnicode(0x71, Petscii.Charset.UPPER)); // as large as ○ ($77)
    assertEquals('○', Petscii.toUnicode(0x77, Petscii.Charset.UPPER));
    assertEquals('π', Petscii.toUnicode(0xde, Petscii.Charset.UPPER));
    assertEquals('π', Petscii.toUnicode(0xff, Petscii.Charset.UPPER));
    assertEquals('╮', Petscii.toUnicode(0xc9, Petscii.Charset.UPPER));
    assertEquals('◤', Petscii.toUnicode(0xa9, Petscii.Charset.UPPER));
    assertEquals('£', Petscii.toUnicode(0x5c, Petscii.Charset.UPPER));
    assertEquals('▌', Petscii.toUnicode(0xa1, Petscii.Charset.UPPER)); // shared with the other set
  }

  @Test
  void plainAsciiPunctuationStays() throws IOException {
    assertEquals("'core/' - here.", convert(text("'CORE/' - HERE.")));
  }

  @Test
  void namesRoundTripForEveryByte() {
    for (var set : Petscii.Charset.values()) {
      byte[] all = new byte[256];
      for (int b = 0; b < 256; b++) {
        all[b] = (byte) b;
      }
      assertArrayEquals(all, Petscii.fromName(Petscii.toName(all, set), set).orElseThrow(), set.name());
    }
  }

  @Test
  void namesReadLikeOnThePc() {
    byte[] name = {'H', 'E', 'L', 'L', 'O', '/', '2', (byte) 0xc1};
    assertEquals("hello\u22152A", Petscii.toName(name, Petscii.Charset.LOWER));
    assertEquals("HELLO\u22152\u2660", Petscii.toName(name, Petscii.Charset.UPPER));
    assertArrayEquals("GAME".getBytes(), Petscii.fromName("game", Petscii.Charset.LOWER).orElseThrow());
    assertTrue(Petscii.fromName("\u00e9", Petscii.Charset.LOWER).isEmpty());
  }

  @Test
  void anAnsiStreamKeepsItsStateBetweenPieces() {
    var out = new ByteArrayOutputStream();
    var ansi = new Petscii.AnsiStream(new PrintStream(out, true, StandardCharsets.UTF_8), Petscii.Charset.UPPER,
        true, true);
    ansi.write(new byte[] {0x12, 'A'}, 0, 2);   // reverse on
    ansi.write(new byte[] {0x0d, 0x0e, 'A'}, 0, 3);  // RETURN ends it; lower case set
    ansi.finish();
    assertEquals("\u001b[7mA\u001b[27m\na\u001b[0m", out.toString(StandardCharsets.UTF_8));
  }

  @Test
  void anAnsiStreamsNormalColourIsTheTerminals() {
    // LIST's highlighting as m65.cmd gets it: orange for a keyword, then white (the normal colour) again
    var out = new ByteArrayOutputStream();
    var ansi = new Petscii.AnsiStream(new PrintStream(out, true, StandardCharsets.UTF_8), Petscii.Charset.UPPER,
        true, false);
    ansi.normalColour(1);
    ansi.write(new byte[] {'1', ' ', (byte) 0x81, 'R', 'U', 'N', 0x05, ' ', '1'}, 0, 9);
    ansi.finish();
    assertEquals("1 \u001b[38;2;111;79;37mRUN\u001b[39m 1\u001b[0m", out.toString(StandardCharsets.UTF_8));
  }

  @Test
  void anAnsiStreamWithoutColourLeavesOutTheCodes() {
    var out = new ByteArrayOutputStream();
    var ansi = new Petscii.AnsiStream(new PrintStream(out, true, StandardCharsets.UTF_8), Petscii.Charset.UPPER,
        false, false);
    ansi.write(new byte[] {0x1c, 0x12, 'A', 0x0e, 'B'}, 0, 5);
    ansi.finish();
    assertEquals("AB", out.toString(StandardCharsets.UTF_8));
  }
}
