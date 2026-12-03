package org.metadatacenter.util.test;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Holds the listener's two modes: stop the children at each session close, or keep them for the JVM. */
class CedarEmbeddedProcessSessionListenerTest {

  private final AtomicInteger stops = new AtomicInteger();
  private final AtomicInteger exitStops = new AtomicInteger();
  private final String previous = System.getProperty(CedarEmbeddedProcessSessionListener.KEEP_ACROSS_SESSIONS);

  @AfterEach
  void restoreProperty() {
    if (previous == null) {
      System.clearProperty(CedarEmbeddedProcessSessionListener.KEEP_ACROSS_SESSIONS);
    } else {
      System.setProperty(CedarEmbeddedProcessSessionListener.KEEP_ACROSS_SESSIONS, previous);
    }
  }

  private CedarEmbeddedProcessSessionListener listener(boolean keep) {
    return new CedarEmbeddedProcessSessionListener(() -> keep, stops::incrementAndGet, exitStops::incrementAndGet);
  }

  @Test
  void byDefaultEachClosedSessionStopsTheChildrenAndNoExitStopIsRegistered() {
    var listener = listener(false);

    listener.launcherSessionOpened(null);
    listener.launcherSessionClosed(null);
    listener.launcherSessionOpened(null);
    listener.launcherSessionClosed(null);

    assertEquals(2, stops.get());
    assertEquals(0, exitStops.get());
    assertTrue(CedarTestBaseline.isInstalled());
  }

  @Test
  void keptAcrossSessionsTheChildrenOutliveEveryCloseAndStopAtExit() {
    var listener = listener(true);

    for (int unit = 0; unit < 3; unit++) {
      listener.launcherSessionOpened(null);
      listener.launcherSessionClosed(null);
    }

    assertEquals(0, stops.get());
    assertTrue(exitStops.get() > 0, "an exit stop must be registered when the children outlive the session");
    assertTrue(CedarTestBaseline.isInstalled());
  }

  @Test
  void thePropertyIsOffUnlessSetToTrue() {
    System.clearProperty(CedarEmbeddedProcessSessionListener.KEEP_ACROSS_SESSIONS);
    assertFalse(CedarEmbeddedProcessSessionListener.keepsAcrossSessions());

    System.setProperty(CedarEmbeddedProcessSessionListener.KEEP_ACROSS_SESSIONS, "false");
    assertFalse(CedarEmbeddedProcessSessionListener.keepsAcrossSessions());

    System.setProperty(CedarEmbeddedProcessSessionListener.KEEP_ACROSS_SESSIONS, "true");
    assertTrue(CedarEmbeddedProcessSessionListener.keepsAcrossSessions());
  }

  @Test
  void thePropertyNameIsTheDocumentedOne() {
    assertEquals("cedar.test.embedded.keepAcrossSessions", CedarEmbeddedProcessSessionListener.KEEP_ACROSS_SESSIONS);
  }
}
