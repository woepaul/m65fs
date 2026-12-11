/**
 * Java NIO file system for the MEGA65 SD card, accessed over Ethernet using the
 * hypervisor's Ethernet trigger: the running program is frozen while m65fs works.
 *
 * <p>Entry point: {@code FileSystems.newFileSystem(URI.create("mega65://auto/"), Map.of())}.
 */
module io.github.paw.m65fs {
  requires jdk.unsupported;   // sun.misc.Signal: m65.cmd leaves Ctrl+C to a dot command's tool
  requires static org.graalvm.nativeimage; // only used inside the native binary
  exports io.github.paw.m65fs.nio;
  exports io.github.paw.m65fs.cbm;
  exports io.github.paw.m65fs.cbm.nio;
  exports io.github.paw.m65fs.fat32;
  exports io.github.paw.m65fs.block;
  exports io.github.paw.m65fs.hyppo;
  exports io.github.paw.m65fs.etherload;
  exports io.github.paw.m65fs.launch;
  exports io.github.paw.m65fs.transport;

  provides java.nio.file.spi.FileSystemProvider with io.github.paw.m65fs.nio.Mega65FileSystemProvider,
      io.github.paw.m65fs.cbm.nio.D64FileSystemProvider, io.github.paw.m65fs.cbm.nio.D71FileSystemProvider,
      io.github.paw.m65fs.cbm.nio.D81FileSystemProvider, io.github.paw.m65fs.cbm.nio.D80FileSystemProvider,
      io.github.paw.m65fs.cbm.nio.D82FileSystemProvider;
}
