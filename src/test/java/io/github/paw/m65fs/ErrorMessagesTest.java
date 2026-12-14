package io.github.paw.m65fs;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * GUIs (m65kio in Dolphin) show the library's error texts on their own, so they start with a
 * capital letter. The CLI tools ({@code tools}) keep coreutils style for their own messages, and
 * programming errors (IllegalArgumentException, …) are for developers.
 */
class ErrorMessagesTest {

  private static final Pattern THROWN = Pattern.compile("new (\\w*Exception)\\(\\s*\"([a-z])");

  private static final Set<String> FOR_DEVELOPERS = Set.of("IllegalArgumentException",
      "IllegalStateException", "UnsupportedOperationException", "NullPointerException",
      "IndexOutOfBoundsException", "ArithmeticException", "AssertionError");

  @Test
  void libraryErrorsStartWithACapital() throws IOException {
    List<String> found = new ArrayList<>();
    Path root = Path.of("src/main/java");
    try (var files = Files.walk(root)) {
      for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
        if (p.toString().contains("/m65fs/tools/")) {
          continue;
        }
        String text = Files.readString(p);   // the text may be on the next line
        var m = THROWN.matcher(text);
        while (m.find()) {
          if (!FOR_DEVELOPERS.contains(m.group(1))) {
            long line = text.substring(0, m.start()).chars().filter(c -> c == '\n').count() + 1;
            found.add(root.relativize(p) + ":" + line + ": new " + m.group(1));
          }
        }
      }
    }
    assertEquals(List.of(), found);
  }
}
