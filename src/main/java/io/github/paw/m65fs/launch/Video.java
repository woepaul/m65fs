package io.github.paw.m65fs.launch;

import io.github.paw.m65fs.hyppo.Starter;

/** PAL/NTSC switch done by a reset. */
public enum Video {
  UNCHANGED(Starter.VIDEO_UNCHANGED), PAL(Starter.VIDEO_PAL), NTSC(Starter.VIDEO_NTSC);

  final int code;

  Video(int code) {
    this.code = code;
  }
}
