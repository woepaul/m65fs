package io.github.paw.m65fs.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.cbm.BasicTokenizer;
import io.github.paw.m65fs.cbm.Petscii;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class BasicCmdTest {
  /** The lines a {@link BasicCmd.Lines} passes on: "out:" or "err:" and the text. */
  private static List<String> lines(String... datagrams) {
    List<String> got = new ArrayList<>();
    var lines = new BasicCmd.Lines(new BasicCmd.Sink() {
      @Override
      public void output(byte[] line) {
        got.add("out:" + new String(line, StandardCharsets.ISO_8859_1));
      }

      @Override
      public void error(byte[] line) {
        got.add("err:" + new String(line, StandardCharsets.ISO_8859_1));
      }

      @Override
      public void control(byte[] codes) {
        got.add("ctl:" + new String(codes, StandardCharsets.ISO_8859_1));
      }
    });
    for (String d : datagrams) {
      byte[] b = d.getBytes(StandardCharsets.ISO_8859_1);
      lines.take(b, 0, b.length);
    }
    lines.finish();
    return got;
  }

  @Test
  void typesTheCommandAsItIs() throws Exception {
    byte[] keys = BasicCmd.keys("  print 2+2 ", Petscii.Charset.UPPER);
    assertEquals("PRINT 2+2\r", new String(keys, StandardCharsets.ISO_8859_1));
    BasicCmd.keys("?\"" + "x".repeat(157) + "\"", Petscii.Charset.UPPER);    // 160: the editor takes it
    assertThrows(BasicTokenizer.SyntaxException.class,
        () -> BasicCmd.keys("?\"" + "x".repeat(158) + "\"", Petscii.Charset.UPPER));
  }

  @Test
  void withoutTheTypedLinesEndReadyAndTheEmptyLineBefore() {
    // as captured on the R6 for PRINT 2,"A": commas as CRSR right
    assertEquals(List.of("out: 2        A"),
        lines("\r", " 2\u001d\u001d\u001d\u001d\u001d\u001d\u001d\u001dA\r", "\r", "READY.\r"));
  }

  @Test
  void errorsApartWithoutTheEmptyLineBefore() {
    assertEquals(List.of("err:?SYNTAX ERROR"), lines("\r", "\r", "?SYNTAX ERROR\r", "READY.\r"));
    assertEquals(List.of("out:X", "err:?SYNTAX ERROR"), lines("\r", "X", "\r?SYNTAX ERROR\r", "READY.\r"));
  }

  @Test
  void otherEmptyLinesStay() {
    // DIR without a disk; PRINT alone
    assertEquals(List.of("out:", "out:74,DRIVE NOT READY,40,00"),
        lines("\r", "\r", "74,DRIVE NOT READY,40,00\r", "\r", "READY.\r"));
    assertEquals(List.of("out:"), lines("\r", "\r", "\r", "READY.\r"));
    // a message without RETURN (BASIC puts it before the next one): READY's ends it
    assertEquals(List.of("out:", "out:LOADING 0:*"), lines("\r", "\rLOADING 0:*", "\rREADY.\r"));
  }

  @Test
  void controlCodesAloneMakeNoLine() {
    // PRINT CHR$(14); as captured: the case switch, then READY's RETURN
    assertEquals(List.of("ctl:\u000e"), lines("\r", "\u000e", "\rREADY.\r"));
  }

  @Test
  void tabCompletesKeywordsOutsideStrings() {
    var c = BasicCmd.completeKeyword("10 SC", 5);
    assertEquals(3, c.start());
    assertEquals(List.of("SCNCLR", "SCRATCH", "SCREEN"), c.candidates());
    assertEquals(List.of("PRINT", "PRINT#"), BasicCmd.completeKeyword("x:pri", 5).candidates());   // any case
    assertEquals(List.of("CHR$"), BasicCmd.completeKeyword("?ch", 3).candidates().stream()
        .filter(k -> k.startsWith("CHR")).toList());
    assertEquals(List.of("CHR$"), BasicCmd.completeKeyword("?chr$", 5).candidates());   // $, # and ( end a keyword
    assertEquals(List.of("TAB("), BasicCmd.completeKeyword("?tab(", 5).candidates());
    assertEquals(1, BasicCmd.completeKeyword("?tab(", 5).start());
    assertNull(BasicCmd.completeKeyword("print \"sc", 9));               // in a string
    assertNull(BasicCmd.completeKeyword("print ", 6));                    // no letters before the cursor
    assertFalse(BasicCmd.completeKeyword("ec", 2).candidates().contains("ECTORY"));
  }

  @Test
  void stringsCompleteFromThePreviousOutput() {
    // DIR's lines as m65.cmd shows them
    var strings = new java.util.ArrayList<String>();
    for (String l : List.of("   0 \"1581            \" 81 1D", "   1 \"CLASSIC\"          PRG  ",
        "   1 \"COUNTER\"          PRG  ", "   2 \"MY GAME\"          PRG  ", "3158 BLOCKS FREE")) {
      strings.addAll(BasicCmd.quotedStrings(l));
    }
    assertEquals(List.of("1581", "CLASSIC", "COUNTER", "MY GAME"), strings);
    var c = BasicCmd.completeString("DLOAD\"C", 7, strings);
    assertEquals(6, c.start());
    assertEquals(List.of("CLASSIC", "COUNTER"), c.candidates());
    assertEquals("\"", c.end());
    assertEquals(List.of("MY GAME"), BasicCmd.completeString("dload\"my", 8, strings).candidates());   // any case
    assertEquals(4, BasicCmd.completeString("RUN\"", 4, strings).candidates().size());           // all
    assertNull(BasicCmd.completeString("DLOAD\"CLASSIC\"", 14, strings));                      // after the string
  }

  @Test
  void caseSetFromTheVicRegister() {
    assertEquals(Petscii.Charset.UPPER, BasicCmd.charset((byte) 0x10));   // as read on the R6
    assertEquals(Petscii.Charset.LOWER, BasicCmd.charset((byte) 0x18));   // after CHR$(14)
  }

  @Test
  void aReadyThatIsntTheLastLineIsOutput() {
    assertEquals(List.of("out:A", "out:READY.", "out:B"), lines("\r", "A\r", "READY.\r", "B\r", "\r", "READY.\r"));
  }

  @Test
  void readyTellsWhenToLook() {
    var lines = new BasicCmd.Lines(new BasicCmd.Sink() {
      @Override
      public void output(byte[] line) {}

      @Override
      public void error(byte[] line) {}

      @Override
      public void control(byte[] codes) {}
    });
    byte[] a = "\rA\r".getBytes(StandardCharsets.ISO_8859_1);
    lines.take(a, 0, a.length);
    assertFalse(lines.ready());
    byte[] r = "READY.\r".getBytes(StandardCharsets.ISO_8859_1);
    lines.take(r, 0, r.length);
    assertTrue(lines.ready());
    assertFalse(lines.errors());
  }
}
