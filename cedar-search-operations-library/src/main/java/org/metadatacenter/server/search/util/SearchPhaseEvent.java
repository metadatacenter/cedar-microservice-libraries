package org.metadatacenter.server.search.util;

import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/** Stage timings for local or production flight recordings; never includes queries or identifiers. */
@SuppressWarnings("NullAway.Init")
@Name("org.metadatacenter.SearchPhase")
@Label("CEDAR search phase")
@Category("CEDAR")
@StackTrace(false)
public final class SearchPhaseEvent extends Event implements AutoCloseable {
  @Label("Phase")
  public String phase;

  @Label("Resources")
  public int resources;

  @Label("Resource type")
  public String resourceType;

  public static SearchPhaseEvent start(String phase, int resources) {
    SearchPhaseEvent event = new SearchPhaseEvent();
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
