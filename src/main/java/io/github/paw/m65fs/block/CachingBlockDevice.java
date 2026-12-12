package io.github.paw.m65fs.block;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Sector cache in front of a slow {@link BlockDevice} (the network).
 *
 * <ul>
 *   <li>Small reads (up to {@code readAhead} sectors: FAT, directories, boot sectors) are
 *       cached; a miss fetches the missing sectors of the read, and nothing beyond (every
 *       sector costs a round trip, and metadata reads already come in useful pieces: a
 *       directory cluster, one boot sector).
 *   <li>Large reads (bulk file data) go straight to the device and are not cached, so they
 *       do not evict metadata.
 *   <li>Writes are write-through: the device is updated immediately and cached copies are
 *       replaced.
 * </ul>
 *
 * Thread-safe.
 */
public final class CachingBlockDevice implements BlockDevice {

  public static final int DEFAULT_READ_AHEAD = 16;
  public static final int DEFAULT_CAPACITY = 8192; // sectors = 4 MiB

  private final BlockDevice dev;
  private final int readAhead;
  private final Map<Long, byte[]> cache;
  private long hits;
  private long misses;

  public CachingBlockDevice(BlockDevice dev) {
    this(dev, DEFAULT_READ_AHEAD, DEFAULT_CAPACITY);
  }

  public CachingBlockDevice(BlockDevice dev, int readAhead, int capacitySectors) {
    this.dev = Objects.requireNonNull(dev);
    if (readAhead < 1 || capacitySectors < readAhead) {
      throw new IllegalArgumentException("Invalid cache geometry");
    }
    this.readAhead = readAhead;
    this.cache = new LinkedHashMap<>(capacitySectors * 4 / 3 + 1, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<Long, byte[]> eldest) {
        return size() > capacitySectors;
      }
    };
  }

  @Override
  public long sectorCount() throws IOException {
    return dev.sectorCount();
  }

  @Override
  public synchronized void read(long lba, ByteBuffer buf) throws IOException {
    int n = BlockDevice.sectors(lba, buf);
    if (n > readAhead) {
      // Bulk transfer straight from the device. Safe because the cache is write-through and
      // therefore never holds data that differs from the device.
      dev.read(lba, buf);
      return;
    }
    for (int i = 0; i < n; ) {
      byte[] s = cache.get(lba + i);
      if (s != null) {
        hits++;
        buf.put(s);
        i++;
        continue;
      }
      int run = 1;                           // the missing sectors from here on, in one read
      while (i + run < n && !cache.containsKey(lba + i + run)) {
        run++;
      }
      misses += run;
      for (byte[] f : fill(lba + i, run)) {
        buf.put(f);
      }
      i += run;
    }
  }

  /** Reads {@code n} sectors starting at {@code lba} into the cache; returns them. */
  private byte[][] fill(long lba, int n) throws IOException {
    ByteBuffer b = ByteBuffer.allocate(n * SECTOR_SIZE);
    dev.read(lba, b);
    byte[][] out = new byte[n][];
    for (int i = 0; i < n; i++) {
      byte[] s = new byte[SECTOR_SIZE];
      b.get(i * SECTOR_SIZE, s);
      cache.put(lba + i, s);
      out[i] = s;
    }
    return out;
  }


  @Override
  public synchronized void write(long lba, ByteBuffer buf) throws IOException {
    int n = BlockDevice.sectors(lba, buf);
    int start = buf.position();
    dev.write(lba, buf);
    for (int i = 0; i < n; i++) {
      byte[] cached = cache.get(lba + i);
      if (cached != null) {
        buf.get(start + i * SECTOR_SIZE, cached);
      }
    }
  }

  /** Drops all cached sectors (e.g. after something else changed the card). */
  @Override
  public void writtenElsewhere() throws IOException {
    invalidate();
    dev.writtenElsewhere();
  }

  public synchronized void invalidate() {
    cache.clear();
  }

  public synchronized long hits() {
    return hits;
  }

  public synchronized long misses() {
    return misses;
  }

  @Override
  public void flush() throws IOException {
    dev.flush();
  }

  @Override
  public boolean isReadOnly() {
    return dev.isReadOnly();
  }

  @Override
  public void close() throws IOException {
    dev.close();
  }
}
