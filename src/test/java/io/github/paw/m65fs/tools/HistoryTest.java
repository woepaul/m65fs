package io.github.paw.m65fs.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HistoryTest {

  @TempDir
  Path dir;

  @Test
  void keepsCommandsAcrossSessions() throws Exception {
    Path f = dir.resolve("m65fs/cmd_history");
    var a = History.of(f);
    a.add("PRINT \"ĀÉ\"");
    a.add("DIR");
    a.add("DIR");                 // not twice in a row
    a.add("  ");                  // not blank ones
    var b = History.of(f);        // a second session side by side
    b.add("LIST");
    assertEquals(List.of("PRINT \"ĀÉ\"", "DIR", "LIST"), History.of(f).lines());
  }

  @Test
  void readsTheLastOnesAndCutsALongFileBack() throws Exception {
    Path f = dir.resolve("h");
    var all = new ArrayList<String>();
    for (int i = 0; i < 2 * History.MAX + 5; i++) {
      all.add("PRINT " + i);
    }
    Files.write(f, all, StandardCharsets.UTF_8);
    var h = History.of(f);
    assertEquals(all.subList(all.size() - History.MAX, all.size()), h.lines());
    assertEquals(History.MAX, Files.readAllLines(f).size());
  }

  @Test
  void theFileIsInTheStateDirectoryOrWhereM65CmdHistorySays() {
    Path home = Path.of("/home/u");
    assertEquals(home.resolve(".local/state/m65fs/cmd_history"), History.file(Map.of(), false, false, home));
    assertEquals(Path.of("/s/m65fs/cmd_history"), History.file(Map.of("XDG_STATE_HOME", "/s"), false, false, home));
    assertEquals(home.resolve("Library/Application Support/m65fs/cmd_history"), History.file(Map.of(), false, true, home));
    assertEquals(Path.of("/x"), History.file(Map.of("M65_CMD_HISTORY", "/x"), false, false, home));
    assertNull(History.file(Map.of("M65_CMD_HISTORY", ""), false, false, home));
  }
}
