package io.github.paw.m65fs.launch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

class NetPrintTest {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
  }

  @Test
  void theFrameHeaderAddressesThisComputerFromTheMega65() {
    byte[] prg = NetPrint.program(hex("74563cb173dc"), hex("fe800000000000005fba848dcdd40fab"),
        hex("e27a02ff86e4"), hex("fe80000000000000e07a02fffeff86e4"));
    assertEquals(NetPrint.LOAD, (prg[0] & 0xff) | (prg[1] & 0xff) << 8);
    int h = NetPrint.FRAME - NetPrint.LOAD + 2;
    assertEquals("74563cb173dc" + "e27a02ff86e4" + "86dd" + "60000000" + "0000" + "11ff"
            + "fe80000000000000e07a02fffeff86e4" + "fe800000000000005fba848dcdd40fab" + "119e" + "119f"
            + "00000000",
        HexFormat.of().formatHex(Arrays.copyOfRange(prg, h, h + 62)));
    assertArrayEquals(NetPrint.MAGIC, Arrays.copyOfRange(prg, h + 62, h + 66));
  }

  @Test
  void theInstallRoutineIsWhereTheStartEthletCallsIt() {
    byte[] prg = NetPrint.blob();
    assertEquals(0x4c, prg[2] & 0xff);  // JMP install
    assertEquals(0x1a04, (prg[3] & 0xff) | (prg[4] & 0xff) << 8);
  }
}
