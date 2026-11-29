package io.github.paw.m65fs.cbm;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.util.HashMap;
import java.util.Map;

/**
 * The 256-byte sectors of a disk image, read on demand from any channel (a local file, or a
 * file on the MEGA65's card through m65fs) and cached. An error block after the sectors is left
 * alone.
 */
final class SectorImage implements Closeable {

  private final SeekableByteChannel channel;
  private final CbmFormat format;
  private final boolean errorBlock;
  /** The index of each track's first sector (index 0 unused). */
  private final int[] trackStart;
  private final Map<TrackSector, byte[]> cache = new HashMap<>();

  SectorImage(SeekableByteChannel channel, CbmFormat format, boolean errorBlock) {
    this.channel = channel;
    this.format = format;
    this.errorBlock = errorBlock;
    trackStart = new int[format.tracks() + 2];
    for (int t = 1; t <= format.tracks(); t++) {
      trackStart[t + 1] = trackStart[t] + format.sectorsPerTrack(t);
    }
  }

  CbmFormat format() {
    return format;
  }

  boolean hasErrorBlock() {
    return errorBlock;
  }

  /** Whether {@code ts} exists on this disk. */
  boolean contains(TrackSector ts) {
    return ts.track() >= 1 && ts.track() <= format.tracks() && ts.sector() < format.sectorsPerTrack(ts.track());
  }

  /** The position of {@code ts} among all sectors (0 = 1/0). */
  int index(TrackSector ts) {
    requireValid(ts);
    return trackStart[ts.track()] + ts.sector();
  }

  /** A copy of sector {@code ts}. */
  byte[] read(TrackSector ts) throws IOException {
    requireValid(ts);
    byte[] cached = cache.get(ts);
    if (cached == null) {
      cached = readFromChannel(ts);
      cache.put(ts, cached);
    }
    return cached.clone();
  }

  private byte[] readFromChannel(TrackSector ts) throws IOException {
    var buffer = ByteBuffer.allocate(CbmFormat.SECTOR_SIZE);
    channel.position((long) index(ts) * CbmFormat.SECTOR_SIZE);
    while (buffer.hasRemaining()) {
      if (channel.read(buffer) < 0) {
        throw new EOFException("the image ends inside sector " + ts);
      }
    }
    return buffer.array();
  }

  private void requireValid(TrackSector ts) {
    if (!contains(ts)) {
      throw new IllegalArgumentException("no sector " + ts + " on a " + format.name());
    }
  }

  @Override
  public void close() throws IOException {
    channel.close();
  }
}
