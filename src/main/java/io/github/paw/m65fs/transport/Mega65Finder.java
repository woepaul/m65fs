package io.github.paw.m65fs.transport;

import io.github.paw.m65fs.hyppo.HyppoSession;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Finds the MEGA65 the way the m65 tools do, and remembers its address for the next program:
 * {@code M65_TARGET}; else the address remembered from the last discovery, if it is on a wired
 * interface and answers a quick check; else discovery, which waits for the MEGA65's beacon (sent
 * once a second), prefers a wired interface and remembers the result.
 *
 * <p>The address is remembered in {@code $XDG_CACHE_HOME/m65fs/target}, {@code
 * ~/.cache/m65fs/target} or (Windows) {@code %LOCALAPPDATA%\m65fs\target}, shared by every program
 * that uses this class (the m65 tools, the KIO worker). The methods take the environment as a
 * map ({@code System.getenv()}, or a test's).
 */
public final class Mega65Finder {

  /** How long discovery waits for the beacon. */
  public static final Duration DISCOVERY_TIMEOUT = Duration.ofSeconds(3);

  private Mega65Finder() {}

  /**
   * The MEGA65's address ({@code fe80::…%if}): {@code M65_TARGET}, a remembered address that
   * answers, or a new discovery (remembered). A remembered address costs a few ms to check,
   * discovery up to {@link #DISCOVERY_TIMEOUT}.
   *
   * @throws Mega65BusyException if another session on this computer keeps it busy
   * @throws IOException if no MEGA65 is found (the message says what to check)
   */
  public static String find(Map<String, String> env) throws IOException {
    var explicit = explicitTarget(env);
    if (explicit != null) {
      return explicit;
    }
    var remembered = remembered(env);
    if (remembered.isPresent() && answers(remembered.get())) {
      return remembered.get();
    }
    return discoverAndRemember(env);
  }

  /**
   * The address without any network traffic: {@code M65_TARGET} or the remembered one (not
   * checked). For quick lookups that must not wait, such as tab completion.
   */
  public static Optional<String> known(Map<String, String> env) {
    var explicit = explicitTarget(env);
    return explicit != null ? Optional.of(explicit) : remembered(env);
  }

  /** Whether the address comes from {@code M65_TARGET} (then it is never replaced). */
  public static boolean isExplicit(Map<String, String> env) {
    return explicitTarget(env) != null;
  }

  /**
   * Discovers the MEGA65 (waits for its beacon, up to {@link #DISCOVERY_TIMEOUT}; wired
   * interfaces preferred) and remembers its address.
   */
  public static String discoverAndRemember(Map<String, String> env) throws IOException {
    var found = Mega65Locator.discover(DISCOVERY_TIMEOUT).orElseThrow(() -> new IOException(
        "No MEGA65 found on the local network (remote mode on? DIP switch 2 or SHIFT+£)"));
    var t = found.address().getHostAddress().replaceFirst("%.*", "") + "%"
        + found.networkInterface().getName();
    cacheFile(env).ifPresent(cache -> {
      try {
        Files.createDirectories(cache.getParent());
        Files.writeString(cache, t + "\n");
      } catch (IOException _) {
        // remembering is only an optimisation
      }
    });
    return t;
  }

  /** The remembered address, if any (not checked). */
  public static Optional<String> remembered(Map<String, String> env) {
    return cacheFile(env).filter(Files::isRegularFile).flatMap(cache -> {
      try {
        return Optional.of(Files.readString(cache).strip()).filter(t -> !t.isEmpty());
      } catch (IOException _) {
        return Optional.empty();
      }
    });
  }

  /**
   * {@code $XDG_CACHE_HOME/m65fs/target}, {@code ~/.cache/m65fs/target} (from {@code HOME}) or
   * {@code %LOCALAPPDATA%\m65fs\target}; empty without any of them.
   */
  public static Optional<Path> cacheFile(Map<String, String> env) {
    record Base(String variable, String subdir) {}
    for (var b : List.of(new Base("XDG_CACHE_HOME", ""), new Base("HOME", ".cache"), new Base("LOCALAPPDATA", ""))) {
      var base = env.get(b.variable());
      if (base != null && !base.isBlank()) {
        return Optional.of(Path.of(base, b.subdir(), "m65fs", "target"));
      }
    }
    return Optional.empty();
  }

  private static String explicitTarget(Map<String, String> env) {
    var t = env.get("M65_TARGET");
    return t == null || t.isBlank() ? null : t.strip();
  }

  /**
   * A remembered address is used if it is on a wired interface and the frame loop answers there
   * (150 ms; the running program is frozen for a moment).
   */
  private static boolean answers(String remembered) throws Mega65BusyException {
    try {
      var r = Target.parse(remembered);
      return r.networkInterface() != null && !Mega65Locator.isWireless(r.networkInterface())
          && HyppoSession.answers(r, Duration.ofMillis(150));
    } catch (Mega65BusyException e) {
      throw e;  // it is there: searching for it would only take longer
    } catch (IOException | IllegalArgumentException _) {
      return false;
    }
  }
}
