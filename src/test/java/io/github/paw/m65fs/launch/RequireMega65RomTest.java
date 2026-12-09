package io.github.paw.m65fs.launch;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.block.ImageFileBlockDevice;
import io.github.paw.m65fs.fat32.FatImages;
import io.github.paw.m65fs.hyppo.FakeHyppo;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RequireMega65RomTest {

  static void version(FakeHyppo fake, String v) {
    for (int i = 0; i < v.length(); i++) {
      fake.pokeMemory(0x20016 + i, (byte) v.charAt(i));
    }
  }

  @Test
  void onlyAMega65RomPasses(@TempDir Path tmp) throws IOException {
    var img = FatImages.partitioned(tmp, 64);
    try (var dev = ImageFileBlockDevice.open(img.file(), false); var fake = new FakeHyppo(dev, 0.05, 0.05, 1)) {
      version(fake, "V911008");
      var e = assertThrows(Mega65Launcher.NotMega65RomException.class,
          () -> Mega65Launcher.requireMega65Rom(fake.target()));
      assertEquals("C65 911008", e.rom().name());
      assertTrue(e.getMessage().contains("m65.reset --rom"), e.getMessage());
      version(fake, "V9x1008");
      assertThrows(Mega65Launcher.NotMega65RomException.class, () -> Mega65Launcher.requireMega65Rom(fake.target()),
          "unknown ROM");
      version(fake, "V920423");
      assertDoesNotThrow(() -> Mega65Launcher.requireMega65Rom(fake.target()));
      assertEquals(3, fake.resumes, "the program continues after each check");
      assertEquals(0, fake.dirtyResumes);
      assertEquals(List.of(), fake.errors());
    }
  }
}
