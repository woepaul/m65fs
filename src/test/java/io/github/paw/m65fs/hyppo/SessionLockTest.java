package io.github.paw.m65fs.hyppo;

import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.paw.m65fs.transport.Mega65BusyException;
import io.github.paw.m65fs.transport.Target;
import java.io.IOException;
import java.net.Inet6Address;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class SessionLockTest {

  @Test
  void aSecondSessionIsBusyUntilTheFirstEnds() throws IOException {
    var target = new Target((Inet6Address) Inet6Address.getByName("::1"), 1, null);
    try (var _ = SessionLock.acquire(target)) {
      assertThrows(Mega65BusyException.class, () -> SessionLock.acquire(target, Duration.ofMillis(50)));
    }
    SessionLock.acquire(target, Duration.ofMillis(50)).close();
  }
}
