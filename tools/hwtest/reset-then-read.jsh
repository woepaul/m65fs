// reset-then-read.jsh: resets the MEGA65 N times with the installed m65.reset and reads the
// machine through the frame loop at once after each (what m65.cmd does after .reset), then,
// 3 s later, checks that BASIC 65 started: CINV ($0314) $FA7A and CHROUT ($0326) $F3DB.
// A spoiled start shows $03FC / $03FF. Run with the built jar:
//   jshell --class-path target/m65fs-*-SNAPSHOT.jar tools/hwtest/reset-then-read.jsh
var t = io.github.paw.m65fs.transport.Target.parse(
    io.github.paw.m65fs.transport.Mega65Finder.known(System.getenv()).get());
int bad = 0;
for (int i = 0; i < 5; i++) {
  var p = new ProcessBuilder(System.getenv("HOME") + "/.local/bin/m65.reset")
      .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
  p.waitFor();
  try (var s = io.github.paw.m65fs.hyppo.HyppoSession.connect(t)) { s.programRegisters(); }
  Thread.sleep(3000);
  try (var s = io.github.paw.m65fs.hyppo.HyppoSession.connect(t)) {
    var v = s.peek(0x314, 2); var c = s.peek(0x326, 2);
    boolean ok = (v[0] & 0xff) == 0x7a && (v[1] & 0xff) == 0xfa && (c[0] & 0xff) == 0xdb && (c[1] & 0xff) == 0xf3;
    if (!ok) bad++;
    System.out.printf("reset %d: CINV %02x%02x CHROUT %02x%02x %s%n", i + 1, v[1], v[0], c[1], c[0], ok ? "ok" : "SPOILED");
  }
}
System.out.println(bad == 0 ? "all starts clean" : bad + " spoiled start(s)");
/exit
