package io.github.paw.m65fs.launch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BootLoadersTest {

  @Test
  void c64LoaderCarriesTheNameInItsLast17Bytes() {
    byte[] prg = BootLoaders.c64(Petscii.fromAscii("hello"));
    assertEquals(0x0801, (prg[0] & 0xff) | (prg[1] & 0xff) << 8);
    // 10 SYS2061
    assertArrayEquals(new byte[] {(byte) 0x9e, '2', '0', '6', '1', 0}, Arrays.copyOfRange(prg, 6, 12));
    int field = prg.length - 17;
    assertEquals(5, prg[field]);
    assertArrayEquals("HELLO".getBytes(), Arrays.copyOfRange(prg, field + 1, field + 6));
    for (int i = field + 6; i < prg.length; i++) {
      assertEquals((byte) 0xa0, prg[i], "padding");
    }
    // the stub (copied to $0334) must fit below the end of the cassette buffer at $03FC
    int stubLength = prg[0x0f] & 0xff; // operand of LDX #len at $080D
    assertEquals(0xa2, prg[0x0e] & 0xff, "LDX #");
    assertEquals(prg.length - 2 - 0x1a, stubLength, "everything after the copy loop is the stub");
    assertEquals(true, 0x0334 + stubLength <= 0x03fc);
  }

  @Test
  void mega65LoaderAttachesWithSysThenRuns(@TempDir Path tmp) throws IOException {
    byte[] prg = BootLoaders.mega65(Petscii.fromAscii("DEMO 1"), "My Disk.d81");
    int code = 0x2001 + 2 + 2 + 1 + 4 + 1 + 1 + 8 + 1 + 2;        // after the line and the end marker
    byte[] line = CbmTools.basic(tmp, "65", "0 sys" + code + ":run\"demo 1\"\n");
    assertArrayEquals(line, Arrays.copyOf(prg, line.length), "the BASIC line as petcat tokenizes it");
    int c = code - 0x2001 + 2;                                    // offset in the file
    assertArrayEquals(new byte[] {(byte) 0xa0, 0x21, (byte) 0xa9, 0x2e, (byte) 0x8d, 0x40, (byte) 0xd6},
        Arrays.copyOfRange(prg, c, c + 7), "LDY #>name, setname");
    assertArrayEquals(new byte[] {(byte) 0xa9, 0x40, (byte) 0x8d, 0x40, (byte) 0xd6},
        Arrays.copyOfRange(prg, c + 10, c + 15), "attach");
    int name = 0x2100 - 0x2001 + 2;                               // page aligned, as setname wants
    assertArrayEquals("mY dISK.D81\0".getBytes(), Arrays.copyOfRange(prg, name, prg.length),
        "the name as the START ethlet sends it (letters case swapped)");
  }

  @Test
  void rejectsUnusableNames() {
    assertThrows(IllegalArgumentException.class, () -> BootLoaders.c64(new byte[0]));
    assertThrows(IllegalArgumentException.class, () -> BootLoaders.c64(new byte[17]));
    assertThrows(IllegalArgumentException.class, () -> BootLoaders.mega65("A\"B".getBytes(), "X.D81"));
  }
}
