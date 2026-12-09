package io.github.paw.m65fs.launch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class RomInfoTest {

  static byte[] rom(int at, String text) {
    byte[] b = new byte[RomInfo.SIZE];
    byte[] t = text.getBytes(StandardCharsets.ISO_8859_1);
    System.arraycopy(t, 0, b, at, t.length);
    return b;
  }

  @Test
  void kindsAndVersions() {
    assertEquals("MEGA65 920423", RomInfo.of(rom(0x16, "V920423")).name());
    assertEquals("C65 911008", RomInfo.of(rom(0x16, "V911008")).name());
    assertEquals("MEGA65 999422", RomInfo.of(rom(0x16, "V999422")).name(), "development ROMs: 99xxxx");
    var open = RomInfo.of(rom(0x10, "O24051220       "));
    assertEquals(RomInfo.Kind.OPEN_ROMS, open.kind());
    assertEquals("OpenROMs 240512", open.name());
    var unknown = RomInfo.of(rom(0x16, "V9x0423"));
    assertEquals(RomInfo.Kind.UNKNOWN, unknown.kind());
    assertNull(unknown.version());
    assertEquals("unknown ROM", unknown.name());
  }

  @Test
  void sizeAndChecksum() {
    var bdf = RomInfo.of(new byte[56083]);
    assertEquals(RomInfo.Kind.NOT_A_ROM, bdf.kind());
    assertEquals("not a ROM (56083 bytes, a ROM has 131072)", bdf.describe());
    byte[] a = rom(0x16, "V920157");
    byte[] b = rom(0x16, "V920157");
    b[0x1234] = 1;                                               // same version, other content
    assertEquals(RomInfo.of(a).name(), RomInfo.of(b).name());
    assertNotEquals(RomInfo.of(a).crc32(), RomInfo.of(b).crc32());
    assertEquals(String.format("MEGA65 920157   crc32 %08x", RomInfo.of(a).crc32()), RomInfo.of(a).describe());
  }

}
