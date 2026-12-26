package io.github.paw.m65fs.hyppo;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One assembled piece of src/main/asm/hyppo/ (built by tools/build-blobs.sh): its bytes and the
 * labels of its fields, from ACME's label file.
 */
record Blob(String name, byte[] code, Map<String, Integer> labels) {

  /** Where the loop calls a request: the first byte of the UDP payload. */
  static final int PAYLOAD = 0x6840;

  static final Blob LOOP = load("loop");
  static final Blob ECHO = load("echo");
  static final Blob PEEK = load("peek");
  static final Blob POKE = load("poke");
  static final Blob SDCMD = load("sdcmd");
  static final Blob REGS = load("regs");
  static final Blob CALL = load("call");
  static final Blob AGAIN = load("again");
  static final Blob RDSEC = load("rdsec");
  static final Blob WRSEC = load("wrsec");
  static final Blob QSPI = load("qspi");
  static final Blob FLSD = load("flsd");
  /** Not a request: the reset's hook and trampoline ({@link Starter}). */
  static final Blob START = load("start");

  /** A label's value. */
  int label(String label) {
    Integer v = labels.get(label);
    if (v == null) {
      throw new IllegalStateException("hyppo_" + name + ".lbl has no label " + label);
    }
    return v;
  }

  /** The payload offset of a label in a request. */
  int offset(String label) {
    return label(label) - PAYLOAD;
  }

  /** A copy of the code, at least {@code size} bytes long. */
  byte[] copy(int size) {
    return java.util.Arrays.copyOf(code, Math.max(size, code.length));
  }

  private static Blob load(String name) {
    String base = "/io/github/paw/m65fs/blobs/hyppo_" + name;
    try {
      return new Blob(name, read(base + ".bin"), parseLabels(new String(read(base + ".lbl"), StandardCharsets.US_ASCII)));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] read(String path) throws IOException {
    try (InputStream in = Objects.requireNonNull(Blob.class.getResourceAsStream(path), "missing resource " + path)) {
      return in.readAllBytes();
    }
  }

  /** ACME's label file: lines like {@code \tname\t= $6887\t; ?}. */
  static Map<String, Integer> parseLabels(String text) {
    Map<String, Integer> labels = new HashMap<>();
    for (String line : text.split("\n")) {
      String[] f = line.trim().split("\\s+");
      if (f.length >= 3 && f[1].equals("=") && f[2].startsWith("$")) {
        labels.put(f[0], (int) Long.parseLong(f[2].substring(1), 16)); // negative values come as $ffffxxxx
      }
    }
    return Map.copyOf(labels);
  }
}
