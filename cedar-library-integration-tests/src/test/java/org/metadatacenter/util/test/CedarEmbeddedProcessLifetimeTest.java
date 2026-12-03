package org.metadatacenter.util.test;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.config.environment.CedarEnvironmentSource;

import java.io.IOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the launcher-session listener in a JVM of its own, which starts real embedded Mongo and
 * MariaDB children and then opens and closes two sessions, as a mutation tester does for two test
 * units. By default the first close stops both children. With
 * {@value CedarEmbeddedProcessSessionListener#KEEP_ACROSS_SESSIONS} set, both survive every close
 * and stop when the JVM exits, so no database process outlives it.
 */
@Tag("integration")
class CedarEmbeddedProcessLifetimeTest {

  private static final String MYSQL_PREFIX = "CEDAR_MESSAGING_MYSQL";

  @ParameterizedTest @ValueSource(booleans = {false, true})
  @Timeout(value = 4, unit = TimeUnit.MINUTES)
  void theChildrenLiveAsLongAsTheModeSaysAndNeverOutliveTheJvm(boolean keep, @TempDir Path directory) throws Exception {
    Path report = directory.resolve("report.txt");
    String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    Process jvm = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-D" + CedarEmbeddedProcessSessionListener.KEEP_ACROSS_SESSIONS + "=" + keep,
        "-cp", classPath, Child.class.getName(), report.toString())
        .redirectErrorStream(true)
        .redirectOutput(directory.resolve("child.log").toFile())
        .start();
    try {
      while (!Files.exists(report) && jvm.isAlive()) {
        Thread.sleep(200);
      }
      assertTrue(Files.exists(report), () -> "the child JVM ended without a report:\n" + log(directory));
      List<String> lines = Files.readAllLines(report);
      int mongoPort = Integer.parseInt(lines.get(0));
      int mysqlPort = Integer.parseInt(lines.get(1));
      List<ProcessHandle> databases = jvm.descendants().filter(CedarEmbeddedProcessLifetimeTest::isDatabase).toList();

      assertEquals(keep, accepts(mongoPort), "Mongo after two closed sessions");
      assertEquals(keep, accepts(mysqlPort), "MariaDB after two closed sessions");
      assertEquals(keep ? 2 : 0, databases.size(), () -> "database children after two closed sessions: "
          + databases.stream().map(p -> p.info().command().orElse("?")).toList());

      jvm.getOutputStream().close();
      assertTrue(jvm.waitFor(60, TimeUnit.SECONDS), "the child JVM did not exit");
      assertEquals(0, jvm.exitValue(), () -> log(directory));
      for (ProcessHandle database : databases) {
        database.onExit().get(10, TimeUnit.SECONDS);
        assertFalse(database.isAlive(), database.info().command().orElse("?") + " outlived its JVM");
      }
      assertFalse(accepts(mongoPort), "Mongo after the JVM exited");
      assertFalse(accepts(mysqlPort), "MariaDB after the JVM exited");
    } finally {
      jvm.descendants().forEach(ProcessHandle::destroyForcibly);
      jvm.destroyForcibly();
    }
  }

  private static boolean isDatabase(ProcessHandle process) {
    String command = process.info().command().orElse("");
    String name = Path.of(command.isEmpty() ? "?" : command).getFileName().toString();
    return name.startsWith("mongod") || name.equals("mariadbd") || name.equals("mysqld");
  }

  private static boolean accepts(int port) {
    try (Socket ignored = new Socket("127.0.0.1", port)) {
      return true;
    } catch (IOException refused) {
      return false;
    }
  }

  private static String log(Path directory) {
    try {
      return Files.readString(directory.resolve("child.log"));
    } catch (IOException e) {
      return "(no child log: " + e + ")";
    }
  }

  /**
   * Starts both children inside a first session, closes it, opens and closes a second, and writes
   * the children's ports to the report. It then exits once its standard input closes.
   */
  public static final class Child {
    public static void main(String[] args) throws Exception {
      var listener = new CedarEmbeddedProcessSessionListener();
      listener.launcherSessionOpened(null);
      EmbeddedCedarMongo.startAndRedirectEnvironment();
      String mongoPort = CedarEnvironmentSource.get("CEDAR_MONGO_PORT");
      EmbeddedCedarMySql.startAndRedirectEnvironment(MYSQL_PREFIX, Map.of());
      String mysqlPort = CedarEnvironmentSource.get(MYSQL_PREFIX + "_PORT");
      listener.launcherSessionClosed(null);
      listener.launcherSessionOpened(null);
      listener.launcherSessionClosed(null);
      Path report = Path.of(args[0]);
      Path partial = Path.of(args[0] + ".partial");
      Files.write(partial, List.of(mongoPort, mysqlPort));
      Files.move(partial, report);
      while (System.in.read() != -1) {
        // Wait for the parent to close the stream.
      }
      System.exit(0);
    }
  }
}
