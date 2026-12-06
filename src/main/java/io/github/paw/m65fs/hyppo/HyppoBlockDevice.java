package io.github.paw.m65fs.hyppo;

import io.github.paw.m65fs.block.BlockDevice;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/** The MEGA65's SD card through a {@link HyppoSession}; closing it ends the session. */
public final class HyppoBlockDevice implements BlockDevice {

  private final HyppoSession session;

  public HyppoBlockDevice(HyppoSession session) {
    this.session = Objects.requireNonNull(session);
  }

  @Override
  public long sectorCount() {
    return -1;
  }

  @Override
  public void read(long lba, ByteBuffer buf) throws IOException {
    session.readSectors(lba, buf);
  }

  @Override
  public void write(long lba, ByteBuffer buf) throws IOException {
    session.writeSectors(lba, buf);
  }

  @Override
  public void flush() {}

  @Override
  public boolean isReadOnly() {
    return false;
  }

  @Override
  public void close() throws IOException {
    session.close();
  }
}
