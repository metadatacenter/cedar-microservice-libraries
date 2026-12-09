package org.metadatacenter.util.test;

import org.metadatacenter.config.environment.CedarEnvironmentSource;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The environment a test JVM starts from: {@link CedarTestEnvironment}'s fabricated values, with every
 * CEDAR address taken away from the services the host runs.
 *
 * <p>Server tests build their environment by copying {@link CedarEnvironmentSource#getAll()} and
 * redirecting the stores they embed. The baseline is what they copy, so it decides what every value a
 * test does not set itself resolves to. No CEDAR variable of the process environment reaches it. A
 * workstation's profile and a CI job's environment block are both ignored, so a suite resolves the
 * same values on a developer's machine, in CI and in a bare shell, and passes in all three alike.
 * Variables outside the CEDAR namespace pass through unchanged.
 *
 * <p>The addresses are then replaced. Every {@code CEDAR_*_HOST} becomes the loopback address. A
 * server's HTTP or admin port becomes 0, so an application a test boots without choosing its port
 * binds one the operating system assigns rather than the stack's. Every other port becomes 1, where
 * nothing listens, so a client the test did not redirect fails at once instead of reaching a live
 * store.
 *
 * <p>{@link CedarEmbeddedProcessSessionListener} installs the baseline when the JVM's test session
 * opens, and {@link CedarEnvironmentClassIsolationExtension} restores it after each test class.
 */
public final class CedarTestBaseline {

  static final String LOOPBACK = "127.0.0.1";
  static final String ASSIGNED_PORT = "0";
  static final String DEAD_PORT = "1";

  private static final String CEDAR_PREFIX = "CEDAR_";
  private static final Pattern HOST = Pattern.compile("CEDAR_.+_HOST");
  private static final Pattern SERVER_PORT = Pattern.compile("CEDAR_.+_(HTTP|ADMIN|STOP)_PORT");
  private static final Pattern PORT = Pattern.compile("CEDAR_.+_PORT");

  private static volatile @Nullable Map<String, String> baseline;

  private CedarTestBaseline() {
  }

  /**
   * Returns the baseline derived from the given process environment. The process environment
   * contributes only its variables outside the CEDAR namespace. Every CEDAR variable comes from
   * {@link CedarTestEnvironment#build()}.
   */
  static Map<String, String> from(Map<String, String> processEnvironment) {
    Map<String, String> environment = new LinkedHashMap<>();
    processEnvironment.forEach((name, value) -> {
      if (!name.startsWith(CEDAR_PREFIX)) {
        environment.put(name, value);
      }
    });
    environment.putAll(CedarTestEnvironment.build());
    environment.replaceAll((name, value) -> {
      if (HOST.matcher(name).matches()) {
        return LOOPBACK;
      }
      if (SERVER_PORT.matcher(name).matches()) {
        return ASSIGNED_PORT;
      }
      if (PORT.matcher(name).matches()) {
        return DEAD_PORT;
      }
      return value;
    });
    return Collections.unmodifiableMap(environment);
  }

  /**
   * Installs the baseline as the JVM's environment override, replacing whatever override a test
   * class left. The baseline is computed from the process environment once and reused.
   */
  public static void install() {
    Map<String, String> current = baseline;
    if (current == null) {
      synchronized (CedarTestBaseline.class) {
        current = baseline;
        if (current == null) {
          current = from(System.getenv());
          baseline = current;
        }
      }
    }
    CedarEnvironmentSource.setOverride(current);
  }

  /** Whether the installed override is the baseline. */
  public static boolean isInstalled() {
    Map<String, String> current = baseline;
    return current != null && CedarEnvironmentSource.hasOverride()
        && CedarEnvironmentSource.getAll().equals(current);
  }
}
