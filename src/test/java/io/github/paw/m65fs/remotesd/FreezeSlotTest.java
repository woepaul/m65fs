package io.github.paw.m65fs.remotesd;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.Test;

public class FreezeSlotTest {

  /** A region list entry as the hypervisor copies it out. */
  public static void region(ByteArrayOutputStream out, long base, int length, int banks, int prep) {
    out.write((int) base);
    out.write((int) (base >> 8));
    out.write((int) (base >> 16));
    out.write((int) (base >> 24));
    out.write(length);
    out.write(length >> 8);
    out.write(banks);
    out.write(prep);
  }

  /** The start of hyppo's freeze_mem_list, shortened. */
  static byte[] list() {
    var out = new ByteArrayOutputStream();
    region(out, 0xffd6000L, 0x0090, 0, 10);      // SD buffer and registers: 1 sector
    region(out, 0xffd3100L, 0x0300, 0, 2);       // palette 0: 2 sectors
    region(out, 0xffd3100L, 0x0300, 0, 4);       // palette 1: same addresses, 2 sectors
    region(out, 0x0000000L, 0x0000, 6, 0);       // chip RAM: 6 x 64 KB = 768 sectors
    region(out, 0xffd4000L, 0x1000, 0x80, 12);   // thumbnail: saved (8 sectors), not restored
    region(out, 0xff7e000L, 0x1000, 0, 0);
    region(out, 0xffffffffL, 0xffff, 0xff, 0xff);
    region(out, 0x7000000L, 0x10, 0, 0);         // after the end: ignored
    return out.toByteArray();
  }

  @Test
  void addressesMapToTheirPlaceAfterTheSavedSector() {
    var slot = FreezeSlot.parse(1000, list());
    assertEquals(6, slot.regions().size());
    assertEquals(512 + 0x10, slot.offsetOf(0xffd6010L));
    assertEquals(2 * 512 + 0x105, slot.offsetOf(0xffd3205L), "shared palette addresses: the first one");
    assertEquals(6 * 512 + 0x801, slot.offsetOf(0x801));
    assertEquals(6 * 512 + 0x5ffff, slot.offsetOf(0x5ffff));
    assertEquals(-1, slot.offsetOf(0x60000));
    assertEquals((6 + 768) * 512, slot.offsetOf(0xffd4000L));
    assertEquals((6 + 768 + 8) * 512 + 0x10, slot.offsetOf(0xff7e010L), "the thumbnail's bank bit 7 is no size");
    assertEquals(-1, slot.offsetOf(0xffd3610L), "not frozen: live");
    assertEquals(-1, slot.offsetOf(0x7000000L), "regions after the end of the list don't count");
  }

  @Test
  void runsStayInOneSectorOrInLiveMemory() {
    var slot = FreezeSlot.parse(1000, list());
    assertEquals(256, slot.run(0x800, 256));
    assertEquals(2, slot.run(0x7fe, 256), "the sector ends");
    assertEquals(0x10, slot.run(0xffd6080L, 256), "the region ends (0x90 bytes)");
    assertEquals(256, slot.run(0x60000, 256), "live");
    assertEquals(0x100, slot.run(0xffd3000L, 256), "live up to the palette");
  }
}
