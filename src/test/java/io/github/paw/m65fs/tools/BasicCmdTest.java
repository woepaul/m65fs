package io.github.paw.m65fs.tools;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.cbm.BasicLister;
import io.github.paw.m65fs.cbm.BasicTokenizer;
import io.github.paw.m65fs.cbm.Petscii;
import io.github.paw.m65fs.launch.MachineMode;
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

  /** As {@link #lines}, with {@link BasicCmd.Lines#flushPartial} after each datagram ("par:"). */
  private static List<String> partialLines(String... datagrams) {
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

      @Override
      public void partial(byte[] start) {
        got.add("par:" + new String(start, StandardCharsets.ISO_8859_1));
      }
    });
    for (String d : datagrams) {
      byte[] b = d.getBytes(StandardCharsets.ISO_8859_1);
      lines.take(b, 0, b.length);
      lines.flushPartial();
      got.add(lines.partialShown() ? "(waits)" : "-");
    }
    lines.finish();
    return got;
  }

  @Test
  void aQuestionShowsBeforeItsAnswer() {
    // 10 INPUT "NAME";A$:PRINT "HI ";A$ as the printer sends it: the question when BASIC reads
    // the answer, then RETURN (the editor's echo of the answer doesn't go through CHROUT)
    assertEquals(List.of("-", "par:NAME? ", "(waits)", "out:", "out:HI PAUL", "-", "-"),
        partialLines("\r", "NAME? ", "\rHI PAUL\r", "\rREADY.\r"));
    // what follows on the same line comes as the rest of it
    assertEquals(List.of("-", "par:ARE YOU ", "(waits)", "par:SURE? ", "(waits)", "out:N", "-", "-"),
        partialLines("\r", "ARE YOU ", "SURE? ", "N\r", "\rREADY.\r"));
  }

  /** Format lines as in the guide's BASIC 65 reference. */
  private static final List<String> FORMATS = List.of(
      "SET DEF unit", "SET DISK old TO new", "SET FAST MOUSE <ON | OFF>", "SET VERIFY <ON | OFF>",
      "CURSOR <ON | OFF> [{, column, row, style}]", "CURSOR column, row",
      "BOOT filename [,B bank][,P address] [,D drive] [,U unit]", "BOOT SYS", "BOOT",
      "BACKUP U source TO U target", "operand AND operand", "DIM name(limits) [, name(limits) ...]");

  private static List<String> complete(String line) {
    var c = BasicCmd.completeKeyword(line, line.length(), FORMATS);
    return c == null ? null : c.candidates();
  }

  @Test
  void afterACommandOnlyTheWordsItsFormsAllow() {
    assertEquals(List.of("DEF", "DISK"), complete("SET D"));
    assertEquals(List.of("DISK"), complete("set di"));
    assertEquals(List.of("DEF", "DISK", "FAST", "VERIFY"), complete("SET "), "no letters yet: the words alone");
    assertNull(complete("PRINT "), "no letters where anything may follow: nothing, as before");
    assertNull(complete("SET DEF "), "a value");
    assertEquals(List.of("MOUSE"), complete("SET FAST M"));
    assertEquals(List.of("ON", "OFF"), complete("SET FAST MOUSE O"));
    assertEquals(List.of("TO"), complete("SET DISK 8 T"));
    assertEquals(List.of("ON", "OFF", "OPEN", "OR"), complete("CURSOR O"), "CURSOR column, row: a value too");
    assertEquals(List.of("ON", "OFF"), complete("10 PRINT 1:IF X THEN SET VERIFY O"), "a statement starts after : and THEN");
  }

  @Test
  void theHelpsWordsCompleteToo() {
    var words = List.of("SETBIT", "CLRBIT", "LOG2", "TI$", "TAB", "PRINT");
    assertEquals(List.of("SET", "SETBIT"), BasicCmd.completeKeyword("SET", 3, List.of(), words).candidates(),
        "SETBIT: SET and BIT to the tokenizer");
    assertTrue(BasicCmd.completeKeyword("LOG", 3, List.of(), words).candidates().containsAll(List.of("LOG", "LOG2")));
    assertEquals(List.of("LOG2"), BasicCmd.completeKeyword("LOG2", 4, List.of(), words).candidates(), "digits in a word");
    assertEquals(List.of("PRINT", "PRINT#"), BasicCmd.completeKeyword("10PRIN", 6, List.of(), words).candidates(), "a line number before it");
    assertFalse(BasicCmd.completeKeyword("TA", 2, List.of(), words).candidates().contains("TAB"), "TAB is TAB(");
    assertTrue(BasicCmd.completeKeyword("TI", 2, List.of(), words).candidates().contains("TI$"));
  }

  @Test
  void whereAValueGoesOrNoFormFitsAllKeywords() {
    var all = BasicCmd.completeKeyword("T", 1).candidates();
    assertTrue(complete("SET DEF T").containsAll(all), "a value: an expression");
    assertTrue(complete("PRINT T").containsAll(all), "no forms for PRINT here");
    assertEquals("SYS", complete("BOOT S").getFirst(), "BOOT's word first, then the keywords for a file name");
    assertTrue(complete("BOOT S").containsAll(BasicCmd.completeKeyword("S", 1).candidates()));
    assertTrue(complete("SET X Y").isEmpty() || complete("SET X Y").containsAll(BasicCmd.completeKeyword("Y", 1).candidates()));
    assertTrue(complete("DIM A(T").containsAll(all), "past what the forms say plainly: all");
    assertEquals(BasicCmd.completeKeyword("SET D", 5).candidates().size(),
        BasicCmd.completeKeyword("SET D", 5, List.of()).candidates().size(), "without the help: as before");
    assertNull(complete("SET \"D"), "in a string");
  }

  @Test
  void anAnswerIsShownAsTheMega65ShowsIt() {
    var bytes = new java.io.ByteArrayOutputStream();
    var out = new java.io.PrintStream(bytes, true, StandardCharsets.UTF_8);
    var stdout = new Petscii.AnsiStream(out, Petscii.Charset.UPPER, false, true);
    int n = M65fs.echo("pau".getBytes(StandardCharsets.ISO_8859_1), 0, stdout, out);
    assertEquals(3, n);
    n = M65fs.echo(new byte[] {0x7f, 'l', 0x1b, '[', 'A'}, n, stdout, out);   // Backspace; cursor key: no text
    assertEquals(3, n);
    assertEquals("PAU\b \bL", bytes.toString(StandardCharsets.UTF_8), "upper case set: letters as capitals");
    assertEquals(0, M65fs.echo(new byte[] {0x7f}, 0, stdout, out), "nothing to take back");
    assertEquals(0, M65fs.echo(new byte[] {'x', '\r'}, 0, stdout, out), "RETURN: a new answer");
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
  void c64ModesLineFeedsDontCount() {
    // as captured on the R6 in C64 mode (GO64): the line feeds after RETURN, in their datagrams
    assertEquals(List.of("out:HELLO      2 "),
        lines("\n\r", "HELLO\u001d\u001d\u001d\u001d\u001d 2\u001d\r", "\r", "\nREADY.\r"));
    assertEquals(List.of("err:?SYNTAX  ERROR"), lines("\n\r", "\r", "?SYNTAX  ERROR\r", "\nREADY.\r"));
    assertEquals(List.of(), lines("\n\r", "\r", "\nREADY.\r"));                     // LIST without a program
  }

  @Test
  void c64ModeTypesBasic2InEightyCharacters() throws Exception {
    var b2 = BasicCmd.dialect(MachineMode.C64);
    assertEquals(BasicLister.Dialect.BASIC_2, b2);
    assertArrayEquals("PRINT 1\r".getBytes(StandardCharsets.US_ASCII), BasicCmd.keys("print 1", Petscii.Charset.UPPER, b2));
    assertThrows(BasicTokenizer.SyntaxException.class,
        () -> BasicCmd.keys("?" + "1".repeat(80), Petscii.Charset.UPPER, b2));
    BasicCmd.keys("?" + "1".repeat(80), Petscii.Charset.UPPER);                // BASIC 65 takes it
    assertEquals(BasicCmd.C64_CHARSET_REGISTER, BasicCmd.charsetRegister(MachineMode.C64));
    assertEquals(Petscii.Charset.UPPER, BasicCmd.charset(MachineMode.C64, (byte) 0x15));   // C64 default
    assertEquals(Petscii.Charset.LOWER, BasicCmd.charset(MachineMode.C64, (byte) 0x17));   // after CHR$(14)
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

  @Test
  void anErrorMessageInColourIsAnErrorToo() {
    var got = new java.util.ArrayList<String>();
    var lines = new BasicCmd.Lines(new BasicCmd.Sink() {
      @Override
      public void output(byte[] line) {
        got.add("out:" + new String(line, java.nio.charset.StandardCharsets.ISO_8859_1));
      }

      @Override
      public void error(byte[] line) {
        got.add("err");
      }

      @Override
      public void control(byte[] codes) {
        got.add("ctl");
      }
    });
    byte[] b = {0x0d, 0x0d, (byte) 0x81, '?', 'S', 'Y', 'N', 'T', 'A', 'X', ' ', 'E', 'R', 'R', 'O', 'R', 0x05, 0x0d,
        'R', 'E', 'A', 'D', 'Y', '.', 0x0d};
    lines.take(b, 0, b.length);
    lines.finish();
    assertEquals(List.of("err"), got);
    assertTrue(lines.errors());
  }

  @Test
  void remNowaitAtTheEndTypesWithoutWaiting() {
    assertTrue(BasicCmd.noWait("RUN \"FOOBAR\" : REM NOWAIT"));
    assertTrue(BasicCmd.noWait("run\"x\":rem nowait "));
    assertTrue(BasicCmd.noWait("SYS 49152:REMNOWAIT"));
    assertFalse(BasicCmd.noWait("PRINT \":REM NOWAIT\""));                 // in a string
    assertFalse(BasicCmd.noWait("PRINT \"A\":REM NOWAIT LATER"));           // more after it
    assertFalse(BasicCmd.noWait("10 RUN \"X\":REM NOWAIT"));                 // a program line
    assertFalse(BasicCmd.noWait("REM NOWAIT"));                               // nothing to run
    assertFalse(BasicCmd.noWait("RUN \"X\""));
  }
}
