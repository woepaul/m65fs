package io.github.paw.m65fs.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The offline parts of {@link Mega65Finder}: cache location, M65_TARGET, remembered address. */
class Mega65FinderTest {

  @TempDir
  Path tmp;

  @Test
  void cacheFileLocations() {
    assertEquals(Optional.of(Path.of("/x/m65fs/target")),
        Mega65Finder.cacheFile(Map.of("XDG_CACHE_HOME", "/x", "HOME", "/h")));
    assertEquals(Optional.of(Path.of("/h/.cache/m65fs/target")), Mega65Finder.cacheFile(Map.of("HOME", "/h")));
    assertEquals(Optional.of(Path.of("/l/m65fs/target")), Mega65Finder.cacheFile(Map.of("LOCALAPPDATA", "/l")));
    assertEquals(Optional.empty(), Mega65Finder.cacheFile(Map.of()));
  }

  @Test
  void explicitTargetWinsWithoutNetwork() throws IOException {
    Map<String, String> env = Map.of("M65_TARGET", " fe80::1%eth9 ", "XDG_CACHE_HOME", tmp.toString());
    assertEquals("fe80::1%eth9", Mega65Finder.find(env));
    assertEquals(Optional.of("fe80::1%eth9"), Mega65Finder.known(env));
    assertTrue(Mega65Finder.isExplicit(env));
  }

  @Test
  void rememberedAddress() throws IOException {
    Map<String, String> env = Map.of("XDG_CACHE_HOME", tmp.toString());
    assertEquals(Optional.empty(), Mega65Finder.known(env));
    Path cache = tmp.resolve("m65fs/target");
    Files.createDirectories(cache.getParent());
    Files.writeString(cache, "fe80::4065:1ff:fe00:1%enp5s0\n");
    assertEquals(Optional.of("fe80::4065:1ff:fe00:1%enp5s0"), Mega65Finder.remembered(env));
    assertEquals(Optional.of("fe80::4065:1ff:fe00:1%enp5s0"), Mega65Finder.known(env));
    assertFalse(Mega65Finder.isExplicit(env));
  }

  @Test
  void blankCacheIsNoAddress() throws IOException {
    Path cache = tmp.resolve("m65fs/target");
    Files.createDirectories(cache.getParent());
    Files.writeString(cache, "  \n");
    assertEquals(Optional.empty(), Mega65Finder.known(Map.of("XDG_CACHE_HOME", tmp.toString())));
  }
}
