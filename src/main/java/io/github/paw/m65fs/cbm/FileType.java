package io.github.paw.m65fs.cbm;

/** The file types of CBM DOS (bits 0-3 of a directory entry's type byte). */
public enum FileType {
  DEL, SEQ, PRG, USR, REL,
  /** A 1581 partition; a subdirectory if it meets the rules (see {@link D81Format}). */
  CBM;

  /** The type for bits 0-3 of a type byte, or null for the invalid values 6-15. */
  static FileType of(int typeByte) {
    int t = typeByte & 0x0f;
    return t < values().length ? values()[t] : null;
  }
}
