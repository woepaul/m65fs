package io.github.paw.m65fs.cbm.nio;

import io.github.paw.m65fs.cbm.CbmFormat;
import io.github.paw.m65fs.cbm.D80Format;

/** D80 images (scheme {@code "d80"}); everything else is in {@link CbmFileSystemProvider}. */
public final class D80FileSystemProvider extends CbmFileSystemProvider {

  @Override
  public String getScheme() {
    return "d80";
  }

  @Override
  boolean accepts(CbmFormat format) {
    return format instanceof D80Format;
  }

  @Override
  String formatName() {
    return "D80";
  }
}
