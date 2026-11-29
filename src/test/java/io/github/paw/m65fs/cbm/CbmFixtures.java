package io.github.paw.m65fs.cbm;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.GZIPInputStream;

/** The reference images made by tools/make-cbm-fixtures.sh (VICE's c1541). */
final class CbmFixtures {

  private CbmFixtures() {}

  /** Unpacks fixture {@code name} (e.g. "fixture.d64") into {@code dir}. */
  static Path unpack(String name, Path dir) throws IOException {
    Path target = dir.resolve(name);
    try (InputStream in = new GZIPInputStream(CbmFixtures.class.getResourceAsStream(name + ".gz"))) {
      Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }
    return target;
  }

  static CbmVolume open(String name, Path dir) throws IOException {
    return CbmVolume.open(Files.newByteChannel(unpack(name, dir), StandardOpenOption.READ));
  }

  /** The content the script wrote into file {@code name}. */
  static byte[] payload(String name, int length) {
    byte[] b = new byte[length];
    for (int i = 0; i < length; i++) {
      b[i] = (byte) (i * 7 + name.length() * 13 + i / 256);
    }
    return b;
  }

  static String name(DirEntry e) {
    return Petscii.toName(e.name(), Petscii.Charset.LOWER);
  }
}
