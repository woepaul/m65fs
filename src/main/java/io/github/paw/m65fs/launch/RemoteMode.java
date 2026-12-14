package io.github.paw.m65fs.launch;

import io.github.paw.m65fs.transport.Mega65Locator;
import io.github.paw.m65fs.transport.Target;
import java.io.IOException;
import java.net.Inet6Address;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.Arrays;

/**
 * Switches the MEGA65's Ethernet remote mode on from this computer by typing SHIFT+£ on its
 * keyboard ({@link Keyboard}): with DIP switch 2 on, the Ethernet controller takes keys also while
 * remote mode is off. DIP switch 2 alone doesn't switch it on: every reset switches it off, and
 * SHIFT+£ toggles it. The key frames go to every MEGA65 on the network (the core types them
 * whatever their address), so this toggles every one with DIP switch 2 on. A MEGA65 core only.
 *
 * <p>SHIFT+£ is a toggle, so it is typed only while the MEGA65 sends no beacon (one a second in
 * remote mode). The beacon comes from the hardware: unlike a trigger, waiting for it can't
 * disturb a MEGA65 that is still starting.
 */
public final class RemoteMode {

  /** How long to wait for the beacon before typing SHIFT+£ (again). */
  static final Duration BEACON = Duration.ofMillis(2500);

  /** {@code OFF}: no beacon, also after SHIFT+£. */
  public enum Result { WAS_ON, SWITCHED_ON, OFF }

  @FunctionalInterface
  interface Beacon {
    boolean heard(Duration timeout) throws IOException;
  }

  @FunctionalInterface
  interface Press {
    void shiftPound() throws IOException;
  }

  private RemoteMode() {}

  /**
   * Switches remote mode on unless it is.
   *
   * @param target the MEGA65's address, for its network interface
   * @param presses how many times to try
   */
  public static Result switchOn(Target target, int presses) throws IOException {
    // only its own beacon: with several MEGA65s on the network another one's says nothing
    return switchOn(t -> Mega65Locator.discover(t, a -> sameAddress(a, target)).isPresent(),
        () -> shiftPound(target), presses);
  }

  private static boolean sameAddress(Inet6Address a, Target target) {
    return Arrays.equals(a.getAddress(), target.address().getAddress());
  }

  static Result switchOn(Beacon beacon, Press press, int presses) throws IOException {
    if (beacon.heard(BEACON)) {
      return Result.WAS_ON;
    }
    for (int i = 0; i < presses; i++) {
      press.shiftPound();
      if (beacon.heard(BEACON)) {
        return Result.SWITCHED_ON;
      }
    }
    return Result.OFF;
  }

  private static void shiftPound(Target target) throws IOException {
    try (var keys = new Keyboard.Sender(target)) {
      keys.type(Keyboard.Stroke.shifted(Keyboard.POUND));
      Thread.sleep(200);                             // typed by then
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted");
    }
  }
}
