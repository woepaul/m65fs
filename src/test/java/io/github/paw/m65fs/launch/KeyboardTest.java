package io.github.paw.m65fs.launch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.launch.Keyboard.Decoder;
import io.github.paw.m65fs.launch.Keyboard.Stroke;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class KeyboardTest {

  private static List<Stroke> decode(String s) {
    byte[] b = s.getBytes(StandardCharsets.UTF_8);
    return new Decoder().decode(b, b.length);
  }

  @Test
  void aFrameIsTheTriggerFrameWithAnotherKeyCode() {
    byte[] f = Keyboard.frame(0x1c);
    assertEquals(128, f.length);
    assertArrayEquals(new byte[] {0x65, 'G', 'S', 'K', 'E', 'Y', 'C', 'O', 'D', 'E', 0x1c, 0x00},
        Arrays.copyOfRange(f, 36, 48));  // frame offset 100: after Ethernet, IPv6 and UDP headers (62) + 2
    byte[] release = Keyboard.frame(0x1c | Keyboard.RELEASE);
    assertEquals(0x1c, release[46]);
    assertEquals(0x10, release[47]);
    assertThrows(IllegalArgumentException.class, () -> Keyboard.frame(0x8000), "the hypervisor trap");
  }

  @Test
  void charactersAsOnTheMachine() {
    assertEquals(Stroke.of(0x1c), Keyboard.forChar('a').orElseThrow());
    assertEquals(new Stroke(Keyboard.LSHIFT, 0x1c), Keyboard.forChar('A').orElseThrow());
    assertEquals(new Stroke(Keyboard.LSHIFT, 0x1e), Keyboard.forChar('"').orElseThrow());  // SHIFT+2
    assertEquals(Stroke.of(0x5d), Keyboard.forChar('=').orElseThrow());                     // $5D is = here
    assertEquals(Stroke.of(Keyboard.POUND), Keyboard.forChar('£').orElseThrow());
    assertEquals(new Stroke(Keyboard.LSHIFT, 0x4a), Keyboard.forChar('?').orElseThrow());
    assertTrue(Keyboard.forChar('~').isEmpty());
  }

  @Test
  void theTerminalsKeys() {
    assertEquals(List.of(Stroke.of(0x4d), Stroke.of(Keyboard.RETURN), Stroke.of(Keyboard.DEL)), decode("p\r\u007f"));
    assertEquals(List.of(Stroke.shifted(Keyboard.CRSR_DOWN), Stroke.shifted(Keyboard.CRSR_RIGHT),
        Stroke.of(Keyboard.CRSR_DOWN), Stroke.of(Keyboard.CRSR_RIGHT)),
        decode("\u001b[A\u001b[1;5D\u001bOB\u001b[C"));  // up, left: SHIFT first, as on the C64
    assertEquals(List.of(Stroke.of(Keyboard.F1), new Stroke(Keyboard.LSHIFT, Keyboard.F1), Stroke.of(Keyboard.F9)),
        decode("\u001bOP\u001b[12~\u001b[20~"));
    assertEquals(List.of(Stroke.of(Keyboard.RUN_STOP)), decode("\u001b"));
    assertEquals(List.of(Stroke.of(Keyboard.RESTORE), new Stroke(Keyboard.LSHIFT, Keyboard.HOME)),
        decode("\u001b[5~\u001b[1;2H"));
    assertEquals(List.of(new Stroke(Keyboard.MEGA, 0x16)), decode("\u001b1"));   // Alt+1: MEGA+1
    assertEquals(List.of(new Stroke(Keyboard.CTRL, 0x2d)), decode("\u0012"));    // Ctrl+R: CTRL+R
    assertEquals(List.of(Stroke.of(Keyboard.RUN_STOP)), decode("\u0003"));   // Ctrl+C: RUN/STOP, as in m65.cmd
    assertEquals(List.of(Decoder.QUIT), decode("\u0004"));                    // Ctrl+D: quit
    assertEquals(List.of(Stroke.of(Keyboard.POUND)), decode("£"));
    assertEquals(List.of(), decode("\u001b[6~~"));  // PgDn and ~: no key
  }

  @Test
  void aCharacterSplitBetweenTwoReadsStillComesThrough() {
    byte[] pound = "£".getBytes(StandardCharsets.UTF_8);
    var d = new Decoder();
    assertEquals(List.of(), d.decode(pound, 1));
    assertEquals(List.of(Stroke.of(Keyboard.POUND)), d.decode(new byte[] {pound[1]}, 1));
  }

  @Test
  void runStopAndRestoreStayDownOverSeveralInterrupts() {
    assertEquals(100, Keyboard.Sender.holdMillis(Stroke.of(Keyboard.RUN_STOP)));
    assertEquals(100, Keyboard.Sender.holdMillis(Stroke.of(Keyboard.RESTORE)));
    assertEquals(20, Keyboard.Sender.holdMillis(Keyboard.forChar('a').orElseThrow()));
    assertEquals(List.of(Stroke.of(Keyboard.RUN_STOP)), decode("\u001b"));      // Esc alone: RUN/STOP
    assertEquals(List.of(Stroke.shifted(Keyboard.F11)), decode("\u001b[24~"));  // F12: SHIFT+F11
  }

  @Test
  void theKeysReleasedAreThoseTypedNeverOnesWhoseReleaseToggles() {
    var keys = Keyboard.sendable();
    assertTrue(keys.contains(0x4a), "/ (was stuck once)");
    assertTrue(keys.containsAll(List.of(0x12, 0x14, 0x11f, 0x76, 0x17d)));
    assertFalse(keys.contains(0x58), "Caps Lock: its release toggles");
    assertFalse(keys.contains(0x77), "HELP: its release toggles joystick lock");
    for (int c = 0x20; c < 0x7f; c++) {
      Keyboard.forChar(c).ifPresent(s -> {
        assertTrue(keys.contains(s.key()));
        assertTrue(s.modifier() == 0 || keys.contains(s.modifier()));
      });
    }
  }
}
