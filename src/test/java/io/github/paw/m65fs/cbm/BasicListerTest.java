package io.github.paw.m65fs.cbm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.paw.m65fs.cbm.BasicLister.Dialect;
import io.github.paw.m65fs.cbm.Petscii.Charset;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Programs tokenized by VICE's petcat (tools/make-basic-fixtures.sh), listed as LIST shows them. */
class BasicListerTest {

  static byte[] prg(String name) throws IOException {
    try (var in = BasicListerTest.class.getResourceAsStream(name)) {
      return in.readAllBytes();
    }
  }

  @Test
  void relocatedAsLoadDoes() throws Exception {
    byte[] c128 = prg("basic7.prg");  // at $1C01
    byte[] moved = BasicLister.relocate(c128, 0x2001);
    assertEquals(0x01, moved[0]);
    assertEquals(0x20, moved[1]);
    assertEquals(0x2001 + (((c128[2] & 0xff) | (c128[3] & 0xff) << 8) - 0x1c01),
        (moved[2] & 0xff) | (moved[3] & 0xff) << 8);  // the first link moved with it
    assertEquals(BasicLister.list(c128, Dialect.BASIC_7, Charset.UPPER),
        BasicLister.list(moved, Dialect.BASIC_7, Charset.UPPER));  // the same lines
    assertArrayEquals(c128, BasicLister.relocate(moved, 0x1c01));  // and back
    assertThrows(BasicLister.NotBasicException.class,
        () -> BasicLister.relocate(new byte[] {0x01, 0x1c, 0x10, 0x1c, 0x0a, 0x00, 0x41}, 0x2001));  // no line end
  }

  @Test
  void basic2() throws Exception {
    assertEquals(List.of(
        "10 PRINT \"{clr}{wht}HELLO{rvon} WORLD{rvof}\":REM A REMARK",
        "20 FOR I=1 TO 10 STEP 2:POKE 53280,I:NEXT",
        "30 IF A$=\"X\" THEN GOTO 10",
        "40 PRINT CHR$(147);TAB(5);\"▌\"",
        "50 DATA 1,2,\"THREE\"",
        "60 END"), BasicLister.list(prg("basic2.prg"), Dialect.BASIC_2, Charset.UPPER));
  }

  @Test
  void basic4OnThePet() throws Exception {
    assertEquals(List.of(
        "10 DOPEN#1,\"DATA\",D0",
        "20 CATALOG D0",
        "30 PRINT \"{clr}PET\""), BasicLister.list(prg("basic4.prg"), Dialect.BASIC_4, Charset.UPPER));
  }

  @Test
  void basic35OnTheC16AndPlus4() throws Exception {
    assertEquals(List.of(
        "10 GRAPHIC 1,1:COLOR 1,RLUM(1)",                 // $CE is RLUM, not a prefix as in BASIC 7
        "20 PRINT \"{flon}{dblu}TED{flof}{pink}\"",       // the TED's own control codes
        "30 DO:LOOP WHILE JOY(1)=0"), BasicLister.list(prg("basic35.prg"), Dialect.BASIC_35, Charset.UPPER));
  }

  @Test
  void basic7() throws Exception {
    assertEquals(List.of(
        "10 GRAPHIC 1:SCNCLR",
        "20 DO:LOOP UNTIL JOY(1)",
        "30 PRINT PEN(0):SPRITE 1,1",
        "40 DLOAD \"GAME\""), BasicLister.list(prg("basic7.prg"), Dialect.BASIC_7, Charset.UPPER));
  }

  @Test
  void basic65WithItsPrefixedAndRenamedTokens() throws Exception {
    assertEquals(List.of(
        "10 FAST:PRINT LOG10(100)",
        "20 MOUNT \"GAME.D81\":DIR",
        "30 RGRAPHIC 1:RCOLOR 0:MERGE \"X\"",
        "40 PRINT π;MOD(7,3)",
        "50 REM SHIFTED TEXT"), BasicLister.list(prg("basic65.prg"), Dialect.BASIC_65, Charset.UPPER));
  }

  @Test
  void lowerCaseSetAsAfterShiftMega() throws Exception {
    assertEquals("10 print \"{clr}{wht}hello{rvon} world{rvof}\":rem a remark",
        BasicLister.list(prg("basic2.prg"), Dialect.BASIC_2, Charset.LOWER).getFirst());
  }

  @Test
  void dialectByLoadAddress() {
    assertEquals(Dialect.BASIC_2, Dialect.forLoadAddress(0x0801).orElseThrow());
    assertEquals(Dialect.BASIC_4, Dialect.forLoadAddress(0x0401).orElseThrow());
    assertEquals(Dialect.BASIC_35, Dialect.forLoadAddress(0x1001).orElseThrow());
    assertEquals(Dialect.BASIC_7, Dialect.forLoadAddress(0x1c01).orElseThrow());
    assertEquals(Dialect.BASIC_65, Dialect.forLoadAddress(0x2001).orElseThrow());
    assertEquals(true, Dialect.forLoadAddress(0xc000).isEmpty());
  }

  @Test
  void notBasic() {
    assertThrows(BasicLister.NotBasicException.class, () -> BasicLister.list(new byte[] {1, 8, 5}, Dialect.BASIC_2,
        Charset.UPPER));
    byte[] machineCode = {0x00, (byte) 0xc0, (byte) 0xa9, 0x00, (byte) 0x8d, 0x20, (byte) 0xd0, 0x60};
    assertThrows(BasicLister.NotBasicException.class, () -> BasicLister.list(machineCode, Dialect.BASIC_2,
        Charset.UPPER));
  }
}
