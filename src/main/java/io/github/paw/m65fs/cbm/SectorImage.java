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
 * file on the MEGA65's card through m65fs) and cached. Changes stay in memory until
 * {@link #flush()}, which writes them in a crash-safe order: file data first, then directory
 * sectors, the BAM last. An error block after the sectors is left alone.
 */
final class SectorImage implements Closeable {

  private final SeekableByteChannel channel;
  private final CbmFormat format;
  private final boolean errorBlock;
  /** The index of each track's first sector (index 0 unused). */
  private final int[] trackStart;
  private final Map<TrackSector, byte[]> cache = new HashMap<>();
  /** Changed sectors and what they hold (decides the order of writing). */
  private final Map<TrackSector, Kind> dirty = new HashMap<>();

  /** What a sector holds; {@link #flush()} writes them in this order. */
  enum Kind { DATA, DIRECTORY, BAM }

  /** A sector's state before the current change (for {@link #rollback()}); null fields: not cached / not dirty. */
  private record Saved(byte[] cached, Kind kind) {}

  /** The sectors the current change has written, with their earlier state; null outside a change. */
  private Map<TrackSector, Saved> undo;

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

  /** Replaces sector {@code ts} (in memory until {@link #flush()}). */
  void write(TrackSector ts, byte[] sector, Kind kind) {
    requireValid(ts);
    if (sector.length != CbmFormat.SECTOR_SIZE) {
      throw new IllegalArgumentException("A sector has 256 bytes, not " + sector.length);
    }
    if (undo != null && !undo.containsKey(ts)) {
      undo.put(ts, new Saved(cache.get(ts), dirty.get(ts)));
    }
    cache.put(ts, sector.clone());
    dirty.merge(ts, kind, (old, now) -> old.compareTo(now) >= 0 ? old : now);
  }

  /** Starts a change that {@link #rollback()} can undo (and {@link #endChange()} keeps). */
  void beginChange() {
    undo = new HashMap<>();
  }

  void endChange() {
    undo = null;
  }

  /** Undoes the current change: its sectors get their state from before it back. */
  void rollback() {
    for (var e : undo.entrySet()) {
      if (e.getValue().cached() == null) {
        cache.remove(e.getKey());
      } else {
        cache.put(e.getKey(), e.getValue().cached());
      }
      if (e.getValue().kind() == null) {
        dirty.remove(e.getKey());
      } else {
        dirty.put(e.getKey(), e.getValue().kind());
      }
    }
    undo = null;
  }

  boolean isDirty() {
    return !dirty.isEmpty();
  }

  /** Writes the changed sectors to the channel: data, then directory, then BAM. */
  void flush() throws IOException {
    for (Kind kind : Kind.values()) {
      for (var e : dirty.entrySet()) {
        if (e.getValue() == kind) {
          channel.position((long) index(e.getKey()) * CbmFormat.SECTOR_SIZE);
          var buffer = ByteBuffer.wrap(cache.get(e.getKey()));
          while (buffer.hasRemaining()) {
            channel.write(buffer);
          }
        }
      }
    }
    dirty.clear();
  }

  private byte[] readFromChannel(TrackSector ts) throws IOException {
    var buffer = ByteBuffer.allocate(CbmFormat.SECTOR_SIZE);
    channel.position((long) index(ts) * CbmFormat.SECTOR_SIZE);
    while (buffer.hasRemaining()) {
      if (channel.read(buffer) < 0) {
        throw new EOFException("The image ends inside sector " + ts);
      }
    }
    return buffer.array();
  }

  private void requireValid(TrackSector ts) {
    if (!contains(ts)) {
      throw new IllegalArgumentException("No sector " + ts + " on a " + format.name());
    }
  }

  @Override
  public void close() throws IOException {
    channel.close();
  }
}
