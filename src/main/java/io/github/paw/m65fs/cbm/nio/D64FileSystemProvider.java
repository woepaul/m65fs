package io.github.paw.m65fs.cbm.nio;

import io.github.paw.m65fs.cbm.CbmFormat;
import io.github.paw.m65fs.cbm.D64Format;

/** D64 images (scheme {@code "d64"}); everything else is in {@link CbmFileSystemProvider}. */
public final class D64FileSystemProvider extends CbmFileSystemProvider {

  @Override
  public String getScheme() {
    return "d64";
  }

  @Override
  boolean accepts(CbmFormat format) {
    return format instanceof D64Format;
  }

  @Override
  String formatName() {
    return "D64";
  }
}
