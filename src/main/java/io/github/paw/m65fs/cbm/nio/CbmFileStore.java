package io.github.paw.m65fs.cbm.nio;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileStoreAttributeView;

/** The disk of an image: named like the disk, sized in blocks of 254 bytes as the drive counts. */
final class CbmFileStore extends FileStore {

  private static final int BLOCK_PAYLOAD = 254;
  private final CbmFileSystem fs;

  CbmFileStore(CbmFileSystem fs) {
    this.fs = fs;
  }

  @Override
  public String name() {
    return fs.diskName();
  }

  @Override
  public String type() {
    return fs.volume().format().name();
  }

  @Override
  public boolean isReadOnly() {
    return fs.isReadOnly();
  }

  @Override
  public long getTotalSpace() {
    return (long) fs.volume().blocksTotal() * BLOCK_PAYLOAD;
  }

  @Override
  public long getUsableSpace() throws IOException {
    return isReadOnly() ? 0 : getUnallocatedSpace();
  }

  @Override
  public long getUnallocatedSpace() throws IOException {
    return (long) fs.volume().blocksFree() * BLOCK_PAYLOAD;
  }

  @Override
  public boolean supportsFileAttributeView(Class<? extends FileAttributeView> type) {
    return type == BasicFileAttributeView.class;
  }

  @Override
  public boolean supportsFileAttributeView(String name) {
    return fs.supportedFileAttributeViews().contains(name);
  }

  @Override
  public <V extends FileStoreAttributeView> V getFileStoreAttributeView(Class<V> type) {
    return null;
  }

  @Override
  public Object getAttribute(String attribute) throws IOException {
    return switch (attribute) {
      case "totalSpace" -> getTotalSpace();
      case "usableSpace" -> getUsableSpace();
      case "unallocatedSpace" -> getUnallocatedSpace();
      default -> throw new UnsupportedOperationException("Attribute " + attribute);
    };
  }
}
