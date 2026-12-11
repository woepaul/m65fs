package io.github.paw.m65fs.cbm;

import io.github.paw.m65fs.cbm.BasicLister.Dialect;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The data of Commodore BASIC that {@link BasicLister} and {@link BasicTokenizer} share, so that
 * the two are each other's reverse by construction: the keyword tokens of each dialect, the
 * names of control codes in strings, and how text characters map to PETSCII. Each table is read
 * in both directions (byte to name for listing, name to byte for tokenizing).
 */
final class BasicTables {

  private BasicTables() {}

  // ------------------------------------------------------------------ keywords

  /** $80-$CB: the same in every dialect. */
  private static final String[] COMMON = {
      "END", "FOR", "NEXT", "DATA", "INPUT#", "INPUT", "DIM", "READ", "LET", "GOTO", "RUN", "IF", "RESTORE",
      "GOSUB", "RETURN", "REM", "STOP", "ON", "WAIT", "LOAD", "SAVE", "VERIFY", "DEF", "POKE", "PRINT#", "PRINT",
      "CONT", "LIST", "CLR", "CMD", "SYS", "OPEN", "CLOSE", "GET", "NEW", "TAB(", "TO", "FN", "SPC(", "THEN", "NOT",
      "STEP", "+", "-", "*", "/", "^", "AND", "OR", ">", "=", "<", "SGN", "INT", "ABS", "USR", "FRE", "POS", "SQR",
      "RND", "LOG", "EXP", "COS", "SIN", "TAN", "ATN", "PEEK", "LEN", "STR$", "VAL", "ASC", "CHR$", "LEFT$",
      "RIGHT$", "MID$", "GO"};

  /** $CC-$DA in PET BASIC 4: the disk commands. */
  private static final String[] EXTENDED_4 = {
      "CONCAT", "DOPEN", "DCLOSE", "RECORD", "HEADER", "COLLECT", "BACKUP", "COPY", "APPEND", "DSAVE", "DLOAD",
      "CATALOG", "RENAME", "SCRATCH", "DIRECTORY"};

  /** $CC-$FD in BASIC 7 ($CE and $FE are prefixes for two more tables). */
  private static final String[] EXTENDED_7 = {
      "RGR", "RCLR", null, "JOY", "RDOT", "DEC", "HEX$", "ERR$", "INSTR", "ELSE", "RESUME", "TRAP", "TRON", "TROFF",
      "SOUND", "VOL", "AUTO", "PUDEF", "GRAPHIC", "PAINT", "CHAR", "BOX", "CIRCLE", "GSHAPE", "SSHAPE", "DRAW",
      "LOCATE", "COLOR", "SCNCLR", "SCALE", "HELP", "DO", "LOOP", "EXIT", "DIRECTORY", "DSAVE", "DLOAD", "HEADER",
      "SCRATCH", "COLLECT", "COPY", "RENAME", "BACKUP", "DELETE", "RENUMBER", "KEY", "MONITOR", "USING", "UNTIL",
      "WHILE"};

  /** $CC-$FD in BASIC 3.5 (C16, Plus/4): BASIC 7's, but $CE is RLUM, not a prefix. */
  private static final String[] EXTENDED_35 = renamed(EXTENDED_7, 0xce, "RLUM");

  /** BASIC 65 renames some of the BASIC 7 tokens ($CC-$FD; as ROM 920423's b65.src keyword_list). */
  private static final String[] EXTENDED_65 = renamed(EXTENDED_7,
      0xcc, "RGRAPHIC", 0xcd, "RCOLOR", 0xd0, "RPEN", 0xdd, "IMPORT", 0xe3, "PASTE", 0xe4, "CUT", 0xe5, "LINE",
      0xe6, "MERGE", 0xe9, "XOR", 0xee, "DIR");

  /** $CE xx in BASIC 7. */
  private static final String[] PREFIX_CE_7 = {
      null, null, "POT", "BUMP", "PEN", "RSPPOS", "RSPRITE", "RSPCOLOR", "XOR", "RWINDOW", "POINTER"};

  /** $CE xx in BASIC 65 (ROM 920423's esc_function_list). */
  private static final String[] PREFIX_CE_65 = {
      null, null, "POT", "BUMP", "LPEN", "RSPPOS", "RSPRITE", "RSPCOLOR", "LOG10", "RWINDOW", "POINTER", "MOD",
      "PIXEL", "RPALETTE", "RSPEED", "RPLAY", "WPEEK", "DECBIN", "STRBIN$", "HASBIT", "RPT$", "RDISK", "LOG2",
      "RSPRSYS"};

  /** $FE xx in BASIC 7. */
  private static final String[] PREFIX_FE_7 = {
      null, null, "BANK", "FILTER", "PLAY", "TEMPO", "MOVSPR", "SPRITE", "SPRCOLOR", "RREG", "ENVELOPE", "SLEEP",
      "CATALOG", "DOPEN", "APPEND", "DCLOSE", "BSAVE", "BLOAD", "RECORD", "CONCAT", "DVERIFY", "DCLEAR", "SPRSAV",
      "COLLISION", "BEGIN", "BEND", "WINDOW", "BOOT", "WIDTH", "SPRDEF", "QUIT", "STASH", null, "FETCH", null, "SWAP",
      "OFF", "FAST", "SLOW"};

  /**
   * $FE xx in BASIC 65 (ROM 920423's esc_command_list: $38 is TURBO there, GENLOCK before; $55
   * XXXRUNFILE is the directory listing's up-arrow shortcut, not for programs).
   */
  private static final String[] PREFIX_FE_65 = {
      null, null, "BANK", "FILTER", "PLAY", "TEMPO", "MOVSPR", "SPRITE", "SPRCOLOR", "RREG", "ENVELOPE", "SLEEP",
      "CATALOG", "DOPEN", "APPEND", "DCLOSE", "BSAVE", "BLOAD", "RECORD", "CONCAT", "DVERIFY", "DCLEAR", "SPRSAV",
      "COLLISION", "BEGIN", "BEND", "WINDOW", "BOOT", "FREAD#", "WPOKE", "FWRITE#", "DMA", null, "EDMA", null, "MEM",
      "OFF", "FAST", "SPEED", "TYPE", "BVERIFY", "ECTORY", "ERASE", "FIND", "CHANGE", "SET", "SCREEN", "POLYGON",
      "ELLIPSE", "VIEWPORT", "GCOPY", "PEN", "PALETTE", "DMODE", "DPAT", "FORMAT", "TURBO", "FOREGROUND", null,
      "BACKGROUND", "BORDER", "HIGHLIGHT", "MOUSE", "RMOUSE", "DISK", "CURSOR", "RCURSOR", "LOADIFF", "SAVEIFF",
      "EDIT", "FONT", "FGOTO", "FGOSUB", "MOUNT", "FREEZER", "CHDIR", "DOT", "INFO", "BIT", "UNLOCK", "LOCK", "MKDIR",
      "<<", ">>", "VSYNC", "XXXRUNFILE"};

  private static String[] renamed(String[] base, Object... tokenAndName) {
    String[] copy = base.clone();
    for (int i = 0; i < tokenAndName.length; i += 2) {
      copy[(int) tokenAndName[i] - 0xcc] = (String) tokenAndName[i + 1];
    }
    return copy;
  }

  // ------------------------------------------------------------------ control codes (petcat's names)

  /** $00-$1F; null: no name ({$xx}). */
  private static final String[] CONTROL_00 = {
      null, null, null, "stop", null, "wht", null, null, "dish", "ensh", null, null, null, null, "swlc", null,
      null, "down", "rvon", "home", "del", null, null, null, null, null, null, "esc", "red", "rght", "grn", "blu"};

  /** $80-$9F. */
  private static final String[] CONTROL_80 = {
      null, "orng", null, null, null, "f1", "f3", "f5", "f7", "f2", "f4", "f6", "f8", "sret", "swuc", null,
      "blk", "up", "rvof", "clr", "inst", "brn", "lred", "gry1", "gry2", "lgrn", "lblu", "gry3", "pur", "left", "yel",
      "cyn"};

  /** The TED machines (C16, Plus/4) name some control codes differently (flashing, their colours). */
  private static final Map<Integer, String> CONTROL_TED = Map.of(
      0x1f, "dblu", 0x82, "flon", 0x84, "flof", 0x8c, "help", 0x97, "pink", 0x98, "blgn", 0x99, "lblu",
      0x9a, "blu", 0x9b, "lgrn");

  // ------------------------------------------------------------------ keywords, both directions

  static String keyword(int b, Dialect dialect) {
    if (b < 0xcc) {
      return COMMON[b - 0x80];
    }
    String[] extended = switch (dialect) {
      case BASIC_2 -> null;
      case BASIC_4 -> EXTENDED_4;
      case BASIC_35 -> EXTENDED_35;
      case BASIC_7 -> EXTENDED_7;
      case BASIC_65 -> EXTENDED_65;
    };
    return extended != null && b - 0xcc < extended.length ? extended[b - 0xcc] : null;
  }

  static String prefixed(int prefix, int b, Dialect dialect) {
    String[] table = switch (dialect) {
      case BASIC_2, BASIC_4, BASIC_35 -> null;
      case BASIC_7 -> prefix == 0xce ? PREFIX_CE_7 : PREFIX_FE_7;
      case BASIC_65 -> prefix == 0xce ? PREFIX_CE_65 : PREFIX_FE_65;
    };
    return table != null && b < table.length ? table[b] : null;
  }

  /** A keyword and its token (one byte, or a prefix $CE/$FE and a byte). */
  record Keyword(String name, byte[] token) {}

  /**
   * The keywords of {@code dialect}: the main table ($80-$FE), then the $CE and $FE tables
   * (BASIC 7 and 65).
   */
  static List<Keyword> keywords(Dialect dialect) {
    var result = new ArrayList<Keyword>();
    boolean prefixes = dialect == Dialect.BASIC_7 || dialect == Dialect.BASIC_65;
    for (int b = 0x80; b < 0xff; b++) {
      String k = keyword(b, dialect);
      if (k != null && !(prefixes && (b == 0xce || b == 0xfe))) {
        result.add(new Keyword(k, new byte[] {(byte) b}));
      }
    }
    for (int prefix : new int[] {0xce, 0xfe}) {
      for (int b = 0; b < 0x100; b++) {
        String k = prefixed(prefix, b, dialect);
        if (k != null) {
          result.add(new Keyword(k, new byte[] {(byte) prefix, (byte) b}));
        }
      }
    }
    return result;
  }

  // ------------------------------------------------------------------ control codes, both directions

  /** The name of control code {@code b} ({@code clr} for $93 ...), or null if it has none. */
  static String controlName(int b, Dialect dialect) {
    if (dialect == Dialect.BASIC_35 && CONTROL_TED.containsKey(b)) {
      return CONTROL_TED.get(b);
    }
    return b < 0x20 ? CONTROL_00[b] : b >= 0x80 && b < 0xa0 ? CONTROL_80[b - 0x80] : null;
  }

  /** The control codes by name: the reverse of {@link #controlName}. */
  static Map<String, Integer> controlCodes(Dialect dialect) {
    var result = new HashMap<String, Integer>();
    for (int b = 0; b < 0x100; b++) {
      String name = controlName(b, dialect);
      if (name != null) {
        result.put(name, b);
      }
    }
    return result;
  }

  // ------------------------------------------------------------------ text characters, both directions

  /**
   * The character a lister shows for PETSCII {@code b} in a string, REM or as text outside them,
   * or -1 if it is written as {@code {$xx}} (line feeds and carriage returns, no glyph).
   */
  static int glyph(int b, Petscii.Charset charset) {
    return b == 0x0d || b == 0x0a || b == 0x8d ? -1 : Petscii.toUnicode(b, charset);
  }

  /**
   * The reverse of {@link #glyph} for the printable bytes. Where two bytes show the same glyph,
   * the one the editor stores for a typed character wins: $20-$5F and $A0-$FF before the
   * duplicates at $60-$7F.
   */
  static Map<Integer, Integer> bytesByGlyph(Petscii.Charset charset) {
    var map = new HashMap<Integer, Integer>();
    int[][] ranges = {{0x20, 0x5f}, {0xa0, 0xff}, {0x60, 0x7f}};
    for (int[] r : ranges) {
      for (int b = r[0]; b <= r[1]; b++) {
        if (controlName(b, Dialect.BASIC_2) == null) {
          int cp = glyph(b, charset);
          if (cp >= 0) {
            map.putIfAbsent(cp, b);
          }
        }
      }
    }
    return map;
  }
}
