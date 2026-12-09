package org.metadatacenter.server.dao.mongodb;

import de.flapdoodle.commons.reverse.TransitionWalker;
import de.flapdoodle.embed.mongo.commands.ServerAddress;
import de.flapdoodle.embed.mongo.runtime.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Stops an embedded mongod with the current form of the shutdown command before closing the
 * process. Flapdoodle's own stop first sends the legacy OP_QUERY form, which MongoDB 6.0 and later
 * answer with an error. Flapdoodle logs that answer at ERROR level and then sends the current form,
 * which succeeds. Sent here, the current form goes alone, and Flapdoodle only waits for the process
 * to exit, destroying it if it does not. If the command fails, Flapdoodle's own stop runs.
 *
 * cedar-test-support-library's EmbeddedCedarMongo stops its server the same way. This module starts
 * mongod directly rather than depend on that library.
 */
final class EmbeddedMongodShutdown {

  private EmbeddedMongodShutdown() {
  }

  static void close(TransitionWalker.ReachedState<RunningMongodProcess> process) {
    RunningMongodProcess mongod = process.current();
    ServerAddress address = mongod.getServerAddress();
    try {
      InetAddress host = InetAddress.getByName(address.getHost());
      if (Mongod.sendShutdown(host, address.getPort())) {
        mongod.shutDownCommandAlreadyExecuted();
      }
    } catch (UnknownHostException e) {
      // Flapdoodle's own stop runs when the process is closed
    }
    process.close();
  }
}
