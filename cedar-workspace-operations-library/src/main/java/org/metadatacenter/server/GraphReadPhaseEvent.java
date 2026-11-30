package org.metadatacenter.server;

import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/** Bounded graph/read assembly timings; contains no identifiers, content or query text. */
@Name("org.metadatacenter.GraphReadPhase")
@Label("CEDAR graph read phase")
@Category("CEDAR")
@StackTrace(false)
public final class GraphReadPhaseEvent extends Event implements AutoCloseable {
  public String phase;
  public int resources;

  public static GraphReadPhaseEvent start(String phase, int resources) {
    var event = new GraphReadPhaseEvent();
    event.phase = phase;
    event.resources = resources;
    event.begin();
    return event;
  }

  @Override
  public void close() {
    end();
    if (shouldCommit()) commit();
  }
}
