package org.metadatacenter.util.test;

import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Opens and closes a Surefire JVM's test session. On opening it installs {@link CedarTestBaseline},
 * so the first test class starts from the same environment as every later one. On closing it stops
 * the shared embedded database children.
 *
 * <p>Surefire opens one launcher session for the whole JVM, so the children live as long as the
 * suite. A mutation tester such as PIT opens a session for each test unit instead, and stopping the
 * children at each close would fail every later unit's integration tests. Setting the system property
 * {@value #KEEP_ACROSS_SESSIONS} to {@code true} keeps the children for the JVM's life: closing a
 * session then leaves them running, and a JVM shutdown hook stops them when the JVM exits. The
 * property is off by default.
 */
public final class CedarEmbeddedProcessSessionListener implements LauncherSessionListener {

  /** The system property that keeps the embedded children across launcher sessions. */
  public static final String KEEP_ACROSS_SESSIONS = "cedar.test.embedded.keepAcrossSessions";

  private static final AtomicBoolean exitStopRegistered = new AtomicBoolean();

  private final BooleanSupplier keepAcrossSessions;
  private final Runnable stop;
  private final Runnable registerExitStop;

  public CedarEmbeddedProcessSessionListener() {
    this(CedarEmbeddedProcessSessionListener::keepsAcrossSessions,
        CedarEmbeddedProcessSessionListener::stopEmbeddedProcesses,
        CedarEmbeddedProcessSessionListener::registerExitStopOnce);
  }

  CedarEmbeddedProcessSessionListener(BooleanSupplier keepAcrossSessions, Runnable stop, Runnable registerExitStop) {
    this.keepAcrossSessions = keepAcrossSessions;
    this.stop = stop;
    this.registerExitStop = registerExitStop;
  }

  @Override
  public void launcherSessionOpened(LauncherSession session) {
    CedarTestBaseline.install();
    if (keepAcrossSessions.getAsBoolean()) {
      registerExitStop.run();
    }
  }

  @Override
  public void launcherSessionClosed(LauncherSession session) {
    if (!keepAcrossSessions.getAsBoolean()) {
      stop.run();
    }
  }

  /** Whether {@value #KEEP_ACROSS_SESSIONS} is set to {@code true} for this JVM. */
  static boolean keepsAcrossSessions() {
    return Boolean.getBoolean(KEEP_ACROSS_SESSIONS);
  }

  static void stopEmbeddedProcesses() {
    try {
      EmbeddedCedarMySql.stop();
    } finally {
      EmbeddedCedarMongo.stop();
    }
  }

  /**
   * Registers one JVM shutdown hook that stops the children, however many sessions open. A mutation
   * tester can open thousands, and each would otherwise add a hook of its own. Flapdoodle and
   * MariaDB4j each register an exit hook for their process too. This one keeps the guarantee from
   * depending on either library's internals. No hook runs when the JVM is killed, so a forcibly
   * ended JVM can still leave its children running.
   */
  private static void registerExitStopOnce() {
    if (exitStopRegistered.compareAndSet(false, true)) {
      Runtime.getRuntime().addShutdownHook(new Thread(CedarEmbeddedProcessSessionListener::stopEmbeddedProcesses,
          "cedar-embedded-process-exit-stop"));
    }
  }
}
