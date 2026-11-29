package io.github.paw.m65fs.cbm;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Lists tokenized BASIC programs as {@code LIST} shows them: line number, a space, the line as
 * stored (no spaces added), keywords spelled out. Dialects: C64 BASIC 2, PET BASIC 4, C16/Plus/4
 * BASIC 3.5, C128 BASIC 7 and MEGA65 BASIC 65. Text in strings and REMs goes through {@link Petscii} in the chosen character set;
 * control codes there are written as {@code {clr}}, {@code {rvon}}, {@code {wht}} ... (the names
 * VICE's {@code petcat} uses, so a listing can be tokenized again), others as {@code {$xx}}.
 */
public final class BasicLister {

  /** A BASIC dialect and the load address its programs normally have. */
  public enum Dialect {
    BASIC_2(0x0801), BASIC_4(0x0401), BASIC_35(0x1001), BASIC_7(0x1c01), BASIC_65(0x2001);

    private final int loadAddress;

    Dialect(int loadAddress) {
      this.loadAddress = loadAddress;
    }

    public int loadAddress() {
      return loadAddress;
    }

    /** The dialect of a program loaded at {@code address}, if it is one of the usual ones. */
    public static Optional<Dialect> forLoadAddress(int address) {
      return Arrays.stream(values()).filter(d -> d.loadAddress == address).findFirst();
    }
  }

  /** Not a BASIC program (or a damaged one). */
  public static final class NotBasicException extends Exception {
    NotBasicException(String message) {
      super(message);
    }
  }

  private BasicLister() {}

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

  /** BASIC 65 renames some of the BASIC 7 tokens ($CC-$FD). */
  private static final String[] EXTENDED_65 = renamed(EXTENDED_7,
      0xcc, "RGRAPHIC", 0xcd, "RCOLOR", 0xd0, "RPEN", 0xe3, "PASTE", 0xe4, "CUT", 0xe5, "LINE", 0xe6, "MERGE",
      0xe9, "XOR", 0xee, "DIR");

  /** $CE xx in BASIC 7. */
  private static final String[] PREFIX_CE_7 = {
      null, null, "POT", "BUMP", "PEN", "RSPPOS", "RSPRITE", "RSPCOLOR", "XOR", "RWINDOW", "POINTER"};

  /** $CE xx in BASIC 65. */
  private static final String[] PREFIX_CE_65 = {
      null, null, "POT", "BUMP", "LPEN", "RSPPOS", "RSPRITE", "RSPCOLOR", "LOG10", "RWINDOW", "POINTER", "MOD",
      "PIXEL", "RPALETTE", "RSPEED", "RPLAY", "WPEEK"};

  /** $FE xx in BASIC 7. */
  private static final String[] PREFIX_FE_7 = {
      null, null, "BANK", "FILTER", "PLAY", "TEMPO", "MOVSPR", "SPRITE", "SPRCOLOR", "RREG", "ENVELOPE", "SLEEP",
      "CATALOG", "DOPEN", "APPEND", "DCLOSE", "BSAVE", "BLOAD", "RECORD", "CONCAT", "DVERIFY", "DCLEAR", "SPRSAV",
      "COLLISION", "BEGIN", "BEND", "WINDOW", "BOOT", "WIDTH", "SPRDEF", "QUIT", "STASH", null, "FETCH", null, "SWAP",
      "OFF", "FAST", "SLOW"};

  /** $FE xx in BASIC 65. */
  private static final String[] PREFIX_FE_65 = {
      null, null, "BANK", "FILTER", "PLAY", "TEMPO", "MOVSPR", "SPRITE", "SPRCOLOR", "RREG", "ENVELOPE", "SLEEP",
      "CATALOG", "DOPEN", "APPEND", "DCLOSE", "BSAVE", "BLOAD", "RECORD", "CONCAT", "DVERIFY", "DCLEAR", "SPRSAV",
      "COLLISION", "BEGIN", "BEND", "WINDOW", "BOOT", "FREAD#", "WPOKE", "FWRITE#", "DMA", null, "EDMA", null, "MEM",
      "OFF", "FAST", "SPEED", "TYPE", "BVERIFY", "ECTORY", "ERASE", "FIND", "CHANGE", "SET", "SCREEN", "POLYGON",
      "ELLIPSE", "VIEWPORT", "GCOPY", "PEN", "PALETTE", "DMODE", "DPAT", "FORMAT", "GENLOCK", "FOREGROUND", null,
      "BACKGROUND", "BORDER", "HIGHLIGHT", "MOUSE", "RMOUSE", "DISK", "CURSOR", "RCURSOR", "LOADIFF", "SAVEIFF",
      "EDIT", "FONT", "FGOTO", "FGOSUB", "MOUNT", "FREEZER", "CHDIR", "DOT", "INFO", "BIT", "UNLOCK", "LOCK", "MKDIR",
      "<<", ">>", "VSYNC"};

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

  // ------------------------------------------------------------------ listing

  private static final int TOKEN_REM = 0x8f;
  private static final int PI = 0xff;

  /**
   * The lines of {@code prg} (a program file: load address, then the program).
   *
   * @param charset upper case/graphics (as after power-on: keywords in capitals) or lower/upper
   *     case (keywords in lower case, as on the machine after Shift+MEGA)
   * @throws NotBasicException if the bytes are not a BASIC program
   */
  public static List<String> list(byte[] prg, Dialect dialect, Petscii.Charset charset) throws NotBasicException {
    if (prg.length < 2) {
      throw new NotBasicException("too short for a program file");
    }
    int load = (prg[0] & 0xff) | (prg[1] & 0xff) << 8;
    var lines = new ArrayList<String>();
    int at = 2;
    while (true) {
      if (at + 2 > prg.length) {
        throw new NotBasicException("the program ends without its end marker (offset " + at + ")");
      }
      int link = word(prg, at);
      if (link == 0) {
        return lines;
      }
      if (link <= load + at - 2 || at + 4 > prg.length) {
        throw new NotBasicException("no BASIC line at offset " + at + " (link $" + Integer.toHexString(link) + ")");
      }
      int number = word(prg, at + 2);
      int end = at + 4;
      while (end < prg.length && prg[end] != 0) {
        end++;
      }
      if (end >= prg.length) {
        throw new NotBasicException("line " + number + " has no end");
      }
      lines.add(number + " " + line(prg, at + 4, end, dialect, charset));
      at = end + 1;
    }
  }

  private static String line(byte[] prg, int from, int to, Dialect dialect, Petscii.Charset charset) {
    var sb = new StringBuilder();
    boolean quoted = false;
    boolean remark = false;
    for (int i = from; i < to; i++) {
      int b = prg[i] & 0xff;
      if (b == '"') {
        quoted = !quoted;
        sb.append('"');
      } else if (quoted || remark) {
        text(sb, b, charset, dialect);
      } else if (b == PI) {
        sb.append('π');
      } else if (b >= 0x80) {
        String keyword;
        boolean prefixes = dialect == Dialect.BASIC_7 || dialect == Dialect.BASIC_65;
        if ((b == 0xce || b == 0xfe) && prefixes && i + 1 < to) {
          int next = prg[++i] & 0xff;
          keyword = prefixed(b, next, dialect);
          if (keyword == null) {
            sb.append(String.format("{$%02x}{$%02x}", b, next));
            continue;
          }
        } else {
          keyword = keyword(b, dialect);
        }
        if (keyword == null) {
          text(sb, b, charset, dialect); // not a token in this dialect
        } else {
          sb.append(charset == Petscii.Charset.LOWER ? keyword.toLowerCase(Locale.ROOT) : keyword);
          remark = b == TOKEN_REM;
        }
      } else {
        text(sb, b, charset, dialect);
      }
    }
    return sb.toString();
  }

  private static String keyword(int b, Dialect dialect) {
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

  private static String prefixed(int prefix, int b, Dialect dialect) {
    String[] table = switch (dialect) {
      case BASIC_2, BASIC_4, BASIC_35 -> null;
      case BASIC_7 -> prefix == 0xce ? PREFIX_CE_7 : PREFIX_FE_7;
      case BASIC_65 -> prefix == 0xce ? PREFIX_CE_65 : PREFIX_FE_65;
    };
    return table != null && b < table.length ? table[b] : null;
  }

  /** A character in a string or REM: its glyph, or the name of a control code. */
  private static void text(StringBuilder sb, int b, Petscii.Charset charset, Dialect dialect) {
    String name = b < 0x20 ? CONTROL_00[b] : b >= 0x80 && b < 0xa0 ? CONTROL_80[b - 0x80] : null;
    if (dialect == Dialect.BASIC_35 && CONTROL_TED.containsKey(b)) {
      name = CONTROL_TED.get(b);
    }
    if (name != null) {
      sb.append('{').append(name).append('}');
      return;
    }
    int cp = b == 0x0d || b == 0x0a || b == 0x8d ? -1 : Petscii.toUnicode(b, charset);
    if (cp < 0) {
      sb.append(String.format("{$%02x}", b));
    } else {
      sb.appendCodePoint(cp);
    }
  }

  private static int word(byte[] b, int at) {
    return (b[at] & 0xff) | (b[at + 1] & 0xff) << 8;
  }
}
