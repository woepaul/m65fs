package io.github.paw.m65fs.cbm.nio;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SeekableByteChannel;
import java.util.Arrays;

/**
 * A file being written: its content in memory (a file is at most a disk's worth of bytes),
 * written to the image when the channel is closed, by {@code onClose}.
 */
final class WriteChannel implements SeekableByteChannel {

  /** What happens with the content on close. */
  @FunctionalInterface
  interface OnClose {
    void write(byte[] content) throws IOException;
  }

  private final OnClose onClose;
  private byte[] data;
  private int size;
  private long position;
  private boolean open = true;

  WriteChannel(byte[] initial, boolean append, OnClose onClose) {
    this.data = initial.clone();
    this.size = initial.length;
    this.position = append ? size : 0;
    this.onClose = onClose;
  }

  @Override
  public int read(ByteBuffer dst) throws ClosedChannelException {
    ensureOpen();
    if (position >= size) {
      return -1;
    }
    int n = (int) Math.min(dst.remaining(), size - position);
    dst.put(data, (int) position, n);
    position += n;
    return n;
  }

  @Override
  public int write(ByteBuffer src) throws ClosedChannelException {
    ensureOpen();
    int n = src.remaining();
    long end = position + n;
    if (end > Integer.MAX_VALUE - 8) {
      throw new IllegalArgumentException("far too large for a disk image");
    }
    if (end > data.length) {
      data = Arrays.copyOf(data, (int) Math.max(end, data.length * 2L));
    }
    if (position > size) {
      Arrays.fill(data, size, (int) position, (byte) 0);
    }
    src.get(data, (int) position, n);
    position = end;
    size = Math.max(size, (int) end);
    return n;
  }

  @Override
  public long position() throws ClosedChannelException {
    ensureOpen();
    return position;
  }

  @Override
  public SeekableByteChannel position(long newPosition) throws ClosedChannelException {
    ensureOpen();
    if (newPosition < 0) {
      throw new IllegalArgumentException("negative position");
    }
    position = newPosition;
    return this;
  }

  @Override
  public long size() throws ClosedChannelException {
    ensureOpen();
    return size;
  }

  @Override
  public SeekableByteChannel truncate(long newSize) throws ClosedChannelException {
    ensureOpen();
    if (newSize < size) {
      size = (int) newSize;
    }
    position = Math.min(position, newSize);
    return this;
  }

  @Override
  public boolean isOpen() {
    return open;
  }

  /** Writes the content into the image. */
  @Override
  public void close() throws IOException {
    if (open) {
      open = false;
      onClose.write(Arrays.copyOf(data, size));
    }
  }

  private void ensureOpen() throws ClosedChannelException {
    if (!open) {
      throw new ClosedChannelException();
    }
  }
}
