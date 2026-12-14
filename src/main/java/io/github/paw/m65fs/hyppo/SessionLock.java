package io.github.paw.m65fs.hyppo;

import io.github.paw.m65fs.transport.Mega65BusyException;
import io.github.paw.m65fs.transport.Mega65Finder;
import io.github.paw.m65fs.transport.Target;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * One session per MEGA65 on this computer at a time. A second trigger while a session runs
 * would reach its loop, and the first session to end would let the program continue under the
 * other: so a session waits for the one before it, in this JVM (a semaphore per MEGA65) and in
 * other programs (a file lock next to the remembered address, {@code
 * ~/.cache/m65fs/session-ADDRESS-PORT.lock}). Other computers are not covered.
 */
final class SessionLock implements AutoCloseable {

  /** How long a session waits for the one before it (a copy of a large file takes longer). */
  static final Duration WAIT = Duration.ofSeconds(10);
  private static final long POLL_MS = 20;
  private static final ConcurrentHashMap<String, Semaphore> IN_JVM = new ConcurrentHashMap<>();

  private final Semaphore semaphore;
  private final FileChannel channel;
  private final FileLock lock;
  private boolean released;

  private SessionLock(Semaphore semaphore, FileChannel channel, FileLock lock) {
    this.semaphore = semaphore;
    this.channel = channel;
    this.lock = lock;
  }

  /** Waits up to {@link #WAIT} for the session before this one on {@code target} to end. */
  static SessionLock acquire(Target target) throws IOException {
    return acquire(target, WAIT);
  }

  /** @throws Mega65BusyException if it does not end within {@code wait} */
  static SessionLock acquire(Target target, Duration wait) throws IOException {
    String key = HexFormat.of().formatHex(target.address().getAddress()) + "-" + target.port();
    Semaphore semaphore = IN_JVM.computeIfAbsent(key, k -> new Semaphore(1, true));
    long deadline = System.nanoTime() + wait.toNanos();
    try {
      if (!semaphore.tryAcquire(wait.toNanos(), TimeUnit.NANOSECONDS)) {
        throw busy(target, wait);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted while waiting for the MEGA65's other session");
    }
    FileChannel channel = null;
    try {
      var cache = Mega65Finder.cacheFile(System.getenv());
      if (cache.isEmpty()) {
        return new SessionLock(semaphore, null, null);
      }
      Path file = cache.get().resolveSibling("session-" + key + ".lock");
      Files.createDirectories(file.getParent());
      channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
      while (true) {
        FileLock lock = channel.tryLock();
        if (lock != null) {
          return new SessionLock(semaphore, channel, lock);
        }
        if (System.nanoTime() > deadline) {
          throw busy(target, wait);
        }
        Thread.sleep(POLL_MS);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      close(channel);
      semaphore.release();
      throw new InterruptedIOException("Interrupted while waiting for the MEGA65's other session");
    } catch (IOException | RuntimeException e) {
      close(channel);
      semaphore.release();
      throw e;
    }
  }

  private static Mega65BusyException busy(Target target, Duration wait) {
    return new Mega65BusyException("MEGA65 at " + target + " is busy: another m65fs session on this computer"
        + " did not end within " + wait.toSeconds() + " s");
  }

  private static void close(FileChannel channel) {
    if (channel != null) {
      try {
        channel.close();
      } catch (IOException _) {
        // nothing held
      }
    }
  }

  @Override
  public synchronized void close() {
    if (released) {
      return;
    }
    released = true;
    try {
      if (lock != null) {
        lock.release();
      }
    } catch (IOException _) {
      // closing the channel releases it too
    } finally {
      close(channel);
      semaphore.release();
    }
  }
}
