package io.github.paw.m65fs.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code m65.cmd}'s command history, kept in a file as bash keeps its own: one line per command,
 * UTF-8, each one appended as it is entered (so that sessions side by side all keep theirs, and a
 * killed one too). The last {@link #MAX} are read; a file grown to twice that is cut back to them.
 * Without a file (none wanted, or it can't be written) the history lasts for the session only.
 */
final class History {

  /** Commands kept. */
  static final int MAX = 3000;

  private final Path file;
  private final List<String> lines = new ArrayList<>();

  private History(Path file) {
    this.file = file;
  }

  /** A history for this session only. */
  static History none() {
    return new History(null);
  }

  /** The history in {@code file} (no file yet: empty). */
  static History of(Path file) {
    var h = new History(file);
    try {
      if (Files.isRegularFile(file)) {
        List<String> all = Files.readAllLines(file, StandardCharsets.UTF_8);
        h.lines.addAll(all.subList(Math.max(0, all.size() - MAX), all.size()));
        if (all.size() >= 2 * MAX) {
          Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
          Files.write(tmp, h.lines, StandardCharsets.UTF_8);
          Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
      }
    } catch (IOException | RuntimeException e) {
      // unreadable: what was read, and new lines are still appended
    }
    return h;
  }

  /**
   * Where m65.cmd keeps it: {@code M65_CMD_HISTORY} if set (empty: nowhere), else the user's
   * state directory ({@code ~/.local/state/m65fs/cmd_history}; macOS {@code ~/Library/Application
   * Support/m65fs}, Windows {@code %LOCALAPPDATA%\m65fs}); null: nowhere.
   */
  static Path file(Map<String, String> env, boolean windows, boolean mac, Path home) {
    String own = env.get("M65_CMD_HISTORY");
    if (own != null) {
      return own.isBlank() ? null : Path.of(own);
    }
    Path dir;
    String xdg = env.get("XDG_STATE_HOME");
    String local = env.get("LOCALAPPDATA");
    if (windows) {
      dir = local != null && !local.isBlank() ? Path.of(local) : home.resolve("AppData/Local");
    } else if (xdg != null && !xdg.isBlank()) {
      dir = Path.of(xdg);
    } else if (mac) {
      dir = home.resolve("Library/Application Support");
    } else {
      dir = home.resolve(".local/state");
    }
    return dir.resolve("m65fs").resolve("cmd_history");
  }

  /** The commands, oldest first. */
  List<String> lines() {
    return lines;
  }

  /**
   * Deletes all commands, also from the file (bash's {@code history -c} clears the list, which it
   * writes to the file at its end; this history is in the file at once).
   */
  void clear() throws IOException {
    lines.clear();
    if (file != null && Files.exists(file)) {
      Files.write(file, new byte[0]);
    }
  }

  /** Adds {@code line} (not blank ones, nor the last one again) and appends it to the file. */
  void add(String line) {
    if (line.isBlank() || line.indexOf('\n') >= 0 || (!lines.isEmpty() && lines.getLast().equals(line))) {
      return;
    }
    lines.add(line);
    if (lines.size() > MAX) {
      lines.removeFirst();
    }
    if (file != null) {
      try {
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.writeString(file, line + "\n", StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      } catch (IOException e) {
        // not kept: the session's history still has it
      }
    }
  }
}
