package io.github.paw.m65fs.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;

class BasicHelpTest {
  /** In the format tools/build-help.py writes. */
  static BasicHelp help() throws Exception {
    String text = String.join("\n",
        "# from the MEGA65 User's Guide",
        "@DEF FN", ":Format", " DEF FN name(x) = [expression]",
        "@PRINT", ":Format", " PRINT arguments", ":Usage",
        " Prints a series of values formatted to the current output stream, typically the screen.",
        "-Comma (,) moves the cursor to the next tab position.",
        ":Example", ">    10 PRINT I, I * I",
        "@PRINT#", ":Format", " PRINT# channel, arguments",
        "@TAB", ":Format", " TAB(column)",
        "@DISK", ":Format", " @ command", "");
    var b = new ByteArrayOutputStream();
    try (var z = new GZIPOutputStream(b)) {
      z.write(text.getBytes(StandardCharsets.UTF_8));
    }
    return BasicHelp.parse(b.toByteArray());
  }

  @Test
  void showsAnEntryWrappedWithItsRelatives() throws Exception {
    assertEquals(List.of(
        "PRINT",
        "  Format:",
        "    PRINT arguments",
        "  Usage:",
        "    Prints a series of values formatted to the",
        "    current output stream, typically the screen.",
        "    • Comma (,) moves the cursor to the next tab",
        "      position.",
        "  Example:",
        "      10 PRINT I, I * I",
        "  See also: PRINT#"), help().show("print", 50, false));
  }

  @Test
  void findsKeywordsAsTyped() throws Exception {
    var h = help();
    assertEquals("TAB", h.name("TAB("));
    assertEquals("DEF FN", h.name("def"));             // DEF is DEF FN's first token
    assertEquals("PRINT#", h.name("PRINT#"));
    assertNull(h.name("GOTO"));
    assertEquals("@ command", h.show("DISK", 80, false).get(2).strip());   // a paragraph may start with @
    assertNull(h.show("GOTO", 80, false));
    assertTrue(h.show("TAB", 80, true).getFirst().contains("\u001b[1m"));
  }

  @Test
  void theGuidesScreenCharactersBecomeUnicodeAndReverseVideo() {
    // HELP's example: "C = EXP(A)" highlighted, in the code font's reverse characters
    String line = "20 B = A + A : \u0163\u015d\u0165\u0178\u0170\u0148\u0161\u0149 : PRINT A";
    assertEquals("20 B = A + A : C=EXP(A) : PRINT A", BasicHelp.screenGlyphs(line, false));
    assertEquals("20 B = A + A : \u001b[7mC=EXP(A)\u001b[27m : PRINT A", BasicHelp.screenGlyphs(line, true));
    assertEquals("\u2500\u2660\u258c", BasicHelp.screenGlyphs("\u0100\u0101\u0121", true));   // ─ ♠ ▌
    assertEquals("\u001b[7m\u2660\u001b[27m", BasicHelp.screenGlyphs("\u01a1", true));       // ♠ reversed
    assertEquals("Ä ß π", BasicHelp.screenGlyphs("Ä ß π", true));
  }

  @Test
  void installedInTheUsersDataDirectory() {
    Path home = Path.of("/home/u");
    assertEquals(home.resolve(".local/share/m65fs/" + BasicHelp.FILE), BasicHelp.dataFile(Map.of(), false, false, home));
    assertEquals(Path.of("/x/m65fs/" + BasicHelp.FILE),
        BasicHelp.dataFile(Map.of("XDG_DATA_HOME", "/x"), false, false, home));
    assertEquals(home.resolve("Library/Application Support/m65fs/" + BasicHelp.FILE),
        BasicHelp.dataFile(Map.of(), false, true, home));
    assertEquals(Path.of("/l/m65fs/" + BasicHelp.FILE),
        BasicHelp.dataFile(Map.of("LOCALAPPDATA", "/l"), true, false, home));
  }
}
