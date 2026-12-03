package io.github.paw.m65fs.launch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

class MirrorTest {

  private static final int STEP = 4;
  private static final int ROWS = 5;

  /** A datagram: header, then rows of characters, then their colours. */
  private static byte[] dgram(int seq, int first, int n, int top, int bot, byte[]... rows) {
    var out = new ByteArrayOutputStream();
    out.writeBytes(Mirror.MAGIC);
    out.write(seq >> 8);
    out.write(seq);
    out.write(STEP);
    out.write(ROWS);
    out.write(first);
    out.write(n);
    out.write(top);
    out.write(bot);
    for (byte[] r : rows) {
      out.writeBytes(r);
    }
    for (byte[] r : rows) {
      out.writeBytes(colour(r));
    }
    return out.toByteArray();
  }

  private static byte[] row(char c) {
    return new byte[] {(byte) c, (byte) c, (byte) c, (byte) c};
  }

  private static byte[] colour(byte[] r) {
    return new byte[] {(byte) (r[0] & 15), 1, 1, 1};
  }

  private static boolean apply(Mirror.Screen s, byte[] d) {
    return s.apply(d, d.length);
  }

  /** The rows as one character each. */
  private static String rows(Mirror.Screen s) {
    var sb = new StringBuilder();
    for (int r = 0; r < s.rows(); r++) {
      sb.append((char) s.chars()[r * s.step()]);
    }
    return sb.toString();
  }

  private static Mirror.Screen screenABCDE(int keep) {
    var s = new Mirror.Screen(keep);
    assertTrue(apply(s, dgram(0, 0, 5, 0, 0, row('A'), row('B'), row('C'), row('D'), row('E'))));
    return s;
  }

  @Test
  void rowsReplaceTheirRowsCharactersAndColours() {
    var s = screenABCDE(0);
    assertEquals("ABCDE", rows(s));
    assertTrue(apply(s, dgram(1, 2, 2, 0, 0, row('x'), row('y'))));
    assertEquals("ABxyE", rows(s));
    assertArrayEquals(colour(row('x')), java.util.Arrays.copyOfRange(s.colours(), 2 * STEP, 3 * STEP));
    assertEquals(2, s.datagrams());
    assertEquals(0, s.lost());
  }

  @Test
  void aScrollUpMovesRowsTowardsTheTopAndKeepsWhatLeftTheScreen() {
    var s = screenABCDE(100);
    assertTrue(apply(s, dgram(1, 0xff, 2, 0, 4)));
    assertEquals("CDEDE", rows(s));  // rows 3-4: sent next as rows
    List<byte[][]> off = s.takeScrolledOff();
    assertEquals(2, off.size());
    assertArrayEquals(row('A'), off.get(0)[0]);
    assertArrayEquals(row('B'), off.get(1)[0]);
    assertArrayEquals(colour(row('B')), off.get(1)[1]);
    assertTrue(s.takeScrolledOff().isEmpty());
    assertEquals(1, s.scrolls());
  }

  @Test
  void aScrollDownOrOneBelowTheTopLeavesNoScrollback() {
    var s = screenABCDE(100);
    assertTrue(apply(s, dgram(1, 0xff, -1 & 0xff, 1, 4)));
    assertEquals("ABBCD", rows(s));
    assertTrue(apply(s, dgram(2, 0xff, 1, 1, 4)));
    assertEquals("ABCDD", rows(s));
    assertTrue(s.takeScrolledOff().isEmpty());
  }

  @Test
  void aScrollIsSettledOnlyOnceTheRowsItLeftHaveCome() {
    var s = screenABCDE(0);
    assertTrue(s.settled());
    assertTrue(apply(s, dgram(1, 0xff, 2, 0, 4)));  // up 2: rows 3-4 follow
    assertFalse(s.settled());
    assertTrue(apply(s, dgram(2, 3, 1, 0, 0, row('F'))));
    assertFalse(s.settled());
    assertTrue(apply(s, dgram(3, 4, 1, 0, 0, row('G'))));
    assertTrue(s.settled());
    assertEquals("CDEFG", rows(s));
    assertTrue(apply(s, dgram(4, 0xff, -1 & 0xff, 1, 4)));  // down 1 from row 1: row 1 follows
    assertFalse(s.settled());
    assertTrue(apply(s, dgram(5, 1, 1, 0, 0, row('x'))));
    assertTrue(s.settled());
  }

  @Test
  void theScrollbackKeepsTheNewestRows() {
    var s = screenABCDE(1);
    assertTrue(apply(s, dgram(1, 0xff, 3, 0, 4)));
    List<byte[][]> off = s.takeScrolledOff();
    assertEquals(1, off.size());
    assertArrayEquals(row('C'), off.get(0)[0]);
  }

  @Test
  void gapsInTheSequenceAreCountedButARestartIsNot() {
    var s = screenABCDE(0);
    assertTrue(apply(s, dgram(4, 0, 1, 0, 0, row('a'))));
    assertEquals(3, s.lost());
    assertTrue(apply(s, dgram(0, 0, 1, 0, 0, row('b'))));  // installed again
    assertEquals(3, s.lost());
  }

  @Test
  void malformedDatagramsChangeNothing() {
    var s = screenABCDE(0);
    byte[] d = dgram(1, 0, 1, 0, 0, row('z'));
    assertFalse(s.apply(d, d.length - 1));                          // short
    assertFalse(apply(s, dgram(1, 4, 2, 0, 0, row('y'), row('z'))));  // past the last row
    assertFalse(apply(s, dgram(1, 0xff, 5, 0, 4)));                 // scrolls more than it has
    assertFalse(apply(s, dgram(1, 0xff, 1, 3, 2)));                 // top below bottom
    d[0] = 'x';
    assertFalse(apply(s, d));                                       // not ours
    assertEquals("ABCDE", rows(s));
    assertEquals(1, s.datagrams());
  }

  @Test
  void theBank0PartCarriesTheTickIntervalAndTheInstallEntry() {
    byte[] off = Mirror.bank0(0);
    byte[] on = Mirror.bank0(Mirror.DEFAULT_EVERY);
    assertEquals(0, off[Mirror.CONTROL - Mirror.BANK0 + Mirror.EVERY]);
    assertEquals(2, on[Mirror.CONTROL - Mirror.BANK0 + Mirror.EVERY]);
    assertEquals(0x4c, on[0x19] & 0xff);                    // $1619: JMP install (netprint.a calls it)
    assertTrue(Mirror.BANK0 + on.length <= 0x1a00);          // below netprint.a
    assertThrows(IllegalArgumentException.class, () -> Mirror.bank0(256));
    byte[] typing = Mirror.bank0(0, 0x1234);
    assertEquals(0x34, typing[Mirror.CONTROL - Mirror.BANK0 + Mirror.KEYS]);
    assertEquals(0x12, typing[Mirror.CONTROL - Mirror.BANK0 + Mirror.KEYS + 1]);
    assertEquals(0, on[Mirror.CONTROL - Mirror.BANK0 + Mirror.KEYS]);
    assertThrows(IllegalArgumentException.class, () -> Mirror.bank0(0, Mirror.MAX_KEYS + 1));
    byte[] cram = Mirror.colourRam();
    assertEquals(0x4c, cram[0] & 0xff);                     // $4000: JMP tick
    assertEquals(0, cram[3]);                               // M_RATE: none
    assertTrue(cram.length <= Mirror.KEYS_AT - Mirror.COLOUR_RAM);  // below the keys to type
    assertEquals(40, Mirror.colourRam(40)[3]);
    assertThrows(IllegalArgumentException.class, () -> Mirror.colourRam(61));
  }

  @Test
  void ticksASecondRoundToAnIntervalAsTheMirrorDoes() {
    assertEquals(2, Mirror.every(25, 50));
    assertEquals(2, Mirror.every(25, 60));                  // 30 a second with NTSC
    assertEquals(1, Mirror.every(50, 50));
    assertEquals(1, Mirror.every(60, 50));
    assertEquals(5, Mirror.every(10, 50));
    assertEquals(3, Mirror.every(17, 50));                  // 16.7
    assertEquals(50, Mirror.every(1, 50));
    assertEquals(60, Mirror.every(1, 60));
  }

  @Test
  void rowsNotReceivedAreBlankUntilEveryRowCame() {
    var s = new Mirror.Screen(0);
    assertFalse(s.complete());
    assertTrue(apply(s, dgram(0, 0, 2, 0, 0, row('A'), row('B'))));
    assertFalse(s.complete());
    assertEquals("AB   ", rows(s));                          // blank, not screen code 0 ('@')
    assertTrue(apply(s, dgram(1, 0xff, 1, 0, 4)));          // up by one: B is known at row 0
    assertTrue(apply(s, dgram(2, 1, 4, 0, 0, row('C'), row('D'), row('E'), row('F'))));
    assertTrue(s.complete());
    assertEquals("BCDEF", rows(s));
  }

  @Test
  void rowDatagramsCarryTheRate() {
    var s = new Mirror.Screen(0);
    assertEquals(0, s.ticks());
    assertTrue(apply(s, dgram(0, 0, 1, 5, 50, row('A'))));  // top: every 5th interrupt, bot: 50 a second
    assertEquals(5, s.every());
    assertEquals(50, s.fps());
    assertEquals(10.0, s.ticks());
    assertTrue(apply(s, dgram(1, 0xff, 1, 0, 4)));          // a scroll's top and bottom are rows
    assertEquals(5, s.every());
    assertTrue(apply(s, dgram(2, 4, 1, 0, 0, row('B'))));   // an older mirror: no rate
    assertEquals(0, s.ticks());
  }
}
