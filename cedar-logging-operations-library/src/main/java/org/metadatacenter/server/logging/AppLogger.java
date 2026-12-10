package org.metadatacenter.server.logging;

import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.logging.model.AppLogMessage;
import org.metadatacenter.server.logging.model.AppLogSubType;
import org.metadatacenter.server.logging.model.AppLogType;
import org.jspecify.annotations.Nullable;

public class AppLogger {

  public static @Nullable AppLoggerQueueService appLoggerQueueService;
  private static @Nullable SystemComponent systemComponent;
  static final String TEST_SUPPRESSION_PROPERTY = "cedar.test.suppressAppLogQueue";

  public static void initLoggerQueueService(AppLoggerQueueService appLoggerQueueService,
                                            SystemComponent systemComponent) {
    AppLogger.appLoggerQueueService = appLoggerQueueService;
    AppLogger.systemComponent = systemComponent;
  }

  public static AppLogMessage message(AppLogType type, AppLogSubType subType, @Nullable String globalRequestId,
                                      @Nullable String localRequestId) {
    // A message built before the logger is initialized names no component. Only an initialized
    // application enqueues one, so such a message never reaches a reader that needs the component.
    AppLogMessage m = new AppLogMessage(systemComponent, type, subType, globalRequestId, localRequestId);
    return m;
  }

  public static void enqueue(AppLogMessage appLogMessage) {
    // Backend-free Maven suites set this property in cedar-parent. Queue delivery and outage
    // behavior have dedicated embedded-Redis tests; the other suites should not pay a network
    // timeout for every request merely to prove that their intentionally absent Redis is absent.
    if (!Boolean.getBoolean(TEST_SUPPRESSION_PROPERTY)) {
      AppLoggerQueueService queue = appLoggerQueueService;
      if (queue == null) {
        throw new IllegalStateException("The application logger's queue was not initialized");
      }
      queue.enqueueEvent(appLogMessage);
    }
  }

}
