package io.github.paw.m65fs.cbm.nio;

import io.github.paw.m65fs.cbm.CbmFormat;
import io.github.paw.m65fs.cbm.D82Format;

/** D82 images (scheme {@code "d82"}); everything else is in {@link CbmFileSystemProvider}. */
public final class D82FileSystemProvider extends CbmFileSystemProvider {

  @Override
  public String getScheme() {
    return "d82";
  }

  @Override
  boolean accepts(CbmFormat format) {
    return format instanceof D82Format;
  }

  @Override
  String formatName() {
    return "D82";
  }
}
