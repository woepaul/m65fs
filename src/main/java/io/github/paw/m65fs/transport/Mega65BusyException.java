package io.github.paw.m65fs.transport;

import java.io.IOException;
import java.io.Serial;

/** Another m65fs session on this computer (in any program) uses the MEGA65 and did not end in time. */
public class Mega65BusyException extends IOException {
  @Serial private static final long serialVersionUID = 1L;

  public Mega65BusyException(String message) {
    super(message);
  }
}
