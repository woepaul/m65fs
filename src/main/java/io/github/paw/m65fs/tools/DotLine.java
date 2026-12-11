package io.github.paw.m65fs.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The words of an m65.cmd dot command ({@code .cp ~/x.prg "m65:/My Games/"}), split as bash
 * splits a simple command: quotes, backslashes, {@code ~} at the start of a word. Pipes,
 * redirections, {@code ;}, {@code &}, variables and globs are a shell's: refused, not guessed.
 * Also Tab on such a line: the tool's own completion (the one bash uses), with local files
 * completed here instead of by bash.
 */
final class DotLine {

  private DotLine() {}

  /** A line a dot command can't take. */
  static final class Unsupported extends Exception {
    Unsupported(String message) {
      super(message);
    }
  }

  /**
   * The words of {@code text} (the line without its dot).
   *
   * @throws Unsupported for an open quote, or what needs a shell ({@code | ; & < > $ `} and globs
   *     outside quotes)
   */
  static List<String> words(String text, Path home) throws Unsupported {
    var words = new ArrayList<String>();
    var w = new StringBuilder();
    boolean inWord = false;
    boolean tilde = false;     // the word starts with an unquoted ~
    char quote = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (quote == '\'') {
        if (c == '\'') {
          quote = 0;
        } else {
          w.append(c);
        }
        continue;
      }
      if (quote == '"') {
        if (c == '"') {
          quote = 0;
        } else if (c == '\\' && i + 1 < text.length() && "$`\"\\".indexOf(text.charAt(i + 1)) >= 0) {
          w.append(text.charAt(++i));
        } else if (c == '$' || c == '`') {
          throw new Unsupported("'" + c + "' in quotes needs a shell (put it in single quotes)");
        } else {
          w.append(c);
        }
        continue;
      }
      if (c == ' ' || c == '\t') {
        if (inWord) {
          words.add(expand(w.toString(), tilde, home));
          w.setLength(0);
          inWord = false;
        }
        continue;
      }
      if ("|;&<>$`*?[".indexOf(c) >= 0) {
        throw new Unsupported("'" + c + "' needs a shell (a dot command is one command: quote it, or use "
            + "m65." + (words.isEmpty() ? "TOOL" : words.getFirst()) + " in a shell)");
      }
      if (!inWord) {
        inWord = true;
        tilde = c == '~';
      }
      if (c == '\\') {
        if (i + 1 < text.length()) {
          w.append(text.charAt(++i));
        }
      } else if (c == '\'' || c == '"') {
        quote = c;
      } else {
        w.append(c);
      }
    }
    if (quote != 0) {
      throw new Unsupported("a quote (" + quote + ") isn't closed");
    }
    if (inWord) {
      words.add(expand(w.toString(), tilde, home));
    }
    return words;
  }

  /** {@code ~} and {@code ~/...} as bash expands them (only unquoted, at a word's start). */
  private static String expand(String word, boolean tilde, Path home) {
    if (tilde && (word.equals("~") || word.startsWith("~/"))) {
      return home + word.substring(1);
    }
    return word;
  }

  /**
   * Tab in a dot command's arguments: {@code answer} is the tool's completion for the line (as
   * {@code m65 __complete} gives bash), {@code typed} the line up to the cursor. Words replace the
   * text after the last word break (bash's rule, which the answer follows), or after an open
   * quote; files and dirs are completed here from {@code home} and the working directory.
   */
  static LineEditor.Completion complete(Completion.Answer answer, String typed, Path home) {
    var w = Completion.Words.split(typed);
    String raw = w.raw();
    return switch (answer.kind()) {
      case "words" -> {
        if (w.openQuote() != 0) {
          int start = typed.length() - raw.length() + raw.lastIndexOf(w.openQuote()) + 1;
          yield new LineEditor.Completion(start, answer.words(), endOf(answer.words(), String.valueOf(w.openQuote())));
        }
        int start = typed.length() - raw.length() + lastBreak(raw) + 1;
        yield new LineEditor.Completion(start, answer.words(), endOf(answer.words(), " "));
      }
      case "files", "dirs" -> w.quoted() ? null : local(typed, raw, answer.kind().equals("dirs"), home);
      default -> null;
    };
  }

  /** After a single candidate: {@code end}, unless it's a folder (more may follow). */
  private static String endOf(List<String> candidates, String end) {
    return candidates.size() == 1 && candidates.getFirst().endsWith("/") ? "" : end;
  }

  private static int lastBreak(String raw) {
    int k = -1;
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (c == '\\') {
        i++;
      } else if (Completion.WORDBREAKS.indexOf(c) >= 0) {
        k = i;
      }
    }
    return k;
  }

  /** Local files (or folders only) for the unquoted word {@code raw} at the end of {@code typed}. */
  private static LineEditor.Completion local(String typed, String raw, boolean dirsOnly, Path home) {
    int cut = lastBreak(raw) + 1;            // (--rom=FILE: the file after "=")
    String word = raw.substring(cut);
    String rawDir = word.substring(0, word.lastIndexOf('/') + 1);
    String dir = unescape(rawDir);
    String name = unescape(word.substring(rawDir.length()));
    Path base = dir.isEmpty() ? Path.of("") : Path.of(dir.startsWith("~/") ? home + dir.substring(1) : dir);
    var candidates = new ArrayList<String>();
    try (Stream<Path> s = Files.list(base.toString().isEmpty() ? Path.of(".") : base)) {
      s.forEach(p -> {
        String n = p.getFileName().toString();
        boolean isDir = Files.isDirectory(p);
        if (n.startsWith(name) && (!n.startsWith(".") || name.startsWith(".")) && (isDir || !dirsOnly)) {
          candidates.add(Completion.escape(n) + (isDir ? "/" : ""));
        }
      });
    } catch (IOException | RuntimeException e) {
      return null;
    }
    candidates.sort(String.CASE_INSENSITIVE_ORDER);
    int start = typed.length() - word.length() + rawDir.length();
    return new LineEditor.Completion(start, candidates, endOf(candidates, " "));
  }

  private static String unescape(String s) {
    var sb = new StringBuilder();
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '\\' && i + 1 < s.length()) {
        c = s.charAt(++i);
      }
      sb.append(c);
    }
    return sb.toString();
  }
}
