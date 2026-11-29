package io.github.paw.m65fs.cbm.nio;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A path into a disk image, written {@code IMAGE.d81:INNER}: the image file's path, then a
 * {@code :} right after its {@code .d64}, {@code .d71}, {@code .d81}, {@code .d80} or {@code .d82}
 * extension (any case), then the path inside the image ({@code x.d81:/intro},
 * {@code m65:/GAMES/x.d81:/tools/a}; {@code x.d81:intro} means the same as {@code x.d81:/intro}).
 * The first such boundary counts. The syntax of the m65 tools and of KIO URLs (m65kio).
 *
 * @param image the image file's path, up to and including the extension
 * @param inner the path inside the image, as written ({@code ""} or {@code "/"} for its root)
 */
public record ImagePath(String image, String inner) {

  private static final Pattern PATTERN =
      Pattern.compile("(?i)^(.*?\\.d(?:64|71|81|80|82)):(.*)$", Pattern.DOTALL);

  /** The image and the path inside it, if {@code path} goes into a disk image. */
  public static Optional<ImagePath> of(String path) {
    var m = PATTERN.matcher(path);
    return m.matches() ? Optional.of(new ImagePath(m.group(1), m.group(2))) : Optional.empty();
  }

  /** The path inside the image, absolute ({@code "/"} for the root). */
  public String innerPath() {
    return inner.isEmpty() ? "/" : inner.startsWith("/") ? inner : "/" + inner;
  }
}
