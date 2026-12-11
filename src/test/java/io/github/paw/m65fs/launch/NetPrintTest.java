package io.github.paw.m65fs.launch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class NetPrintTest {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
  }

  @ParameterizedTest
  @EnumSource(NetPrint.Driver.class)
  void theFrameHeaderAddressesThisComputerFromTheMega65(NetPrint.Driver driver) {
    byte[] code = NetPrint.program(driver, hex("74563cb173dc"), hex("fe800000000000005fba848dcdd40fab"),
        hex("e27a02ff86e4"), hex("fe80000000000000e07a02fffeff86e4"));
    int h = driver.frame - driver.load;
    assertEquals("74563cb173dc" + "e27a02ff86e4" + "86dd" + "60000000" + "0000" + "11ff"
            + "fe80000000000000e07a02fffeff86e4" + "fe800000000000005fba848dcdd40fab" + "119e" + "119f"
            + "00000000",
        HexFormat.of().formatHex(Arrays.copyOfRange(code, h, h + 62)));
    assertArrayEquals(NetPrint.MAGIC, Arrays.copyOfRange(code, h + 62, h + 66));
  }

  @Test
  void theMega65DriverCarriesTheCaptureVersionMark() {
    byte[] code = NetPrint.blob(NetPrint.Driver.MEGA65);
    int at = NetPrint.VERSION_MARK - NetPrint.Driver.MEGA65.load;
    assertTrue(NetPrint.canCapture(Arrays.copyOfRange(code, at, at + 4)));
    assertFalse(NetPrint.canCapture(new byte[4]));                   // an older driver: zeros there
    assertFalse(NetPrint.canCapture(new byte[] {'n', 'p', 1, 0}));
  }

  @Test
  void theC64DriverCanCaptureTooAndKeepsItsFlagInItsVariables() {
    var d = NetPrint.Driver.C64;
    byte[] code = NetPrint.blob(d);
    int at = d.versionMark - d.address;
    assertEquals(0x503fc, d.versionMark);
    assertTrue(NetPrint.canCapture(Arrays.copyOfRange(code, at, at + 4)));
    assertEquals(0x5052c, d.capture);                       // VARS + $2C in the window, after old_chrout
    assertEquals(NetPrint.VERSION_MARK, NetPrint.Driver.MEGA65.versionMark);
    assertEquals(NetPrint.CAPTURE, NetPrint.Driver.MEGA65.capture);
  }

  @Test
  void questionsGoOutFromPrinterVersion4() {
    assertTrue(NetPrint.canCapture(new byte[] {'n', 'p', 3, 0}));
    assertFalse(NetPrint.sendsQuestions(new byte[] {'n', 'p', 3, 0}));
    assertTrue(NetPrint.sendsQuestions(new byte[] {'n', 'p', 4, 0}));
    assertFalse(NetPrint.sendsQuestions(new byte[] {'x', 'p', 4, 0}));
    for (var d : NetPrint.Driver.values()) {         // the bundled printers are version 5
      byte[] b = NetPrint.blob(d);
      int at = d.versionMark - d.address;
      assertTrue(NetPrint.sendsQuestions(java.util.Arrays.copyOfRange(b, at, at + 4)), d.name());
      assertTrue(NetPrint.signals(java.util.Arrays.copyOfRange(b, at, at + 4)), d.name());
    }
    assertFalse(NetPrint.signals(new byte[] {'n', 'p', 4, 0}));
  }

  @Test
  void theSignalBytesAreWhereTheDriversKeepThem() {
    assertEquals(0x1e26, NetPrint.Driver.MEGA65.signal);  // netprint.a: VARS + $26
    assertEquals(0x50537, NetPrint.Driver.C64.signal);    // netprint64.a: VARS + $37, after old_save
  }

  @Test
  void theInstallRoutinesAreWhereTheResetCallsThem() {
    byte[] mega65 = NetPrint.blob(NetPrint.Driver.MEGA65);  // NETPRINT_INSTALL = $1A04
    assertEquals(0x4c, mega65[0] & 0xff);
    assertEquals(0x1a04, (mega65[1] & 0xff) | (mega65[2] & 0xff) << 8);
    byte[] c64 = NetPrint.blob(NetPrint.Driver.C64);  // NETPRINT64_INSTALL = $4000: JMP install
    assertEquals(0x4c, c64[0] & 0xff);
    assertEquals(0x4c, c64[3] & 0xff);                // $4003: JMP dispatch (the stub calls it)
  }

  @Test
  void eachModeHasItsDriver() {
    assertEquals(NetPrint.Driver.C64, NetPrint.Driver.of(MachineMode.C64));
    assertEquals(NetPrint.Driver.MEGA65, NetPrint.Driver.of(MachineMode.MEGA65));
    assertEquals(0x50000, NetPrint.Driver.C64.address);  // beyond the C64's 64 KB, not in the DOS's bank 1
  }
}
