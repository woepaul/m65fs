package io.github.paw.m65fs.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
