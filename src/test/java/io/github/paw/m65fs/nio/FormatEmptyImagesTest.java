package io.github.paw.m65fs.nio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import io.github.paw.m65fs.cbm.nio.CbmFileSystemProvider;
import io.github.paw.m65fs.cbm.nio.D81FileSystemProvider;
import io.github.paw.m65fs.fat32.FatImages;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** env formatEmptyImages: an empty new *.d64/*.d71/*.d81 on the card becomes an empty disk image. */
class FormatEmptyImagesTest {

  @TempDir Path tmp;

  Mega65FileSystem card(boolean format) throws IOException {
    var img = FatImages.partitioned(Files.createDirectories(tmp.resolve(format ? "on" : "off")), 64);
    return Mega65FileSystem.openImage(img.file(), Map.of("formatEmptyImages", format));
  }

  @Test
  void anEmptyNewImageIsFormatted() throws IOException {
    try (var card = card(true)) {
      Path d81 = Files.createFile(card.getPath("/NEW.D81"));
      assertEquals(819_200, Files.size(d81));
      try (var disk = CbmFileSystemProvider.newFileSystem(Files.newByteChannel(d81), Map.of())) {
        assertInstanceOf(D81FileSystemProvider.class, disk.provider());
        assertEquals("new disk", disk.diskName());
        try (var files = Files.list(disk.getPath("/"))) {
          assertEquals(List.of(), files.toList());
        }
      }
      assertEquals(174_848, Files.size(Files.createFile(card.getPath("/new.d64"))));
      assertEquals(349_696, Files.size(Files.createFile(card.getPath("/new.D71"))));
    }
  }

  @Test
  void onlyEmptyNewFilesWithAnImageName() throws IOException {
    try (var card = card(true)) {
      assertEquals(0, Files.size(Files.createFile(card.getPath("/notes.txt"))));
      assertEquals(3, Files.size(Files.write(card.getPath("/copied.d81"), new byte[3]))); // has content: as written
      Path existing = Files.write(card.getPath("/old.d81"), new byte[3]);
      Files.write(existing, new byte[0]); // truncated, but not new: stays empty
      assertEquals(0, Files.size(existing));
    }
  }

  @Test
  void offByDefault() throws IOException {
    try (var card = card(false)) {
      assertEquals(0, Files.size(Files.createFile(card.getPath("/new.d81"))));
    }
  }
}
