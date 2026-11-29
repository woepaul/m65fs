package io.github.paw.m65fs.cbm.nio;

import io.github.paw.m65fs.cbm.FileType;
import io.github.paw.m65fs.cbm.TrackSector;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * The attributes of a file or directory in a disk image ({@code readAttributes(path,
 * CbmFileAttributes.class)}, view {@code cbm}). CBM DOS stores no times; they are the image
 * file's last-modified time.
 */
public interface CbmFileAttributes extends BasicFileAttributes {

  /** PRG, SEQ, USR or DEL for files, CBM for (D81) subdirectories, null for the root. */
  FileType fileType();

  /** Locked ({@code DIR} shows {@code <}). */
  boolean isLocked();

  /** Closed properly (false for an unfinished "splat" file, {@code *}). */
  boolean isClosed();

  /** The size in blocks as the directory lists it. */
  int blocks();

  /** The first sector (of the file, or of the subdirectory's partition); null for the root. */
  TrackSector start();
}
