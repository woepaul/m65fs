package io.github.paw.m65fs.tools;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.cbm.Petscii;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class BasicCmdTest {
  private static final String HEAD = BasicCmd.typedHead(Petscii.Charset.UPPER);

  @Test
  void typesTheCommandInCmd4() throws Exception {
    byte[] keys = BasicCmd.keys("  print 2+2 ", Petscii.Charset.UPPER);
    String typed = new String(keys, StandardCharsets.ISO_8859_1);
    assertEquals("CL\u00cf4:O\u00d04,4:C\u00cd4:PRINT 2+2:P\u00d24,CH\u00d2(0);:CL\u00cf4\r", typed);  // shifted: abbreviations
    assertEquals(32, BasicCmd.WRAPPING);
    assertEquals(128, BasicCmd.MAX_COMMAND);
  }

  @Test
  void refusesWhatTheEditorDoesntTake() throws Exception {
    BasicCmd.keys("?\"" + "x".repeat(BasicCmd.MAX_COMMAND - 3) + "\"", Petscii.Charset.UPPER);
    var e = assertThrows(IllegalArgumentException.class,
        () -> BasicCmd.keys("?\"" + "x".repeat(BasicCmd.MAX_COMMAND - 2) + "\"", Petscii.Charset.UPPER));
    assertTrue(e.getMessage().startsWith((BasicCmd.MAX_COMMAND + 1) + " characters, at most " + BasicCmd.MAX_COMMAND),
        e.getMessage());
  }

  @Test
  void outputWithoutCmdsReturnAndTheMarker() {
    var o = new BasicCmd.Output();
    assertArrayEquals(new byte[] {}, o.take(new byte[] {0x0d}, 0, 1));          // CMD's RETURN
    assertArrayEquals(new byte[] {'A', 0x0d}, o.take(new byte[] {9, 'A', 0x0d}, 1, 2));
    assertArrayEquals(new byte[] {0x0d}, o.take(new byte[] {0x0d}, 0, 1));      // later ones stay
    assertFalse(o.ended());
    assertArrayEquals(new byte[] {'B'}, o.take(new byte[] {'B', 0}, 0, 2));     // the end marker
    assertTrue(o.ended());
  }

  @Test
  void screenBetweenTheTypedLineAndReady() {
    List<String> rows = List.of(
        "OLD STUFF",
        "READY.",
        HEAD + "PRINT 1/0:P",
        "",
        "?DIVISION BY ZERO ERROR",
        "READY.",
        "");
    var s = BasicCmd.screen(rows, 80, 44, Petscii.Charset.UPPER);
    assertEquals(List.of(), s.output());
    assertEquals(List.of("?DIVISION BY ZERO ERROR"), s.errors());
  }

  @Test
  void screenSkipsTheTypedLinesSecondRowAndKeepsOtherOutput() {
    String typed = HEAD + "DIR \"" + "X".repeat(60) + "\"" + "-".repeat(17);   // 15 + 66 + 17
    List<String> rows = List.of(                              // 98 characters: 3 rows
        typed.substring(0, 40),
        typed.substring(40, 80),
        typed.substring(80),
        "74,DRIVE NOT READY,40,00",
        "READY.");
    var s = BasicCmd.screen(rows, 40, typed.length(), Petscii.Charset.UPPER);
    assertEquals(List.of("74,DRIVE NOT READY,40,00"), s.output());
    assertEquals(List.of(), s.errors());
  }

  @Test
  void screenAllAboveReadyWhenTheTypedLineScrolledAway() {
    var s = BasicCmd.screen(List.of("LINE 1", "LINE 2", "?FILE NOT OPEN  ERROR IN 20", "READY."), 80, 50,
        Petscii.Charset.UPPER);
    assertEquals(List.of("LINE 1", "LINE 2"), s.output());
    assertEquals(List.of("?FILE NOT OPEN  ERROR IN 20"), s.errors());
  }
}
