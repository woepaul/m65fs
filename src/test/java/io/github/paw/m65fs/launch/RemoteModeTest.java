package io.github.paw.m65fs.launch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import org.junit.jupiter.api.Test;

class RemoteModeTest {

  /** A MEGA65: SHIFT+£ toggles, the first {@code deaf} presses are lost (still starting). */
  private static final class Fake {
    boolean on;
    int deaf;
    int presses;

    RemoteMode.Result switchOn() throws IOException {
      return RemoteMode.switchOn(t -> on, () -> {
        if (presses++ >= deaf) {
          on = !on;
        }
      }, 3);
    }
  }

  @Test
  void neverTogglesItOff() throws IOException {
    var m = new Fake();
    m.on = true;
    assertEquals(RemoteMode.Result.WAS_ON, m.switchOn());
    assertEquals(0, m.presses);
  }

  @Test
  void pressesUntilItIsOn() throws IOException {
    var m = new Fake();
    m.deaf = 2;
    assertEquals(RemoteMode.Result.SWITCHED_ON, m.switchOn());
    assertEquals(3, m.presses);
  }

  @Test
  void givesUp() throws IOException {
    var m = new Fake();
    m.deaf = 100;
    assertEquals(RemoteMode.Result.OFF, m.switchOn());
    assertEquals(3, m.presses);
  }
}
