package io.github.paw.m65fs.cbm;

import static io.github.paw.m65fs.cbm.BasicListerTest.prg;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.cbm.BasicLister.Dialect;
import io.github.paw.m65fs.cbm.Petscii.Charset;
import io.github.paw.m65fs.launch.CbmTools;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BasicTokenizerTest {

  @TempDir Path tmp;

  /** Listing a program and tokenizing the listing gives the program back, byte for byte (petcat's fixtures). */
  @ParameterizedTest
  @CsvSource({"basic2.prg, BASIC_2, UPPER", "basic2.prg, BASIC_2, LOWER", "basic4.prg, BASIC_4, UPPER",
      "basic35.prg, BASIC_35, UPPER", "basic7.prg, BASIC_7, UPPER", "basic65.prg, BASIC_65, UPPER"})
  void listingAndTokenizingAreEachOthersReverse(String name, Dialect dialect, Charset charset) throws Exception {
    byte[] original = prg(name);
    var listing = BasicLister.list(original, dialect, charset);
    int load = (original[0] & 0xff) | (original[1] & 0xff) << 8;
    assertArrayEquals(original, BasicTokenizer.tokenize(listing, dialect, charset, load), String.join("\n", listing));
  }

  @Test
  void asPetcatTokenizes() throws Exception {
    String program = """
        10 print "{clr}hello{rvon}!{rvof}";:rem a remark with print in it
        20 for i=1 to 10 step 2:poke 53280,i:next
        30 data 1,two,"three":print "after data"
        40 if a$="x" then goto 10
        """;
    assertArrayEquals(CbmTools.basic(tmp, "2", program), BasicTokenizer.tokenize(program, Dialect.BASIC_2, Charset.UPPER));
  }

  @Test
  void theEditorsRules() throws Exception {
    // keywords anywhere, even without spaces and inside names; not after REM, nor in DATA up to ":"
    assertEquals(
        "10 PRINT\"TOTAL\":REM PRINT IT\n20 DATA PRINT,1:PRINT TO",
        String.join("\n", BasicLister.list(BasicTokenizer.tokenize(
            "10 print\"TOTAL\":rem PRINT IT\n20 data PRINT,1:print to", Dialect.BASIC_2, Charset.UPPER),
            Dialect.BASIC_2, Charset.UPPER)));
    byte[] totalVariable = BasicTokenizer.tokenize("10 TOTAL=1", Dialect.BASIC_2, Charset.UPPER);
    assertArrayEquals(new byte[] {(byte) 0xa4, 'T', 'A', 'L', (byte) 0xb2, '1'}, body(totalVariable),
        "TO in TOTAL is a keyword, as on the machine");
    assertArrayEquals(new byte[] {(byte) 0xee, (byte) 0xfe, 0x29},
        body(BasicTokenizer.tokenize("10 DIRECTORY", Dialect.BASIC_65, Charset.UPPER)),
        "BASIC 65 stores DIRECTORY as DIR + ECTORY");
    assertArrayEquals(new byte[] {(byte) 0x99, (byte) 0xff},
        body(BasicTokenizer.tokenize("10 PRINTπ", Dialect.BASIC_2, Charset.UPPER)), "π outside strings: $FF");
    assertArrayEquals(new byte[] {(byte) 0xfe, 0x39, (byte) 0xfe, 0x39},   // FOREGROUND, not FOR + EGROUND
        body(BasicTokenizer.tokenize("10 FOREGROUNDFOREGROUND", Dialect.BASIC_65, Charset.UPPER)));
  }

  @Test
  void keysAreTheCharactersWithoutTokensEachLineEndedByReturn() throws Exception {
    assertArrayEquals("PRINT\"HI\":DIR\rLIST\r".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
        BasicTokenizer.keys(java.util.List.of("print\"hi\":dir", "", "  list  "), Dialect.BASIC_65, Charset.UPPER));
    // the lower case set: letters outside strings lower case ($41-$5A), in strings as written
    assertArrayEquals(new byte[] {'P', 'R', 'I', 'N', 'T', '"', (byte) 0xc8, 'I', '"', 0x0d},
        BasicTokenizer.keys(java.util.List.of("PRINT\"Hi\""), Dialect.BASIC_65, Charset.LOWER));
    assertArrayEquals(new byte[] {'?', '"', (byte) 0x93, '"', 0x0d},
        BasicTokenizer.keys(java.util.List.of("?\"{clr}\""), Dialect.BASIC_65, Charset.UPPER));
    assertThrows(BasicTokenizer.SyntaxException.class, () -> BasicTokenizer.keys(
        java.util.List.of("?\"" + "x".repeat(BasicTokenizer.MAX_TYPED_LINE) + "\""), Dialect.BASIC_65, Charset.UPPER));
  }

  @Test
  void layout() throws Exception {
    byte[] prg = BasicTokenizer.tokenize("10 END\n\n  20   END\n", Dialect.BASIC_65, Charset.UPPER);
    // $2001: link $2007, line 10, END, 0; $2007: link $200d, line 20, END, 0; $200d: 0 0
    assertArrayEquals(new byte[] {0x01, 0x20, 0x07, 0x20, 10, 0, (byte) 0x80, 0, 0x0d, 0x20, 20, 0, (byte) 0x80, 0, 0, 0},
        prg);
  }

  @Test
  void errorsNameTheLine() {
    var e = assertThrows(BasicTokenizer.SyntaxException.class,
        () -> BasicTokenizer.tokenize("10 END\nPRINT", Dialect.BASIC_2, Charset.UPPER));
    assertTrue(e.getMessage().startsWith("line 2: a line starts with its number"), e.getMessage());
    assertThrows(BasicTokenizer.SyntaxException.class,
        () -> BasicTokenizer.tokenize("20 END\n10 END", Dialect.BASIC_2, Charset.UPPER));
    assertThrows(BasicTokenizer.SyntaxException.class,
        () -> BasicTokenizer.tokenize("64000 END", Dialect.BASIC_2, Charset.UPPER));
    e = assertThrows(BasicTokenizer.SyntaxException.class,
        () -> BasicTokenizer.tokenize("10 PRINT\"{nonsense}\"", Dialect.BASIC_2, Charset.UPPER));
    assertTrue(e.getMessage().contains("{nonsense}"), e.getMessage());
    assertThrows(BasicTokenizer.SyntaxException.class,
        () -> BasicTokenizer.tokenize("10 PRINT\"€\"", Dialect.BASIC_2, Charset.UPPER));
  }

  /** The first line's text (after link and line number, without its end byte). */
  private static byte[] body(byte[] prg) {
    int end = 6;
    while (prg[end] != 0) {
      end++;
    }
    return Arrays.copyOfRange(prg, 6, end);
  }
}
