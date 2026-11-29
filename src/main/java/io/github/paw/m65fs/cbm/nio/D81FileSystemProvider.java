package io.github.paw.m65fs.cbm.nio;

import io.github.paw.m65fs.cbm.CbmFormat;
import io.github.paw.m65fs.cbm.D81Format;

/** D81 images (scheme {@code "d81"}); everything else is in {@link CbmFileSystemProvider}. */
public final class D81FileSystemProvider extends CbmFileSystemProvider {

  @Override
  public String getScheme() {
    return "d81";
  }

  @Override
  boolean accepts(CbmFormat format) {
    return format instanceof D81Format;
  }

  @Override
  String formatName() {
    return "D81";
  }
}
