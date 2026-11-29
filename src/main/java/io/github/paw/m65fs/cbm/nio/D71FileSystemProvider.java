package io.github.paw.m65fs.cbm.nio;

import io.github.paw.m65fs.cbm.CbmFormat;
import io.github.paw.m65fs.cbm.D71Format;

/** D71 images (scheme {@code "d71"}); everything else is in {@link CbmFileSystemProvider}. */
public final class D71FileSystemProvider extends CbmFileSystemProvider {

  @Override
  public String getScheme() {
    return "d71";
  }

  @Override
  boolean accepts(CbmFormat format) {
    return format instanceof D71Format;
  }

  @Override
  String formatName() {
    return "D71";
  }
}
