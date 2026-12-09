package io.github.paw.m65fs.tools;

import io.github.paw.m65fs.cbm.BasicLister;
import io.github.paw.m65fs.cbm.BasicTokenizer;
import io.github.paw.m65fs.cbm.Petscii;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * {@code m65.cmd}'s parts that don't need the machine: the keys that type a BASIC 65 command, and
 * the lines of what BASIC printed (the network printer's screen capture, {@code NetPrint.CAPTURE})
 * as m65.cmd prints them: without the RETURN that ends the typed line, BASIC's final READY and the
 * empty lines BASIC puts before READY and before an error message; error messages apart.
 */
final class BasicCmd {
  private static final Pattern ERROR = Pattern.compile("^\\?.*ERROR.*");
  private static final byte[] READY = {'R', 'E', 'A', 'D', 'Y', '.'};
  private static final int CRSR_RIGHT = 0x1d;

  private BasicCmd() {}

  /**
   * The keys that type {@code command} (PETSCII, ended by RETURN).
   *
   * @throws BasicTokenizer.SyntaxException if it isn't one line the editor takes (160 characters)
   */
  static byte[] keys(String command, Petscii.Charset charset) throws BasicTokenizer.SyntaxException {
    return BasicTokenizer.keys(List.of(command.strip()), BasicLister.Dialect.BASIC_65, charset);
  }

  /** Where the lines go. */
  interface Sink {
    /** A line of output (PETSCII, without RETURN). */
    void output(byte[] line);

    /** A line with BASIC's error message. */
    void error(byte[] line);
  }

  /** Turns the captured bytes into lines for a {@link Sink}. */
  static final class Lines {
    private final Sink sink;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private boolean first = true;
    private int blanks;                 // empty lines not passed on yet
    private boolean readyHeld;          // a READY. line not passed on yet
    private boolean errors;

    Lines(Sink sink) {
      this.sink = sink;
    }

    /** Takes {@code length} captured bytes from {@code b} at {@code from}. */
    void take(byte[] b, int from, int length) {
      for (int i = from; i < from + length; i++) {
        int c = b[i] & 0xff;
        if (first) {
          first = false;
          if (c == 0x0d) {             // the typed line's end
            continue;
          }
        }
        if (c == 0x0d) {
          end(line.toByteArray());
          line.reset();
        } else {
          line.write(c == CRSR_RIGHT ? ' ' : c);   // (the screen's spacing for commas, TAB, SPC)
        }
      }
    }

    /** Whether the last complete line was READY. (BASIC is probably done). */
    boolean ready() {
      return readyHeld && line.size() == 0;
    }

    /** Whether an error message came. */
    boolean errors() {
      return errors;
    }

    /** Passes on what is left: without the final READY and the empty line before it. */
    void finish() {
      if (line.size() > 0) {
        end(line.toByteArray());
        line.reset();
      }
      if (readyHeld) {
        readyHeld = false;
        blanks = Math.max(0, blanks - 1);
      }
      flushBlanks();
    }

    private void end(byte[] l) {
      if (readyHeld) {                 // not the last line after all
        readyHeld = false;
        flushBlanks();
        sink.output(READY);
      }
      if (l.length == 0) {
        blanks++;
      } else if (Arrays.equals(l, READY)) {
        readyHeld = true;
      } else if (ERROR.matcher(new String(l, StandardCharsets.ISO_8859_1).toUpperCase(Locale.ROOT)).matches()) {
        blanks = Math.max(0, blanks - 1);   // BASIC's RETURN before the message
        flushBlanks();
        errors = true;
        sink.error(l);
      } else {
        flushBlanks();
        sink.output(l);
      }
    }

    private void flushBlanks() {
      for (; blanks > 0; blanks--) {
        sink.output(new byte[0]);
      }
    }
  }
}
