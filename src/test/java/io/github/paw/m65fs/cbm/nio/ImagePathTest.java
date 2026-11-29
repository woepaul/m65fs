package io.github.paw.m65fs.cbm.nio;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.paw.m65fs.cbm.D64Format;
import io.github.paw.m65fs.cbm.EmptyImage;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link ImagePath} and {@link CbmFileSystem#deriveName}, shared by the tools and m65kio. */
class ImagePathTest {

  @TempDir Path tmp;

  @Test
  void split() {
    assertEquals(Optional.of(new ImagePath("m65:/GAMES/x.d81", "/intro")), ImagePath.of("m65:/GAMES/x.d81:/intro"));
    assertEquals("/intro", ImagePath.of("x.D64:intro").orElseThrow().innerPath());
    assertEquals("/", ImagePath.of("/GAMES/x.d71:").orElseThrow().innerPath());
    assertEquals("/", ImagePath.of("/GAMES/x.d82:/").orElseThrow().innerPath());
    // the first boundary counts; a d81 without ':' is just a file
    assertEquals("/a.d81", ImagePath.of("/a.d81:/b.d81:/c").orElseThrow().image());
    assertEquals(Optional.empty(), ImagePath.of("/GAMES/x.d81"));
    assertEquals(Optional.empty(), ImagePath.of("/GAMES/x.d8:/y"));
  }

  @Test
  void derivedNames() throws IOException {
    var image = tmp.resolve("x.d64");
    Files.write(image, EmptyImage.create(D64Format.STANDARD));
    try (var disk = (CbmFileSystem) FileSystems.newFileSystem(image)) {
      assertEquals("game", disk.deriveName("Game.PRG").name());
      assertEquals("notes_s", disk.deriveName("notes.seq").name());
      assertEquals("readme.txt", disk.deriveName("README.TXT").name());
      assertEquals("my←file", disk.deriveName("my_file.prg").name());
      assertEquals("a very long name", disk.deriveName("A Very Long Name Indeed.prg").name());
      assertEquals("a very long na#2", disk.deriveName("A Very Long Name Indeed.prg").withTail("#2"));
      assertEquals("caf-", disk.deriveName("café.prg").name());
      assertEquals("file", disk.deriveName("").name());
    }
  }
}
