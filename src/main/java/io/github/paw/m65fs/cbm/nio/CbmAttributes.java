package io.github.paw.m65fs.cbm.nio;

import io.github.paw.m65fs.cbm.FileType;
import io.github.paw.m65fs.cbm.TrackSector;
import java.nio.file.attribute.FileTime;

/** {@link CbmFileAttributes} of one node. */
record CbmAttributes(boolean isDirectory, long size, FileTime time, FileType fileType, boolean isLocked,
    boolean isClosed, int blocks, TrackSector start) implements CbmFileAttributes {

  @Override
  public FileTime lastModifiedTime() {
    return time;
  }

  @Override
  public FileTime lastAccessTime() {
    return time;
  }

  @Override
  public FileTime creationTime() {
    return time;
  }

  @Override
  public boolean isRegularFile() {
    return !isDirectory;
  }

  @Override
  public boolean isSymbolicLink() {
    return false;
  }

  @Override
  public boolean isOther() {
    return false;
  }

  /** The start sector: unique per file within an image. */
  @Override
  public Object fileKey() {
    return start;
  }
}
