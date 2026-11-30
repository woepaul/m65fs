package io.github.paw.m65fs.cbm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class PetsciiTextTest {

  @Test
  void everyByteRoundTripsInBothSets() throws Exception {
    byte[] all = new byte[256];
    for (int b = 0; b < 256; b++) {
      all[b] = (byte) b;
    }
    for (var set : Petscii.Charset.values()) {
      assertArrayEquals(all, PetsciiText.encode(PetsciiText.decode(all, set), set), set.toString());
    }
  }

  @Test
  void textInTheLowerCaseSet() throws Exception {
    byte[] petscii = {(byte) 0x93, (byte) 0xc8, 0x45, 0x4c, 0x4c, 0x4f, 0x0d, 0x31, 0x2f, 0x32, 0x0d};
    String text = PetsciiText.decode(petscii, Petscii.Charset.LOWER);
    assertEquals("{clr}Hello\n1/2\n", text);
    assertArrayEquals(petscii, PetsciiText.encode(text, Petscii.Charset.LOWER));
    assertArrayEquals(petscii, PetsciiText.encode("{CLR}Hello\r\n1/2\r\n", Petscii.Charset.LOWER));
    assertEquals("{clr}HELLO\n1/2\n", PetsciiText.decode(new byte[] {(byte) 0x93, 0x48, 0x45, 0x4c, 0x4c, 0x4f, 0x0d,
        0x31, 0x2f, 0x32, 0x0d}, Petscii.Charset.UPPER));
  }

  @Test
  void whatIsNotPetscii() {
    var e = assertThrows(PetsciiText.EncodingException.class,
        () -> PetsciiText.encode("fine\ncafé\n", Petscii.Charset.LOWER));
    assertEquals(2, e.line());
    assertThrows(PetsciiText.EncodingException.class, () -> PetsciiText.encode("{nosuch}", Petscii.Charset.LOWER));
    assertThrows(PetsciiText.EncodingException.class, () -> PetsciiText.encode("{clr\n}", Petscii.Charset.LOWER));
    assertThrows(PetsciiText.EncodingException.class, () -> PetsciiText.encode("♥", Petscii.Charset.LOWER));
  }
}
