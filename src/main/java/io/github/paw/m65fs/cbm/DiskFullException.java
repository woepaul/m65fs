package io.github.paw.m65fs.cbm;

import java.io.IOException;

/** No free blocks left for a file, or no room left in the directory. */
public class DiskFullException extends IOException {

  public DiskFullException(String message) {
    super(message);
  }
}
