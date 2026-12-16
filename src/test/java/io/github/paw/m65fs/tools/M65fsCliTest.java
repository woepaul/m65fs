package io.github.paw.m65fs.tools;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.paw.m65fs.cbm.BasicLister;
import io.github.paw.m65fs.cbm.Petscii;
import io.github.paw.m65fs.fat32.FatImages;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The m65.* tools on an SD card image (M65_IMAGE). */
class M65fsCliTest {

  @TempDir Path tmp;
  FatImages.Image img;
  final ByteArrayOutputStream out = new ByteArrayOutputStream();
  final ByteArrayOutputStream err = new ByteArrayOutputStream();

  @BeforeEach
  void image() throws IOException {
    img = FatImages.partitioned(Files.createDirectories(tmp.resolve("img")), 64);
  }

  /** {@code m65(cmd, args...)} as if {@code m65.cmd args...} was run. */
  int m65(String... args) {
    out.reset();
    err.reset();
    return M65fs.run(args, Map.of("M65_IMAGE", img.file().toString()), new PrintStream(out), new PrintStream(err));
  }

  String out() {
    return out.toString();
  }

  static byte[] bytes(int n, long seed) {
    byte[] b = new byte[n];
    new Random(seed).nextBytes(b);
    return b;
  }

  /** A local tree with a nested directory, a name with spaces and an empty directory. */
  Path localTree() throws IOException {
    Path game = tmp.resolve("local/My Game");
    Files.createDirectories(game.resolve("disks/extra"));
    Files.createDirectories(game.resolve("empty"));
    Files.write(game.resolve("readme.txt"), "hello mega65\n".getBytes());
    Files.write(game.resolve("disks/Disk 1.d81"), bytes(819_200, 1));
    Files.write(game.resolve("disks/extra/bonus.prg"), bytes(5000, 2));
    Files.setLastModifiedTime(game.resolve("readme.txt"), FileTime.from(Instant.parse("2024-05-06T07:08:10Z")));
    return game;
  }

  static List<String> tree(Path root) throws IOException {
    try (Stream<Path> s = Files.walk(root)) {
      return s.map(p -> root.relativize(p).toString() + (Files.isDirectory(p) ? "/" : "")).sorted().toList();
    }
  }

  static void assertSameTree(Path a, Path b) throws IOException {
    assertEquals(tree(a), tree(b));
    try (Stream<Path> s = Files.walk(a)) {
      for (Path p : s.filter(Files::isRegularFile).toList()) {
        assertArrayEquals(Files.readAllBytes(p), Files.readAllBytes(b.resolve(a.relativize(p).toString())), p.toString());
      }
    }
  }

  @Test
  void cpCopiesTreesInAndOutLikeCp() throws IOException {
    Path game = localTree();
    assertEquals(1, m65("cp", game.toString(), "m65:/"), "directories need -r");
    assertTrue(err.toString().contains("m65.cp: -r not specified; omitting directory"), err.toString());

    assertEquals(0, m65("cp", "-rp", game.toString(), "m65:/"), err.toString());
    assertEquals(0, m65("ls", "-R", "m65:/My Game"));
    assertTrue(out().startsWith("m65:/My Game:\ndisks\nempty\nreadme.txt\n\nm65:/My Game/disks:\nDisk 1.d81\nextra\n"), out());
    assertEquals(0, m65("cat", "m65:/my game/README.TXT"));
    assertEquals("hello mega65\n", out());

    // out: into an existing directory -> back/My Game (the name as stored)
    Path back = Files.createDirectories(tmp.resolve("back"));
    assertEquals(0, m65("cp", "-rp", "m65:/my game", back.toString()), err.toString());
    assertSameTree(game, back.resolve("My Game"));
    assertEquals(Files.getLastModifiedTime(game.resolve("readme.txt")).toMillis() / 2000,
        Files.getLastModifiedTime(back.resolve("My Game/readme.txt")).toMillis() / 2000, "-p keeps times");

    // out to a new name: the directory itself becomes the target
    assertEquals(0, m65("cp", "-R", "m65:/My Game/disks", tmp.resolve("disks-copy").toString()));
    assertSameTree(game.resolve("disks"), tmp.resolve("disks-copy"));
    img.fsck();
  }

  @Test
  void aPcHardDiskImageOnTheCardIsUsedInPlace() throws IOException {
    var dos = FatImages.dosDisk(Files.createDirectories(tmp.resolve("dos")), "hdd.img", 16, 512);
    dos.put("@ECHO OFF\r\n".getBytes(), "/AUTOEXEC.BAT");
    assertEquals(0, m65("mkdir", "m65:/z486"));
    assertEquals(0, m65("cp", dos.file().toString(), "m65:/z486/hdd.img"), err.toString());
    String hdd = "m65:/z486/hdd.img:";

    assertEquals(0, m65("ls", hdd + "/"), err.toString());
    assertEquals("AUTOEXEC.BAT\n", out());
    Path big = Files.write(tmp.resolve("big.bin"), bytes(150_000, 3));
    assertEquals(0, m65("mkdir", hdd + "/Games and more"), err.toString());
    assertEquals(0, m65("cp", big.toString(), hdd + "/Games and more/"), err.toString());
    assertEquals(0, m65("touch", hdd + "/Games and more/disk.d81"), err.toString());   // an empty D81...
    assertEquals(0, m65("cp", big.toString(), hdd + "/Games and more/disk.d81:/data"), err.toString());
    assertEquals(0, m65("ls", hdd + "/Games and more/disk.d81:/"), err.toString());     // ...inside the image
    assertEquals("data\n", out());
    assertEquals(0, m65("__complete", "m65.ls " + hdd + "/AUTO", " \t\n"));          // Tab completion
    assertEquals("words\n" + hdd + "/AUTOEXEC.BAT\n", out());
    assertEquals(0, m65("__complete", "m65.cat " + hdd + "/Games\\ and\\ more/disk.d81:/d", " \t\n"));
    assertEquals("words\n" + hdd + "/Games\\ and\\ more/disk.d81:/data\n", out());
    assertEquals(0, m65("ls", "-l", "m65:/z486/"));
    assertTrue(out().contains(Long.toString(16L << 20)), "the image keeps its size: " + out());

    Path back = tmp.resolve("back.bin");
    assertEquals(0, m65("cp", hdd + "/games and more/BIG.BIN", back.toString()), err.toString());
    assertArrayEquals(Files.readAllBytes(big), Files.readAllBytes(back));
    assertEquals(1, m65("ls", "m65:/z486/nothere.img:/"));
    assertTrue(err.toString().contains("No such file"), err.toString());

    // images in the image: a PC floppy (FAT12) and, inside that "insanity", another hard disk image
    var floppy = FatImages.floppy(Files.createDirectories(tmp.resolve("fd")), "disk1.img", 1440);
    var inner = FatImages.bareFat16(tmp.resolve("fd"), "inner.img", 4);
    assertEquals(0, m65("cp", floppy.file().toString(), hdd + "/disk1.img"), err.toString());
    assertEquals(0, m65("mkdir", hdd + "/disk1.img:/Norton Commander"), err.toString());
    assertEquals(0, m65("cp", big.toString(), hdd + "/disk1.img:/Norton Commander/nc.exe"), err.toString());
    assertEquals(0, m65("cp", inner.file().toString(), hdd + "/Games and more/inner.img"), err.toString());
    assertEquals(0, m65("cp", big.toString(), hdd + "/Games and more/inner.img:/deep.bin"), err.toString());
    assertEquals(0, m65("ls", hdd + "/Games and more/inner.img:/"), err.toString());
    assertEquals("DEEP.BIN\n", out().toUpperCase());
    Path fdBack = tmp.resolve("fd-back.img");
    Path innerBack = tmp.resolve("inner-back.img");
    assertEquals(0, m65("cp", hdd + "/disk1.img", fdBack.toString()), err.toString());
    assertEquals(0, m65("cp", hdd + "/Games and more/inner.img", innerBack.toString()), err.toString());
    var fdCheck = new FatImages.Image(fdBack, fdBack.toString());
    fdCheck.fsck();
    assertArrayEquals(Files.readAllBytes(big), fdCheck.get("/Norton Commander/nc.exe"));
    var innerCheck = new FatImages.Image(innerBack, innerBack.toString());
    innerCheck.fsck();
    assertArrayEquals(Files.readAllBytes(big), innerCheck.get("/deep.bin"));

    // m65.df: the hard disk image, the floppy in it, a folder in it, a folder on the card
    assertEquals(0, m65("df", "m65:/z486/hdd.img", hdd + "/disk1.img", hdd + "/Games and more", "m65:/z486/"),
        err.toString());
    var df = out().lines().toList();
    assertEquals(5, df.size(), String.join("\n", df));
    assertTrue(df.get(0).startsWith("Volume"), df.get(0));
    assertTrue(df.get(1).contains("fat16") && df.get(1).endsWith("m65:/z486/hdd.img"), df.get(1));
    assertTrue(df.get(2).contains("fat12") && df.get(2).contains(" K "), df.get(2));
    assertTrue(df.get(3).contains("fat16"), df.get(3));
    assertTrue(df.get(4).contains("fat32"), df.get(4));

    // the image as the card holds it now, checked by mtools and fsck.fat
    assertEquals(0, m65("cp", "m65:/z486/hdd.img", dos.file().toString()), err.toString());
    dos.fsck();
    img.fsck();
    assertArrayEquals(Files.readAllBytes(big), dos.get("/Games and more/big.bin"));
  }

  @Test
  void pcNamesBecomeCbmNamesInImages() throws IOException {
    assertEquals(0, m65("touch", "m65:/demo.d81"));
    Path dir = Files.createDirectories(tmp.resolve("archive"));
    List<String> sources = new java.util.ArrayList<>();
    for (String n : List.of("Sample Tool (1984)(Some Author).prg",
        "Sample Tool - Part Two (1984)(Some Author).prg",
        "Sample Tool - Variant (1984)(Some Author)(it)[v2].prg",
        "Demo (1985)(Firm).prg", "Demo (1985)(Firm)[v2].prg", "read_me.seq", "Käse.txt")) {
      sources.add(Files.writeString(dir.resolve(n), n).toString());
    }
    sources.add("m65:/demo.d81:/");
    sources.addFirst("cp");
    assertEquals(0, m65(sources.toArray(String[]::new)), err.toString());
    assertEquals(0, m65("ls", "-l", "m65:/demo.d81:/"));
    assertEquals(List.of("demo (1985)(fi#2 PRG", "demo (1985)(firm PRG", "k-se.txt PRG", "read←me SEQ",
        "sample tool (198 PRG", "sample tool - pa PRG", "sample tool - va PRG"),             // sorted by ls
        out().lines().map(l -> l.replaceFirst("^- +\\d+ +\\d+  (\\S+) +(.*)$", "$2 $1")).toList());
  }

  @Test
  void cpGoesOnAfterAFailedFile() throws IOException {
    assertEquals(0, m65("touch", "m65:/x.d64"));
    Path ok = Files.writeString(tmp.resolve("ok.prg"), "ok");
    Path bad = Files.writeString(tmp.resolve("bad.prg"), "bad");
    // three files into a named target in the image? no: into a full directory is hard to set up,
    // so a target name that's too long fails for one file while the others are copied
    assertEquals(1, m65("cp", bad.toString(), "m65:/x.d64:/a name that is much too long"));
    assertEquals(0, m65("cp", ok.toString(), bad.toString(), "m65:/x.d64:/"));
    assertEquals(0, m65("ls", "m65:/x.d64:/"));
    assertEquals("bad\nok\n", out());
  }

  @Test
  void lsListsEntriesWithABrokenChain() throws IOException {
    Path d64 = tmp.resolve("scene.d64");
    assertEquals(0, m65("touch", d64.toString()));
    Path f = Files.writeString(tmp.resolve("f.prg"), "data");
    assertEquals(0, m65("cp", f.toString(), d64 + ":/intact"));
    assertEquals(0, m65("cp", f.toString(), d64 + ":/separator"));
    byte[] b = Files.readAllBytes(d64);
    int second = (357 + 1) * 256 + 32;                    // 18/1, the second entry
    b[second + 3] = 99;                                   // its chain starts at the invalid track 99
    Files.write(d64, b);
    out();
    assertEquals(1, m65("ls", "-l", d64 + ":/"));         // listed anyway, as c1541 does; status 1
    assertEquals("-          4     1  PRG   intact\n-          ?     1  PRG   separator\n", out());
    assertTrue(err.toString().contains("separator: broken sector chain"), err.toString());
  }

  @Test
  void cpBasicTokenizesText() throws Exception {
    Path text = Files.writeString(tmp.resolve("my.txt"), "10 PRINT \"HELLO\"\n20 GOTO 10\n");
    byte[] expected = io.github.paw.m65fs.cbm.BasicTokenizer.tokenize(Files.readString(text),
        io.github.paw.m65fs.cbm.BasicLister.Dialect.BASIC_2, io.github.paw.m65fs.cbm.Petscii.Charset.UPPER);
    assertEquals(0x01, expected[0]);                      // $0801: C64
    assertEquals(0x08, expected[1]);
    assertEquals(0, m65("touch", "m65:/x.d81"));
    assertEquals(0, m65("cp", "--basic=2", text.toString(), "m65:/x.d81:/my.prg"));  // in an image: .prg goes
    assertEquals(0, m65("ls", "-l", "m65:/x.d81:/"));
    assertTrue(out().contains("PRG   my\n"), out());
    assertEquals(0, m65("cat", "-b", "m65:/x.d81:/my"));
    assertEquals("10 PRINT \"HELLO\"\n20 GOTO 10\n", out());
    assertEquals(0, m65("cp", "--basic=2", text.toString(), "m65:/my.prg"));          // on the card: named as given
    Path back = tmp.resolve("back.prg");
    assertEquals(0, m65("cp", "m65:/my.prg", back.toString()));
    assertArrayEquals(expected, Files.readAllBytes(back));
    Path local = tmp.resolve("local.prg");
    assertEquals(0, m65("cp", "--basic=65", text.toString(), local.toString()));      // locally, BASIC 65 at $2001
    assertEquals(0x20, Files.readAllBytes(local)[1]);
    // standard input
    out.reset();
    err.reset();
    assertEquals(0, M65fs.run(new String[] {"cp", "--basic=2", "-", "m65:/x.d81:/piped"}, Map.of("M65_IMAGE",
        img.file().toString()), new java.io.ByteArrayInputStream(Files.readAllBytes(text)), new PrintStream(out),
        new PrintStream(err)), err.toString());
    assertEquals(0, m65("cat", "-b", "m65:/x.d81:/piped"));
    assertEquals("10 PRINT \"HELLO\"\n20 GOTO 10\n", out());
    // a syntax error writes nothing
    Path bad = Files.writeString(tmp.resolve("bad.txt"), "10 PRINT\nPRINT\n");
    assertEquals(1, m65("cp", "--basic=2", bad.toString(), "m65:/x.d81:/bad"));
    assertTrue(err.toString().contains("line 2"), err.toString());
    assertEquals(1, m65("stat", "m65:/x.d81:/bad"));
    // no guessing: --basic needs its dialect; no directories
    assertEquals(1, m65("cp", "--basic", text.toString(), "m65:/x.d81:/y"));
    assertEquals(1, m65("cp", "--basic=3", text.toString(), "m65:/x.d81:/y"));
    assertEquals(1, m65("cp", "--lower", text.toString(), "m65:/x.d81:/y"));
  }

  @Test
  void plainPathsAreLocalInEveryTool() throws IOException {
    Path dir = Files.createDirectories(tmp.resolve("here"));
    Files.writeString(dir.resolve("note.txt"), "local");
    assertEquals(0, m65("ls", dir.toString()));                                  // this computer, not the card
    assertEquals("note.txt\n", out());
    assertEquals(0, m65("cat", dir.resolve("note.txt").toString()));
    assertEquals("local", out());
    assertEquals(0, m65("stat", dir.resolve("note.txt").toString()));
    assertTrue(out().contains("Size: 5"), out());
    assertEquals(0, m65("mkdir", dir.resolve("sub").toString()));
    assertTrue(Files.isDirectory(dir.resolve("sub")));
    assertEquals(0, m65("rm", "-r", dir.resolve("sub").toString()));
    assertFalse(Files.exists(dir.resolve("sub")));
    Path image = dir.resolve("vmm 1a.d64");                                      // the case that started it
    assertEquals(0, m65("touch", image.toString()));
    assertEquals(0, m65("cp", dir.resolve("note.txt").toString(), image + ":/note_s"));
    assertEquals(0, m65("ls", image + ":/"));
    assertEquals("note\n", out());
    assertEquals(0, m65("ls"));                                                  // alone: the card
    assertEquals(1, m65("cd", "/GAMES"));                                        // cd: plain means the card
    assertTrue(err.toString().contains("image file has no working directory"), err.toString());
    assertEquals(1, m65("mount", "nope.d81"));                                  // local: copied first
    assertTrue(err.toString().contains("'nope.d81': No such file (an image on the card: m65:/DIR/IMAGE)"),
        err.toString());
  }

  @Test
  void diskImagesWithTheColonSyntax() throws IOException {
    assertEquals(0, m65("touch", "m65:/GAMES.D81"));
    Path notes = Files.writeString(tmp.resolve("notes.txt"), "HELLO\r");
    Path prg = Files.write(tmp.resolve("game.prg"), new byte[] {1, 8, 0, 0});
    assertEquals(0, m65("cp", notes.toString(), "m65:/GAMES.D81:/notes_s"));   // _s: a SEQ file "notes"
    assertEquals(0, m65("cp", prg.toString(), "m65:/GAMES.D81:/"));             // into the image's directory:
    assertEquals(0, m65("ls", "m65:/GAMES.D81:/"));                             // game.prg becomes the PRG "game"
    assertEquals("game\nnotes\n", out());           // sorted, as on the card
    assertEquals(0, m65("ls", "-l", "m65:/GAMES.D81:/notes"));
    assertTrue(out().matches("- +6 +1  SEQ +m65:/GAMES.D81:/notes\\n"), out());
    assertEquals(0, m65("cat", "-p", "m65:/GAMES.D81:/notes"));
    assertEquals("hello\n", out());                                             // ASCII capitals are PETSCII lower case
    assertEquals(0, m65("stat", "m65:/GAMES.D81:/game"));
    assertTrue(out().contains("Disk: D81 \"new disk\"") && out().contains("Type: PRG") && out().contains("Size: 4"), out());

    assertEquals(0, m65("mv", "m65:/GAMES.D81:/game", "m65:/GAMES.D81:/play"));     // rename inside the image
    assertEquals(0, m65("ls", "m65:/GAMES.D81:/*"));                            // wildcards inside images
    assertEquals("m65:/GAMES.D81:/notes\nm65:/GAMES.D81:/play\n", out());
    Path back = Files.createDirectories(tmp.resolve("back"));
    assertEquals(0, m65("cp", "m65:/GAMES.D81:/*", back.toString()));           // out of the image
    assertEquals("HELLO\r", Files.readString(back.resolve("notes")));
    assertEquals(0, m65("rm", "m65:/GAMES.D81:/notes"));
    assertEquals(0, m65("ls", "m65:/GAMES.D81:"));
    assertEquals("play\n", out());

    assertEquals(0, m65("mkdir", "m65:/GAMES.D81:/tools"));                     // a D81 subdirectory
    assertEquals(0, m65("cp", notes.toString(), "m65:/GAMES.D81:/tools/notes_s"));
    assertEquals(0, m65("ls", "m65:/GAMES.D81:/tools"));
    assertEquals("notes\n", out());
    assertEquals(0, m65("rm", "-r", "m65:/GAMES.D81:/tools"));
    assertEquals(0, m65("mkdir", "-s", "130", "m65:/GAMES.D81:/small"));         // 130 blocks: 4 tracks
    assertEquals(0, m65("stat", "m65:/GAMES.D81:/small"));
    assertTrue(out().contains("Blocks: 160"), out());
    assertEquals(1, m65("mkdir", "-s", "200", "m65:/plain"));                   // only in D81 images
    assertEquals(1, m65("cp", notes.toString(), "m65:/GAMES.D81:/my_notes"));   // _ only as type suffix
    assertTrue(err.toString().contains("'_' can't be part of a CBM name"), err.toString());
    assertEquals(1, m65("ls", "m65:/NOSUCH.D81:/"));
    assertTrue(err.toString().contains("No such file"), err.toString());
  }

  @Test
  void petDiskImages() throws IOException {
    assertEquals(0, m65("touch", "m65:/PET.D80", "m65:/PET.D82"));
    Path notes = Files.writeString(tmp.resolve("pet.txt"), "x");
    assertEquals(0, m65("cp", notes.toString(), "m65:/PET.D80:/notes_s"));
    assertEquals(0, m65("cp", notes.toString(), "m65:/PET.D82:/"));
    assertEquals(0, m65("ls", "-l", "m65:/PET.D80:/notes"));
    assertTrue(out().contains("SEQ"), out());
    assertEquals(0, m65("ls", "m65:/PET.D82:/"));
    assertEquals("pet.txt\n", out());
    assertEquals(1, m65("mkdir", "m65:/PET.D80:/dir"));                          // no subdirectories
  }

  @Test
  void localDiskImages() throws IOException {
    Path image = tmp.resolve("local.d64");
    assertEquals(0, m65("touch", image.toString()));
    Path notes = Files.writeString(tmp.resolve("n.txt"), "x");
    assertEquals(0, m65("cp", notes.toString(), image + ":/readme_s"));
    assertEquals(0, m65("cp", image + ":/readme", tmp.resolve("out.txt").toString()));
    assertEquals("x", Files.readString(tmp.resolve("out.txt")));
    assertEquals(0, m65("touch", image + ":/empty"));
    assertEquals(0, m65("cp", image + ":/*", "m65:/"));                         // local image -> card
    assertEquals(0, m65("ls", "m65:/"));
    assertTrue(out().contains("readme\n") && out().contains("empty\n"), out());
  }

  @Test
  void diskHeaderInTheTools() throws IOException {
    assertEquals(0, m65("touch", "-n", "games", "-i", "g1", "m65:/games.d81"));
    assertEquals(0, m65("cat", "m65:/games.d81:/__HEADER__"));
    assertEquals("games\ng1\n3d\n", out());
    assertEquals(0, m65("ls", "m65:/games.d81:/"));
    assertEquals("", out());                                             // not listed: cp -r doesn't copy it
    assertEquals(0, m65("stat", "m65:/games.d81:/__HEADER__"));
    assertTrue(out().contains("Type: disk header"), out());
    Path text = Files.writeString(tmp.resolve("header.txt"), "demos\nd2\n3d\n");
    assertEquals(0, m65("cp", text.toString(), "m65:/games.d81:/__HEADER__"));  // on the card
    assertEquals(0, m65("cat", "m65:/games.d81:/__HEADER__"));
    assertEquals("demos\nd2\n3d\n", out());
    Path local = tmp.resolve("local.d64");
    assertEquals(0, m65("touch", local.toString()));
    assertEquals(0, m65("cp", "m65:/games.d81:/__HEADER__", local + ":/__HEADER__"));  // between images
    assertEquals(0, m65("cat", local + ":/__HEADER__"));
    assertEquals("demos\nd2\n3d\n", out());
    Files.writeString(text, "two\nlines\n");
    assertEquals(1, m65("cp", text.toString(), local + ":/__HEADER__"));
    assertTrue(err.toString().contains("Three lines expected"), err.toString());
  }

  @Test
  void dfShowsDiskImages() throws IOException {
    assertEquals(0, m65("touch", "-n", "community disk 1", "-i", "20", "m65:/a.d64"));
    assertEquals(0, m65("touch", "-n", "my games", "-i", "mg", "m65:/b.d81"));
    Path local = tmp.resolve("c.d82");
    assertEquals(0, m65("touch", local.toString()));
    assertEquals(0, m65("df", "m65:/*.d*", local.toString()));
    assertEquals("""
        community disk 1  | 20 | 2a      664 blocks free   m65:/a.d64
        my games          | mg | 3d     3160 blocks free   m65:/b.d81
        new disk          | 00 | 2c     4133 blocks free   %s
        """.formatted(local), out());  // lined up: a disk name has at most 16 characters
    assertEquals(0, m65("ls", "--dir-like", "m65:/b.d81:/"));  // as DIR: header on top, blocks free below
    assertEquals("my games          | mg | 3d\n3160 blocks free\n", out());
    assertEquals(0, m65("ls", "--dir-like", "m65:/"));  // on the card: nothing extra
    assertTrue(!out().contains("blocks free"));
    assertEquals(1, m65("df", "m65:/nope.d64"));
    assertTrue(err.toString().contains("nope.d64: No such file or directory"), err.toString());
    assertEquals(1, m65("df", "--contiguous", "m65:/a.d64"));
  }

  @Test
  void colourCodesAsColours() throws IOException {
    String red = "\u001b[38;2;104;55;43m";
    // a disk name with a colour code (red: U+E01C in names) and a file with one
    assertEquals(0, m65("touch", "-n", "\ue01cred disk", "-i", "r1", "m65:/r.d64"));
    assertEquals(0, m65("touch", "m65:/plain.d64"));
    assertEquals(0, m65("df", "--color", "m65:/r.d64", "m65:/plain.d64"));
    assertEquals(red + "red disk\u001b[0m          | r1 | 2a      664 blocks free   m65:/r.d64\n"
        + "new disk          | 00 | 2a      664 blocks free   m65:/plain.d64\n", out());  // lined up
    assertEquals(0, m65("df", "--no-color", "m65:/r.d64"));
    assertEquals("\ue01cred disk" + " ".repeat(7) + "  | r1 | 2a      664 blocks free   m65:/r.d64\n", out());  // name form
    Path note = Files.writeString(tmp.resolve("note"), "x");
    assertEquals(0, m65("cp", note.toString(), "m65:/r.d64:/\ue01cnote"));
    assertEquals(0, m65("ls", "--color", "m65:/r.d64:/"));
    assertEquals(red + "note\u001b[0m\n", out());
    assertEquals(0, m65("ls", "m65:/r.d64:/"));  // not a terminal: no colours
    assertEquals("\ue01cnote\n", out());
  }

  @Test
  void runSaysWhatItTakes() throws IOException {
    // the program is a file on this computer; --mount only gives it a data disk
    assertEquals(1, m65("run", "--mount", "m65:/c128/d71/sierpinski.d71", "sierpinski"));
    assertTrue(err.toString().contains("'sierpinski': No such file on this computer: m65.run loads a program from this"
        + " computer; a program in a D81 on the card: m65.run m65:/DIR/IMAGE.D81:/PROGRAM"), err.toString());
    err.reset();
    assertEquals(1, m65("run", "--mount", tmp.resolve("nope.d71").toString(), "x.prg"));  // a local image: copied first
    assertTrue(err.toString().contains("nope.d71': No such file (an image on the card: --mount m65:/DIR/IMAGE)"),
        err.toString());
    err.reset();
    err.reset();
    assertEquals(1, m65("run", "--mirror", "m65:/GAME.D81"));
    assertTrue(err.toString().contains("'--mirror' doesn't work with a disk image"), err.toString());
    err.reset();
    assertEquals(1, m65("run", "--mount", "m65:/DATA.D81", "m65:/GAME.D81:/intro"));
    assertTrue(err.toString().contains("'--mount' doesn't work with a disk image"), err.toString());
    err.reset();
    for (String[] old : new String[][] {{"boot", "game.d81"}, {"boot", "-n", "game.d81"}}) {
      assertEquals(1, m65(old));
      assertTrue(err.toString().contains("a disk is started with m65.run game.d81"), err.toString());
      err.reset();
    }
    assertEquals(1, m65("flash", "some.cor", "0"));
    assertTrue(err.toString().contains("slot 0 is the factory core"), err.toString());
    err.reset();
    assertEquals(1, m65("run", "m65:/GAME.PRG"));
    assertTrue(err.toString().contains("'m65:/GAME.PRG' is on the card"), err.toString());
    err.reset();
    Path broken = Files.write(tmp.resolve("broken.prg"), new byte[] {0x01, 0x1c, 0x10, 0x1c, 0x0a, 0x00, 0x41});
    assertEquals(1, m65("run", broken.toString()));  // a C128 program is moved to $2001 as LOAD does; this is none
    assertTrue(err.toString().contains("loads at $1C01 but is no BASIC program"), err.toString());
    err.reset();
    Path code = Files.write(tmp.resolve("code.prg"), new byte[] {0x00, (byte) 0xc0, 0x60});
    assertEquals(1, m65("run", code.toString()));
    assertTrue(err.toString().contains("loads at $C000: m65.run starts BASIC programs"), err.toString());
    assertTrue(err.toString().contains("machine code: --jump ADDRESS"), err.toString());
  }

  @Test
  void runWithoutResetRefusesWhatOnlyTheResetDoes() throws IOException {
    Path prg = Files.write(tmp.resolve("p.prg"), new byte[] {0x01, 0x20, 0x00, 0x00});
    for (String[] args : new String[][] {
        {"run", "--pal", prg.toString()},
        {"run", "--mode", "mega65", "--jump", "2001", prg.toString()}}) {
      assertEquals(1, m65(args));
      assertTrue(err.toString().contains("needs a reset: m65.run --reset ..."), String.join(" ", args) + ": " + err);
      err.reset();
    }
    assertEquals(1, m65("run", "--reset", "--bogus", "m65:/GAME.D81"));   // --reset is a disk run's option too
    assertTrue(err.toString().contains("'--bogus' doesn't work with a disk image (only --reset and --mode do)"),
        err.toString());
  }

  @Test
  void catListsBasicPrograms() throws IOException {
    byte[] prg;
    try (var in = getClass().getResourceAsStream("/io/github/paw/m65fs/cbm/basic65.prg")) {
      prg = in.readAllBytes();
    }
    Path local = Files.write(tmp.resolve("basic65.prg"), prg);
    assertEquals(0, m65("cp", local.toString(), "m65:/PROG"));
    assertEquals(0, m65("cat", "-b", "m65:/PROG"));
    assertEquals("10 FAST:PRINT LOG10(100)", out().lines().findFirst().orElseThrow());
    assertEquals(0, m65("cat", "-bp", "m65:/PROG"));                   // lower/upper case set
    assertEquals("10 fast:print log10(100)", out().lines().findFirst().orElseThrow());
    assertEquals(0, m65("cat", "--basic=2", "m65:/PROG"));             // forced: BASIC 2 doesn't know the prefixes
    // BASIC 2 has no $FE/$CE prefixes: they show as characters, the rest is still listed
    assertTrue(out().startsWith("10 ") && out().contains(":PRINT ") && out().contains("(100)"), out());
    Files.write(tmp.resolve("code.prg"), new byte[] {0x00, (byte) 0xc0, (byte) 0x60});
    assertEquals(0, m65("cp", tmp.resolve("code.prg").toString(), "m65:/CODE"));
    assertEquals(1, m65("cat", "-b", "m65:/CODE"));
    assertTrue(err.toString().contains("load address $c000 is no BASIC start"), err.toString());
  }

  @Test
  void touchCreatesEmptyDiskImages() throws IOException {
    assertEquals(0, m65("touch", "m65:/new.d81", "m65:/notes.txt"));
    assertEquals(0, m65("stat", "m65:/new.d81"));
    assertTrue(out().contains("Size: 819200"), out());
    assertEquals(0, m65("stat", "m65:/notes.txt"));
    assertTrue(out().contains("Size: 0"), out());

    assertEquals(0, m65("touch", "-n", "games", "-i", "g1", "m65:/games.d64"));
    assertEquals(0, m65("cat", "m65:/games.d64"));
    byte[] image = out.toByteArray();
    assertEquals(174_848, image.length);
    int header = (21 * 17) * 256; // 18/0
    assertEquals("GAMES", new String(image, header + 0x90, 5, java.nio.charset.StandardCharsets.US_ASCII));
    assertEquals("G1", new String(image, header + 0xa2, 2, java.nio.charset.StandardCharsets.US_ASCII));

    Path local = tmp.resolve("local.d71");
    assertEquals(0, m65("touch", local.toString()));
    assertEquals(349_696, Files.size(local));
    Files.setLastModifiedTime(local, FileTime.from(Instant.parse("2020-01-01T00:00:00Z")));
    assertEquals(0, m65("touch", local.toString()));                // existing: only the time, never reformatted
    assertEquals(349_696, Files.size(local));
    assertTrue(Files.getLastModifiedTime(local).toInstant().isAfter(Instant.parse("2025-01-01T00:00:00Z")));

    assertEquals(1, m65("touch", "-n", "a name that is far too long", "m65:/x.d81"));
    assertEquals(1, m65("touch", "-i", "xyz", "m65:/x.d81"));
  }

  @Test
  void catPetscii() throws IOException {
    Path f = tmp.resolve("TYPEME");
    Files.write(f, new byte[] {(byte) 0xd4, 'H', 'I', 'S', ' ', 'F', 'I', 'L', 'E', 0x0d, 0x5c, '1', 0x0d});
    assertEquals(0, m65("cp", f.toString(), "m65:/TYPEME"));
    assertEquals(0, m65("cat", "--petscii=lower", "m65:/TYPEME"));
    assertEquals("This file\n£1\n", out());
    assertEquals(0, m65("cat", "-p", "m65:/TYPEME"));
    assertEquals("This file\n£1\n", out());
    assertEquals(0, m65("cat", "-P", "m65:/TYPEME"));              // upper case/graphics: $D4 is a graphic
    assertEquals("\uD83E\uDF70HIS FILE\n£1\n", out());
    assertEquals(1, m65("cat", "--petscii", "m65:/TYPEME"));           // the long form names the set
    assertEquals(1, m65("cat", "-pP", "m65:/TYPEME"));
    assertEquals(0, m65("cat", "m65:/TYPEME"));                        // without: the bytes as stored
    assertEquals(13, out.size());
  }

  @Test
  void wildcardsInCardPaths() throws IOException {
    Path local = Files.createDirectories(tmp.resolve("roms"));
    for (String n : List.of("a.rom", "B.ROM", "c.bin", "a2.rom")) {
      Files.write(local.resolve(n), n.getBytes());
    }
    assertEquals(0, m65("mkdir", "-p", "m65:/roms/sub"));
    assertEquals(0, m65("cp", local + "/a.rom", local + "/B.ROM", local + "/c.bin", local + "/a2.rom", "m65:/roms/"));

    assertEquals(0, m65("ls", "m65:/roms/*.rom"));                     // case-sensitive
    assertEquals("m65:/roms/a.rom\nm65:/roms/a2.rom\n", out());
    assertEquals(0, m65("ls", "-d", "m65:/r?ms/[aB]*"));
    assertEquals("m65:/roms/a.rom\nm65:/roms/a2.rom\nm65:/roms/B.ROM\n", out());
    assertEquals(0, m65("ls", "-d", "m65:/roms/[^aB]*"));          // bash's negation, as [!aB]*
    assertEquals("m65:/roms/c.bin\nm65:/roms/sub\n", out());
    assertEquals(0, m65("ls", "-d", "m65:/roms/*/"));                  // directories only
    assertEquals("m65:/roms/sub\n", out());

    Path back = Files.createDirectories(tmp.resolve("back"));
    assertEquals(1, m65("cp", "m65:/roms/*", back.toString()));   // the directory is skipped (no -r), as cp does
    assertEquals(List.of("B.ROM", "a.rom", "a2.rom", "c.bin"), tree(back).stream().filter(n -> !n.isEmpty() && !n.equals("/")).toList());
    assertTrue(err.toString().contains("sub"), err.toString());

    assertEquals(0, m65("rm", "m65:/roms/a*"));
    assertEquals(0, m65("ls", "m65:/roms"));
    assertEquals("B.ROM\nc.bin\nsub\n", out());

    assertEquals(1, m65("ls", "m65:/roms/*.xyz"));                     // no match: as typed, then missing
    assertTrue(err.toString().contains("'m65:/roms/*.xyz': No such file"), err.toString());
  }

  @Test
  void cpOverwritesByDefaultKeepsWithNAndHandlesSeveralSources() throws IOException {
    Path a = tmp.resolve("a.prg");
    Path b = tmp.resolve("b.prg");
    Files.write(a, bytes(3000, 1));
    Files.write(b, bytes(4000, 2));
    assertEquals(0, m65("mkdir", "-p", "m65:/prgs/old"));
    assertEquals(0, m65("cp", a.toString(), b.toString(), "m65:/prgs"));
    assertEquals(1, m65("cp", a.toString(), b.toString(), "m65:/prgs/a.prg"), "several sources need a directory");
    assertTrue(err.toString().contains("is not a directory"), err.toString());

    Files.write(a, "new".getBytes());
    assertEquals(0, m65("cp", "-n", a.toString(), "m65:/prgs/"));
    assertEquals(0, m65("cat", "m65:/prgs/a.prg"));
    assertEquals(3000, out.size(), "-n keeps the existing file");
    assertEquals(0, m65("cp", a.toString(), "m65:/prgs/"));
    assertEquals(0, m65("cat", "m65:/prgs/a.prg"));
    assertEquals("new", out(), "overwrites by default, like cp");

    assertEquals(0, m65("cp", "m65:/prgs/b.prg", "m65:/prgs/old/b copy.prg"), "card to card");
    assertEquals(0, m65("ls", "-l", "m65:/prgs/old"));
    assertTrue(out().matches("(?s)-\\s+4000 .* b copy\\.prg\\n"), out());
    assertEquals(1, m65("cp", "m65:/prgs/b.prg", "m65:/prgs/B.PRG"));
    assertTrue(err.toString().contains("are the same file"), err.toString());
    assertEquals(1, m65("cp", "-r", "m65:/prgs", "m65:/prgs/old"));
    assertTrue(err.toString().contains("into itself"), err.toString());
    assertEquals(1, m65("cp", "m65:/missing", tmp.toString()));
    assertTrue(err.toString().contains("cannot stat 'm65:/missing': No such file or directory"), err.toString());
    assertEquals(1, m65("cp", "m65:/prgs/a.prg"));
    img.fsck();
  }

  @Test
  void mvRmMkdirLsStatDf() throws IOException {
    Files.write(tmp.resolve("one.prg"), bytes(3000, 4));
    assertEquals(0, m65("cp", tmp.resolve("one.prg").toString(), "m65:/"));
    assertEquals(0, m65("mkdir", "m65:/dir", "m65:/dir2"));
    assertEquals(1, m65("mkdir", "m65:/dir"));
    assertTrue(err.toString().contains("cannot create directory 'm65:/dir': File exists"), err.toString());
    assertEquals(0, m65("mv", "m65:/one.prg", "m65:/dir"));
    assertEquals(0, m65("mv", "m65:/dir/one.prg", "m65:/dir/Renamed Program.prg"));
    assertEquals(0, m65("ls", "m65:/dir", "m65:/dir2"));
    assertEquals("m65:/dir:\nRenamed Program.prg\n\nm65:/dir2:\n", out());
    // plain paths are local in every tool: mv moves a local file onto the card (copy, then delete)
    assertEquals(0, m65("mv", tmp.resolve("one.prg").toString(), "m65:/dir2"));
    assertFalse(Files.exists(tmp.resolve("one.prg")));
    assertEquals(0, m65("ls", "m65:/dir2"));
    assertEquals("one.prg\n", out());
    assertEquals(0, m65("stat", "m65:/DIR/renamed program.prg"));
    assertTrue(out().contains(" Short: RENAME~1.PRG") && out().contains("Contig: yes"), out());
    assertEquals(0, m65("df"));
    assertTrue(out().contains("Avail"), out());
    assertEquals(0, m65("defrag"));
    assertTrue(out().contains("no fragmented files"), out());

    assertEquals(1, m65("rm", "m65:/dir"));
    assertTrue(err.toString().contains("cannot remove 'm65:/dir': Is a directory"), err.toString());
    assertEquals(1, m65("rm", "m65:/nope"));
    assertEquals(0, m65("rm", "-f", "m65:/nope"));
    assertEquals(0, m65("rm", "-rf", "m65:/dir", "m65:/dir2"));
    assertEquals(1, m65("rm", "-r", "m65:/"));
    assertEquals(0, m65("ls"));
    assertEquals("", out());
    assertEquals(1, m65("ls", "-x"));
    assertTrue(err.toString().contains("invalid option -- 'x'"), err.toString());
    assertEquals(1, m65("run", "m65:/x.d81"), "image file, not a MEGA65");
    assertEquals(1, m65("frobnicate"));
    img.fsck();
  }

  @Test
  void treeShowsSizesTotalsAndStructure() throws IOException {
    Path game = localTree();
    assertEquals(0, m65("cp", "-r", game.toString(), "m65:/"));
    assertEquals(0, m65("tree"), err.toString());
    String t = out().replaceAll("\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d", "DATE");
    assertEquals("""
        m65:/
        └── My Game/               804.9 KiB in 3 files
            ├── disks/             804.9 KiB in 2 files
            │   ├── extra/         4.9 KiB in 1 file
            │   │   └── bonus.prg  4.9 KiB   DATE
            │   └── Disk 1.d81     800.0 KiB   DATE
            ├── empty/             0 B in 0 files
            └── readme.txt         13 B   DATE

        """, t.substring(0, t.lastIndexOf("\n\n") + 2));
    assertTrue(t.matches("(?s).*\\n4 directories, 3 files, 804\\.9 KiB, volume 'M65TEST' [\\d.]+ MiB free of [\\d.]+ MiB\\n"),
        t);
    assertEquals(0, m65("tree", "-d", "-L", "2", "m65:/my game"));
    assertEquals("""
        m65:/My Game
        ├── disks/
        │   └── extra/
        └── empty/      0 B in 0 files

        3 directories, 2 files, 800.0 KiB (to level 2)
        """, out());
    // -L reads only the levels shown: no totals for directories whose content is cut off
    assertEquals(0, m65("tree", "-L", "1", "m65:/my game"));
    assertEquals("""
        m65:/My Game
        ├── disks/
        ├── empty/
        └── readme.txt  13 B   DATE

        2 directories, 1 file, 13 B (to level 1)
        """, out().replaceAll("\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d", "DATE"));
    assertEquals(1, m65("tree", "m65:/my game/readme.txt"));
  }

  @Test
  void workingDirectoryOfAnImageIsTheRoot() throws IOException {
    assertEquals(0, m65("mkdir", "m65:/GAMES"));
    assertEquals(0, m65("pwd"));
    assertEquals("m65:/\n", out());
    assertEquals(1, m65("cd", "m65:GAMES"));
    assertTrue(err.toString().contains("image file has no working directory"), err.toString());
    Files.writeString(tmp.resolve("a.txt"), "a");
    assertEquals(0, m65("cp", tmp.resolve("a.txt").toString(), "m65:GAMES"));
    assertEquals(0, m65("cp", tmp.resolve("a.txt").toString(), "m65:"));
    assertEquals(0, m65("ls"));
    assertEquals("a.txt\nGAMES\n", out());
    assertEquals(0, m65("ls", "m65:GAMES"));
    assertEquals("a.txt\n", out());
  }

  @Test
  void everyCommandHasALinkInBin() throws IOException {
    assertEquals(0, M65fs.run(new String[] {"--list-commands"}, Map.of(), new PrintStream(out), new PrintStream(err)));
    assertEquals(M65fs.COMMANDS, out().lines().toList());
    List<String> links;
    try (Stream<Path> s = Files.list(Path.of("bin"))) {
      links = s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("m65."))
          .map(n -> n.substring(4)).sorted().toList();
    }
    assertEquals(M65fs.COMMANDS.stream().sorted().toList(), links, "bin/m65.COMMAND links");
  }

  @Test
  void cpReadsStandardInputForDash() throws IOException {
    byte[] data = bytes(300_000, 9);
    String image = img.file().toString();
    // zcat hdd.img.gz | m65.cp -v - m65:/FROM.BIN
    assertEquals(0, M65fs.run(new String[] {"cp", "-v", "-", "m65:/FROM.BIN"}, Map.of("M65_IMAGE", image),
        new java.io.ByteArrayInputStream(data), new PrintStream(out), new PrintStream(err)), err.toString());
    assertEquals("'-' -> 'm65:/FROM.BIN'" + System.lineSeparator(), out());
    Path back = tmp.resolve("back.bin");
    assertEquals(0, m65("cp", "m65:/FROM.BIN", back.toString()));
    assertArrayEquals(data, Files.readAllBytes(back));
    // into a directory there is no name to use
    assertEquals(0, m65("mkdir", "m65:/D"));
    out.reset();
    err.reset();
    assertEquals(1, M65fs.run(new String[] {"cp", "-", "m65:/D"}, Map.of("M65_IMAGE", image),
        new java.io.ByteArrayInputStream(data), new PrintStream(out), new PrintStream(err)));
    assertTrue(err.toString().contains("needs a file name"), err.toString());
  }

  @Test
  void commandFromProgramName() {
    assertArrayEquals(new String[] {"ls", "-l"}, M65fs.withInvokedCommand("/usr/local/bin/m65.ls", new String[] {"-l"}));
    assertArrayEquals(new String[] {"ls"}, M65fs.withInvokedCommand("m65", new String[] {"ls"}));
    assertArrayEquals(new String[] {"ls"}, M65fs.withInvokedCommand(null, new String[] {"ls"}));
    assertEquals("GAMES", M65fs.cardPath("m65:GAMES"), "relative to the working directory");
    assertEquals("/GAMES", M65fs.cardPath("m65:/GAMES"));
    assertEquals("", M65fs.cardPath("m65:"));
    assertEquals("/x", M65fs.cardPath("/x"));
  }

  @Test
  void help() {
    assertEquals(0, M65fs.run(new String[] {"help"}, Map.of(), new PrintStream(out), new PrintStream(err)));
    assertTrue(out().contains("m65.cp [-rRnfpv] SOURCE... DEST"));
    assertEquals(0, M65fs.run(new String[] {"cp", "--help"}, Map.of(), new PrintStream(out), new PrintStream(err)));
    assertNotEquals(0, M65fs.run(new String[0], Map.of(), new PrintStream(out), new PrintStream(err)));
    assertFalse(err.toString().isEmpty());
  }

  @Test
  void dsplitMovesFilesIntoSubdirectoriesByName() throws IOException {
    Path local = tmp.resolve("many");
    Files.createDirectories(local);
    for (String c : List.of("Alpha", "Beta", "Gamma", "Delta", "Rho", "Sigma", "Tau", "Zeta")) {
      for (int i = 0; i < 3; i++) {
        Files.writeString(local.resolve(c + " " + i + ".prg"), c);
      }
    }
    assertEquals(0, m65("cp", "-r", local.toString(), "m65:/MANY"), err.toString());
    assertEquals(0, m65("mkdir", "m65:/MANY/keep"));
    out();

    assertEquals(0, m65("dsplit", "-m", "10", "--dry-run", "m65:/MANY"), err.toString());
    assertTrue(out().startsWith("m65:/MANY: 24 files into 3 directories (dry run, nothing changed)\n  A-D"), out());
    assertEquals(0, m65("ls", "m65:/MANY"));
    assertEquals(25, out().lines().count(), "dry run: nothing moved");

    assertEquals(0, m65("dsplit", "-m", "10", "m65:/MANY"), err.toString());
    out();
    assertEquals(0, m65("ls", "m65:/MANY"));
    assertEquals(List.of("A-D", "G-S", "keep", "T-Z"), out().lines().sorted(String.CASE_INSENSITIVE_ORDER).toList());
    assertEquals(0, m65("ls", "m65:/MANY/G-S"));
    assertEquals(9, out().lines().count());
    assertEquals(0, m65("dsplit", "-m", "10", "m65:/MANY"));
    assertEquals("m65:/MANY: 0 files, nothing to split\n", out());
    img.fsck();
  }

  @Test
  void dsplitRecursiveOnlyTouchesDirectoriesAboveMax() throws IOException {
    Path local = tmp.resolve("tree");
    Files.createDirectories(local.resolve("big"));
    Files.createDirectories(local.resolve("small"));
    for (int i = 0; i < 12; i++) {
      Files.writeString(local.resolve("big").resolve((char) ('a' + i) + ".prg"), "x");
    }
    Files.writeString(local.resolve("small").resolve("x.prg"), "x");
    assertEquals(0, m65("cp", "-r", local.toString(), "m65:/T"), err.toString());
    out();
    assertEquals(0, m65("dsplit", "-r", "-m", "5", "m65:/T"), err.toString());
    String o = out();
    assertTrue(o.startsWith("m65:/T/big: 12 files into 3 directories\n"), o);
    assertTrue(!o.contains("small"), o);
    assertEquals(0, m65("ls", "m65:/T/big"));
    assertEquals(List.of("A-D", "E-H", "I-L"), out().lines().toList());
    img.fsck();
  }

  @Test
  void dsplitRefusesWhenANewDirectoryNameIsTaken() throws IOException {
    Path local = tmp.resolve("clash");
    Files.createDirectories(local);
    for (String n : List.of("a", "b", "c", "d")) {
      Files.writeString(local.resolve(n + ".prg"), "x");
    }
    Files.createDirectories(local.resolve("A-B")); // the name of the first group
    assertEquals(0, m65("cp", "-r", local.toString(), "m65:/C"), err.toString());
    out();
    assertEquals(1, m65("dsplit", "-m", "2", "m65:/C"));
    assertTrue(err.toString().contains("exists already; nothing moved"), err.toString());
    assertEquals(0, m65("ls", "m65:/C"));
    assertEquals(5, out().lines().count());
  }

  @Test
  void dsplitWorksOnALocalDirectoryWithoutTheCard() throws IOException {
    Path local = tmp.resolve("local");
    Files.createDirectories(local);
    for (String n : List.of("apple", "banana", "cherry", "date", "elder", "fig")) {
      Files.writeString(local.resolve(n + ".prg"), n);
    }
    assertEquals(0, m65("dsplit", "-m", "3", local.toString()), err.toString());
    assertTrue(out().startsWith(local.toAbsolutePath() + ": 6 files into 2 directories\n"));
    try (var l = Files.list(local)) {
      assertEquals(List.of("A-C", "D-F"), l.map(p -> p.getFileName().toString()).sorted().toList());
    }
    assertEquals("cherry", Files.readString(local.resolve("A-C/cherry.prg")));
  }

  @Test
  void peekCountIsDecimalOrPrefixedHex() {
    assertEquals(256, M65fs.count("256", 0x10000000));
    assertEquals(256, M65fs.count("$100", 0x10000000));
    assertEquals(256, M65fs.count("0x100", 0x10000000));
    assertEquals(16, M65fs.count("0X10", 0x10000000));
    for (String bad : new String[] {"c", "$", "0xg", "1.5"}) {
      var e = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> M65fs.count(bad, 0x10));
      assertEquals("not a count (decimal, or hex as $100 or 0x100): " + bad, e.getMessage());
    }
    for (String bad : new String[] {"0", "-1", "$11", "99999999999"}) {
      var e = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> M65fs.count(bad, 0x10));
      assertEquals("count out of range (1 to $10): " + bad, e.getMessage());
    }
  }


  @Test
  void romTellsWhatRomFilesAre() throws IOException {
    byte[] rom = new byte[128 << 10];
    System.arraycopy("V920422".getBytes(), 0, rom, 0x16, 7);
    Path local = tmp.resolve("920163.BIN");                     // the name says one thing ...
    Files.write(local, rom);
    Files.write(tmp.resolve("x.bdf"), new byte[100]);
    assertEquals(0, m65("cp", local.toString(), "m65:/MEGA65.ROM"));
    assertEquals(0, m65("rom", local.toString(), "m65:/MEGA65.ROM", tmp.resolve("x.bdf").toString()));
    String crc = String.format("%08x", io.github.paw.m65fs.launch.RomInfo.of(rom).crc32());
    var lines = out().lines().toList();
    assertEquals(3, lines.size(), out());
    assertTrue(lines.get(0).matches(".*920163\\.BIN  MEGA65 920422 +crc32 " + crc), lines.get(0));  // ... the content another
    assertTrue(lines.get(1).matches("m65:/MEGA65\\.ROM +MEGA65 920422 +crc32 " + crc), lines.get(1));
    assertTrue(lines.get(2).endsWith("not a ROM (100 bytes, a ROM has 131072)"), lines.get(2));
    assertEquals(1, m65("rom", tmp.resolve("missing.bin").toString()));
    assertTrue(err.toString().contains("No such file"), err.toString());
    assertEquals(1, m65("rom", "--list"));
  }


  @Test
  void cmdAnswersDotCommandsItselfWithoutTheMega65() throws IOException {
    Path h = tmp.resolve("cmd_history");
    Files.write(h, List.of("PRINT 1", "DIR", "LIST"));
    var env = Map.of("M65_CMD_HISTORY", h.toString());
    out.reset();
    err.reset();
    assertEquals(0, M65fs.run(new String[] {"cmd", ".history", " .history 2"}, env, new PrintStream(out),
        new PrintStream(err)));
    assertEquals("    1  PRINT 1\n    2  DIR\n    3  LIST\n    2  DIR\n    3  LIST\n", out());
    out.reset();
    assertEquals(1, M65fs.run(new String[] {"cmd", ".5"}, env, new PrintStream(out), new PrintStream(err)));
    assertTrue(err.toString().contains("unknown command '.5'"), err.toString());
    assertEquals(1, M65fs.run(new String[] {"cmd", ".HISTORY"}, env, new PrintStream(out), new PrintStream(err)));
    err.reset();
    assertEquals(1, M65fs.run(new String[] {"cmd", ".tail"}, env, new PrintStream(out), new PrintStream(err)));
    assertTrue(err.toString().contains("m65.tail in a shell"), err.toString());
    err.reset();
    assertEquals(1, M65fs.run(new String[] {"cmd", ".ls | grep x"}, env, new PrintStream(out), new PrintStream(err)));
    assertTrue(err.toString().contains("needs a shell"), err.toString());
    assertEquals(0, M65fs.run(new String[] {"cmd", ".history -c", ".history"}, env, new PrintStream(out),
        new PrintStream(err)));
    assertEquals("", out());
    assertEquals(0, Files.size(h));
  }

  @Test
  void dotSleepWaitsHere() {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    long start = System.nanoTime();
    assertEquals(0, M65fs.run(new String[] {"cmd", ".sleep 0.2", ".sleep .1", ".sleep 0"}, Map.of("M65_CMD_HISTORY", ""),
        new PrintStream(out), new PrintStream(err)));
    long ms = (System.nanoTime() - start) / 1_000_000;
    assertTrue(ms >= 300 && ms < 5000, ms + " ms");
    assertEquals("", out.toString() + err);
    for (String wrong : List.of(".sleep", ".sleep 1 2", ".sleep -1", ".sleep 0,5", ".sleep 1s", ".sleep NaN", ".sleep .")) {
      err.reset();
      assertEquals(1, M65fs.run(new String[] {"cmd", wrong}, Map.of("M65_CMD_HISTORY", ""), new PrintStream(out),
          new PrintStream(err)), wrong);
      assertTrue(err.toString().contains("such as 2 or 0.5"), wrong + ": " + err);
    }
  }

  @Test
  void dotCommandsAreShownAsTypedAndTabCompletesThem() throws IOException {
    assertEquals(".ls M65:/Games", M65fs.shown(".ls M65:/Games", BasicLister.Dialect.BASIC_65, Petscii.Charset.UPPER));
    assertEquals("PRINT 5", M65fs.shown("print 5", BasicLister.Dialect.BASIC_65, Petscii.Charset.UPPER));
    assertTrue(M65fs.DOT_NAMES.contains("ls") && M65fs.DOT_NAMES.contains("history") && !M65fs.DOT_NAMES.contains("cmd"));
    Completion.Card card = dir -> List.of(new Completion.Entry("GAMES", true), new Completion.Entry("x.d81", false));
    var tab = M65fs.dotCommands(null, card, tmp);
    assertEquals(new LineEditor.Completion(1, List.of("history"), " "), tab.complete(".his", 4));
    assertEquals(new LineEditor.Completion(1, List.of("mkdir", "mount", "mv"), " "), tab.complete(".m", 2));
    assertEquals(null, tab.complete("PRI", 3));                   // (BASIC's: none given here)
    assertEquals(new LineEditor.Completion(8, List.of("/GAMES/"), ""), tab.complete(".ls m65:/G", 10));
    assertEquals(new LineEditor.Completion(11, List.of("x.d81"), " "), tab.complete(".mount m65:x", 12));
    Files.createDirectories(tmp.resolve("local/My Games"));
    Files.writeString(tmp.resolve("local/a.prg"), "");
    assertEquals(new LineEditor.Completion(12, List.of("My\\ Games/"), ""), tab.complete(".cp ~/local/M", 13));
    assertEquals(new LineEditor.Completion(12, List.of("a.prg"), " "), tab.complete(".cp ~/local/a", 13));
    assertTrue(M65fs.isDotCommand("  .history") && !M65fs.isDotCommand("?.5") && !M65fs.isDotCommand("A=.5"));
  }

  @Test
  void dotCommandWordsAreSplitAsBashSplitsThem() throws Exception {
    Path home = Path.of("/home/u");
    assertEquals(List.of("cp", "/home/u/x.prg", "m65:/My Games/"), DotLine.words("cp ~/x.prg \"m65:/My Games/\"", home));
    assertEquals(List.of("ls", "a b", "~/x", "c'd"), DotLine.words("ls a\\ b '~/x' \"c'd\"", home));
    assertEquals(List.of("poke", "d020", "0"), DotLine.words("  poke   d020 0 ", home));
    for (String bad : List.of("ls | grep x", "ls > f", "ls *.prg", "ls $HOME", "ls 'x")) {
      try {
        DotLine.words(bad, home);
        throw new AssertionError(bad);
      } catch (DotLine.Unsupported e) {
        // as it should
      }
    }
  }

  @Test
  void aLocalImageIsMountedFromOneTemporaryCopyOnTheCard() {
    assertEquals("M65MOUNT.D64", M65fs.mountCopyName("Gördian Tomb.d64"));
    assertEquals("M65MOUNT.D81", M65fs.mountCopyName("game.D81"));
    assertEquals("M65MOUNT.D81", M65fs.mountCopyName("noextension"));
  }
}
