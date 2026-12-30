package org.metadatacenter.util.test;

import ch.vorburger.exec.ManagedProcess;
import ch.vorburger.exec.ManagedProcessBuilder;
import ch.vorburger.exec.ManagedProcessException;
import ch.vorburger.mariadb4j.DB;
import ch.vorburger.mariadb4j.DBConfiguration;
import ch.vorburger.mariadb4j.DBConfigurationBuilder;
import org.metadatacenter.config.environment.CedarEnvironmentSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * An in-process MariaDB for integration tests, replacing the live MySQL. Note the stand-in is
 * MariaDB 11 while the deployment runs MySQL 8 (cedar-infra-mysql): protocol- and
 * dialect-compatible for the Hibernate-managed schemas tested here, but not the identical
 * engine; MariaDB4j ships no MySQL binaries. Call
 * startAndRedirectEnvironment from a static initializer, before DropwizardTestSupport starts the
 * application: it boots the embedded server on a random port (so it can never collide with, or
 * write into, a real MySQL) and redirects the CEDAR MySQL environment variables for the given
 * prefix - CEDAR_MESSAGING_MYSQL for the messaging store, CEDAR_LOG_MYSQL for the application
 * log store. The database is created by the connector (createDatabaseIfNotExist) and the schema
 * by Hibernate (hbm2ddl auto-update), so no external DDL is involved.
 *
 * The platform database binaries come from an OS-activated profile in the consumer's pom
 * (mariaDB4j-db-macos-arm64 / -linux64 / -winx64), since profiles do not travel with
 * dependencies.
 */
public final class EmbeddedCedarMySql {

  private static final int START_ATTEMPTS = 3;

  private static @Nullable DB db;

  private EmbeddedCedarMySql() {
  }

  public static synchronized void startAndRedirectEnvironment(String envPrefix, Map<String, String> extraEnvironment) {
    if (db == null) {
      db = startOnAFreePort();
    }
    Map<String, String> environment = new HashMap<>(CedarEnvironmentSource.getAll());
    environment.put(envPrefix + "_HOST", "127.0.0.1");
    environment.put(envPrefix + "_PORT", String.valueOf(db.getConfiguration().getPort()));
    environment.put(envPrefix + "_USER", "root");
    environment.put(envPrefix + "_PASSWORD", "");
    // The in-process MariaDB4j binary starts without TLS certificates, so tests running against it
    // explicitly opt out of the verified-TLS defaults in cedar-main.yml unless extraEnvironment
    // overrides these settings.
    environment.put("CEDAR_MYSQL_SSL_MODE", "DISABLED");
    environment.put("CEDAR_MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL", "true");
    environment.putAll(extraEnvironment);
    CedarEnvironmentSource.setOverride(environment);
  }

  /**
   * MariaDB4j finds a free port by binding one and releasing it, and the server binds it later, so
   * another process can take it in between. A failed start is therefore retried, each time on a port
   * found afresh, and its directories are removed.
   */
  private static DB startOnAFreePort() {
    IllegalStateException failure = null;
    for (int attempt = 1; attempt <= START_ATTEMPTS; attempt++) {
      DB candidate = null;
      try {
        DBConfigurationBuilder configuration = DBConfigurationBuilder.newBuilder();
        // Maven reactor workers share java.io.tmpdir, but must never unpack or
        // delete another test JVM's database binaries or writable store.
        configuration.setBaseDir(Files.createTempDirectory("mdb-base-").toFile());
        configuration.setDataDir(Files.createTempDirectory("mdb-data-").toFile());
        // Every starting server, the install's bootstrap server among them,
        // deletes each #sql file in its temporary directory. Each instance
        // therefore needs its own temporary directory.
        configuration.setTmpDir(Files.createTempDirectory("mdb-tmp-").toString());
        configuration.setDeletingTemporaryBaseAndDataDirsOnShutdown(true);
        configuration.addArg("--bind-address=127.0.0.1");
        configuration.setPort(0); // 0 picks a free port
        candidate = PrivateTemporaryDirectoryDB.create(configuration.build());
        candidate.start();
        return candidate;
      } catch (Exception e) {
        failure = new IllegalStateException("Could not start the embedded MariaDB (attempt " + attempt + " of "
            + START_ATTEMPTS + ")", e);
        stopQuietly(candidate);
      }
    }
    throw failure;
  }

  private static void stopQuietly(@Nullable DB candidate) {
    if (candidate == null) {
      return;
    }
    try {
      candidate.stop();
    } catch (Exception ignored) {
      // A server that never started has nothing to stop.
    }
  }

  static synchronized void stop() {
    if (db == null) {
      return;
    }
    try {
      db.stop();
    } catch (Exception e) {
      throw new IllegalStateException("Could not stop the embedded MariaDB", e);
    } finally {
      db = null;
    }
  }

  /**
   * The mariaDB4j version whose install command {@link PrivateTemporaryDirectoryDB} copies. EmbeddedCedarMySqlTest
   * fails when the classpath carries another version, so whoever upgrades mariaDB4j rechecks the copy.
   */
  static final String COPIED_FROM_MARIADB4J_VERSION = "3.3.1";

  /**
   * mariaDB4j passes the configured temporary directory to the server, but runs mariadb-install-db without one. The
   * install's bootstrap server then uses TMPDIR, or /tmp when TMPDIR is unset, and every test JVM of a build shares
   * that directory. This database sets TMPDIR to the configured directory for the install. Otherwise the install
   * command is the one that {@link DB#createDBInstallProcess()} builds in mariaDB4j
   * {@value EmbeddedCedarMySql#COPIED_FROM_MARIADB4J_VERSION}.
   */
  private static final class PrivateTemporaryDirectoryDB extends DB {

    private PrivateTemporaryDirectoryDB(DBConfiguration configuration) {
      super(configuration);
    }

    /**
     * Creates the database and prepares its directories, as {@link DB#newEmbeddedDB(DBConfiguration)}
     * does, and gives it an installed data directory: a copy of the template when one exists, a new
     * install otherwise.
     */
    static DB create(DBConfiguration configuration) throws ManagedProcessException {
      PrivateTemporaryDirectoryDB db = new PrivateTemporaryDirectoryDB(configuration);
      db.prepareDirectories();
      db.unpackEmbeddedDb();
      db.installOrCopyTemplate();
      return db;
    }

    /**
     * Installs the data directory once per temporary directory and binary version, and gives every
     * later JVM a copy. Running mariadb-install-db took each test JVM that needed MySQL from a few to
     * forty seconds, and copying the installed directory takes well under one. The first JVM installs
     * into its own data directory as before and then keeps a copy as the template; a lock file keeps a
     * second JVM from reading a template that is still being written.
     */
    private void installOrCopyTemplate() throws ManagedProcessException {
      String version = configuration.getBinariesClassPathLocation().replaceAll("[^A-Za-z0-9.-]", "_");
      Path temporary = Path.of(System.getProperty("java.io.tmpdir"));
      Path template = temporary.resolve("cedar-mariadb-data-" + version);
      Path ready = temporary.resolve("cedar-mariadb-data-" + version + ".ready");
      Path dataDir = configuration.getDataDir().toPath();
      try (FileChannel lockFile = FileChannel.open(temporary.resolve("cedar-mariadb-data-" + version + ".lock"),
          StandardOpenOption.CREATE, StandardOpenOption.WRITE);
           FileLock ignored = lockFile.lock()) {
        if (Files.exists(ready)) {
          copyTree(template, dataDir);
          return;
        }
        install();
        deleteTree(template);
        copyTree(dataDir, template);
        Files.createFile(ready);
      } catch (IOException e) {
        throw new ManagedProcessException("Could not install or copy the MariaDB data directory", e);
      }
    }

    private static void copyTree(Path source, Path target) throws IOException {
      try (Stream<Path> paths = Files.walk(source)) {
        for (Path path : (Iterable<Path>) paths::iterator) {
          Path copy = target.resolve(source.relativize(path).toString());
          if (Files.isDirectory(path)) {
            Files.createDirectories(copy);
          } else {
            Files.copy(path, copy, StandardCopyOption.REPLACE_EXISTING);
          }
        }
      }
    }

    private static void deleteTree(Path root) throws IOException {
      if (!Files.exists(root)) {
        return;
      }
      try (Stream<Path> paths = Files.walk(root)) {
        for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
          Files.delete(path);
        }
      }
    }

    @Override
    protected ManagedProcess createDBInstallProcess() throws ManagedProcessException, IOException {
      if (configuration.isWindows()) {
        return super.createDBInstallProcess();
      }
      ManagedProcessBuilder builder =
          new ManagedProcessBuilder(configuration.getExecutable(DBConfiguration.Executable.InstallDB));
      builder.setOutputStreamLogDispatcher(getOutputStreamLogDispatcher("mysql_install_db"));
      builder.getEnvironment().put(configuration.getOSLibraryEnvironmentVarName(),
          configuration.getLibDir().getAbsolutePath());
      builder.getEnvironment().put("TMPDIR", configuration.getTmpDir().getAbsolutePath());
      builder.setWorkingDirectory(configuration.getBaseDir());
      builder.addFileArgument("--datadir", configuration.getDataDir());
      builder.addFileArgument("--basedir", configuration.getBaseDir());
      builder.addArgument("--no-defaults");
      builder.addArgument("--force");
      builder.addArgument("--skip-name-resolve");
      return builder.build();
    }
  }

}
