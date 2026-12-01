package io.github.paw.m65fs.cbm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class PetsciiTextTest {

  @Test
  void capitalsAtTheSecondCodesAsATextConvertedFromAscii() throws Exception {
    // as m65:/TYPEME: capitals at $61-$7A (a case-swapping ASCII converter), small letters at $41-$5A
    byte[] text = {0x23, 0x20, 0x6d, 0x65, 0x67, 0x61, 0x36, 0x35, 0x20, 0x71, 0x55, 0x49, 0x43, 0x4b, 0x20,
        0x74, 0x49, 0x50, 0x53, 0x0d, (byte) 0xc1, 0x0d};  // "# MEGA65 Quick Tips", a stray $C1 "A"
    assertEquals("# MEGA65 Quick Tips\n{$c1}\n", PetsciiText.decode(text, Petscii.Charset.LOWER));
    assertArrayEquals(text, PetsciiText.encode(PetsciiText.decode(text, Petscii.Charset.LOWER),
        Petscii.Charset.LOWER, text));  // unchanged: the same bytes
    // new capitals in the file's form; without an original in the typed form
    assertArrayEquals(new byte[] {0x6e, 0x45, 0x57}, PetsciiText.encode("New", Petscii.Charset.LOWER, text));
    assertArrayEquals(new byte[] {(byte) 0xce, 0x45, 0x57}, PetsciiText.encode("New", Petscii.Charset.LOWER));
    // per glyph: capitals at $61-$7A, but the "─" lines at $C0 (and one at $60)
    byte[] mixed = {0x71, (byte) 0xc0, (byte) 0xc0, 0x60, 0x0d};
    assertEquals("Q──{$60}\n", PetsciiText.decode(mixed, Petscii.Charset.LOWER));
    assertArrayEquals(mixed, PetsciiText.encode("Q──{$60}\n", Petscii.Charset.LOWER, mixed));
    // a usual text (capitals at $C1-$DA) stays as it was
    byte[] usual = {(byte) 0xd1, 0x55, 0x49, 0x43, 0x4b, 0x20, 0x71};
    assertEquals("Quick {$71}", PetsciiText.decode(usual, Petscii.Charset.LOWER));
  }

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
