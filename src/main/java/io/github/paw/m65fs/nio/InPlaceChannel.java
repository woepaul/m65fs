package io.github.paw.m65fs.nio;

import io.github.paw.m65fs.block.BlockDevice;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;

/**
 * An existing file of fixed size, read and written in place: straight through the card sectors
 * where it lies ({@link io.github.paw.m65fs.fat32.Fat32Volume#fileDevice}), a partial sector
 * read, changed and written back. For disk images (D64, D71, D81, ...): a change of a few blocks
 * writes those, not the whole image. The file can't grow or shrink; there is no all-or-nothing
 * on close, as with a disk drive. Changed sectors are kept here (each read once) and written at
 * {@link #close} or when {@link #MAX_DIRTY} are pending, neighbours in one transfer: a disk image
 * written block by block (256 bytes, half a card sector) would otherwise cost a read and a write
 * per block. Closing it sets the file's modification time if anything was written.
 */
final class InPlaceChannel implements SeekableByteChannel {

  private static final int SECTOR = BlockDevice.SECTOR_SIZE;

  /** Whole sectors per device call (the transport splits bigger ones anyway). */
  private static final int MAX_SECTORS = 128;

  /** Changed sectors kept before they are written (1 MB; a D81 is 1600). */
  static final int MAX_DIRTY = 2048;

  /** Changed sectors not yet written, by sector number. */
  private final java.util.TreeMap<Long, byte[]> dirty = new java.util.TreeMap<>();

  private final BlockDevice dev;
  private final long size;
  private final boolean readOnly;
  private long position;
  private boolean open = true;

  InPlaceChannel(BlockDevice dev, long size, boolean readOnly) {
    this.dev = dev;
    this.size = size;
    this.readOnly = readOnly;
  }

  @Override
  public synchronized int read(ByteBuffer dst) throws IOException {
    ensureOpen();
    if (position >= size) {
      return -1;
    }
    int n = (int) Math.min(dst.remaining(), size - position);
    int done = 0;
    while (done < n) {
      long sector = position / SECTOR;
      int off = (int) (position % SECTOR);
      int left = n - done;
      if (off == 0 && left >= SECTOR && !dirty.containsKey(sector)) {
        // whole sectors up to the next changed one, in one transfer
        long end = sector + Math.min(left / SECTOR, MAX_SECTORS);
        Long next = dirty.ceilingKey(sector);
        if (next != null && next < end) {
          end = next;
        }
        int bytes = (int) (end - sector) * SECTOR;
        dev.read(sector, dst.slice(dst.position(), bytes));
        dst.position(dst.position() + bytes);
        done += bytes;
        position += bytes;
      } else {
        byte[] s = sector(sector);
        int bytes = Math.min(left, SECTOR - off);
        dst.put(s, off, bytes);
        done += bytes;
        position += bytes;
      }
    }
    return n;
  }

  @Override
  public synchronized int write(ByteBuffer src) throws IOException {
    ensureOpen();
    if (readOnly) {
      throw new NonWritableChannelException();
    }
    int n = src.remaining();
    if (position + n > size) {
      throw new IOException("A file opened in place can't grow (" + size + " bytes, a write up to "
          + (position + n) + ")");
    }
    int done = 0;
    while (done < n) {
      long sector = position / SECTOR;
      int off = (int) (position % SECTOR);
      int left = n - done;
      byte[] s = off == 0 && left >= SECTOR ? new byte[SECTOR] : sector(sector);  // (a whole one isn't read)
      int bytes = Math.min(left, SECTOR - off);
      src.get(s, off, bytes);
      dirty.put(sector, s);
      done += bytes;
      position += bytes;
      if (dirty.size() >= MAX_DIRTY) {
        writeDirty();
      }
    }
    return n;
  }

  /** A sector's content: the changed copy, or read from the card. */
  private byte[] sector(long sector) throws IOException {
    byte[] s = dirty.get(sector);
    if (s == null) {
      s = new byte[SECTOR];
      dev.read(sector, ByteBuffer.wrap(s));
    }
    return s;
  }

  /** Writes the changed sectors, runs of neighbours in one transfer each. */
  private void writeDirty() throws IOException {
    while (!dirty.isEmpty()) {
      long first = dirty.firstKey();
      int count = 1;
      while (count < MAX_SECTORS && dirty.containsKey(first + count)) {
        count++;
      }
      ByteBuffer run = ByteBuffer.allocate(count * SECTOR);
      for (int i = 0; i < count; i++) {
        run.put(dirty.get(first + i));
      }
      dev.write(first, run.flip());
      for (int i = 0; i < count; i++) {
        dirty.remove(first + i);
      }
    }
  }

  @Override
  public synchronized long position() throws IOException {
    ensureOpen();
    return position;
  }

  @Override
  public synchronized SeekableByteChannel position(long newPosition) throws IOException {
    ensureOpen();
    if (newPosition < 0) {
      throw new IllegalArgumentException("Negative position");
    }
    position = newPosition;
    return this;
  }

  @Override
  public synchronized long size() throws IOException {
    ensureOpen();
    return size;
  }

  @Override
  public synchronized SeekableByteChannel truncate(long newSize) throws IOException {
    ensureOpen();
    if (newSize < size) {
      throw new IOException("A file opened in place can't shrink");
    }
    return this;
  }

  @Override
  public synchronized boolean isOpen() {
    return open;
  }

  /** Writes the changed sectors, flushes and sets the file's modification time if it was written. */
  @Override
  public synchronized void close() throws IOException {
    if (open) {
      open = false;
      try {
        writeDirty();
      } finally {
        dev.close();
      }
    }
  }

  private void ensureOpen() throws IOException {
    if (!open) {
      throw new ClosedChannelException();
    }
  }
}
