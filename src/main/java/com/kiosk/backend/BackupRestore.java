package com.kiosk.backend;

import org.flywaydb.core.Flyway;
import org.postgresql.PGConnection;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.zip.ZipFile;

final class BackupRestore {
  private static final String MANIFEST = "database/backup.properties";

  private BackupRestore() {}

  static void run(String[] args) throws IOException, SQLException {
    if (args.length != 3) {
      throw new IllegalArgumentException("Usage: java -jar kiosk-backend.jar restore-backup BACKUP.zip NEW_IMAGES_DIR");
    }
    var images = Path.of(args[2]).toAbsolutePath().normalize();
    if (Files.exists(images, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("Choose a photo directory that does not exist.");
    }
    String url = requiredEnv("DATABASE_URL");
    String user = requiredEnv("DATABASE_USER");
    String password = requiredEnv("DATABASE_PASSWORD");

    try (var zip = new ZipFile(args[1])) {
      var entries = new HashSet<String>();
      for (var entry : zip.stream().toList()) {
        String name = entry.getName();
        if (!entries.add(name) || (!MANIFEST.equals(name) && !name.matches("database/[a-z_][a-z0-9_]*\\.csv")
            && !BackupDatabase.PHOTO.matcher(name).matches())) {
          throw new IOException("Unexpected or duplicate backup entry: " + name);
        }
      }
      var manifest = new Properties();
      var manifestEntry = zip.getEntry(MANIFEST);
      if (manifestEntry == null) throw new IOException("Select a ZIP created by the Java backup exporter.");
      try (var input = zip.getInputStream(manifestEntry)) {
        manifest.load(input);
      }
      String schema = manifest.getProperty("schema", "");
      String version = manifest.getProperty("version", "");
      if (!"kiosk-csv-1".equals(manifest.getProperty("format")) || !schema.matches("[a-z_][a-z0-9_]{0,62}")
          || !version.matches("[0-9]+(?:\\.[0-9]+)*")) {
        throw new IOException("Invalid backup format, schema, or migration version.");
      }

      try (var connection = DriverManager.getConnection(url, user, password)) {
        try (var lock = connection.createStatement(); var acquired = lock.executeQuery(
            "SELECT pg_try_advisory_lock(458393092180731942)")) {
          acquired.next();
          if (!acquired.getBoolean(1)) throw new SQLException("A restore is already running in this database.");
        }
        requireEmptyDatabase(connection);
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema)
            .target(version).load().migrate();
        connection.setAutoCommit(false);
        try {
          restoreTables(connection, zip, entries, manifest, schema, version);
          if (images.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createDirectory(images, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
          } else {
            Files.createDirectory(images);
          }
          for (String name : entries) {
            if (!BackupDatabase.PHOTO.matcher(name).matches()) continue;
            var target = images.resolve(name.substring("images/".length()));
            Files.createDirectories(target.getParent());
            try (var input = zip.getInputStream(zip.getEntry(name))) {
              Files.copy(input, target);
            }
          }
          connection.commit();
        } catch (IOException | SQLException | RuntimeException failure) {
          connection.rollback();
          throw failure;
        }
      }
    }
    System.out.println("Kiosk tables and promoter photos restored. Photos: " + images);
  }

  private static void requireEmptyDatabase(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
         var existing = statement.executeQuery("""
             SELECT 1 FROM pg_namespace n LEFT JOIN pg_class c ON c.relnamespace = n.oid
             WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')
               AND n.nspname !~ '^pg_' AND (n.nspname <> 'public' OR c.oid IS NOT NULL)
             LIMIT 1
             """)) {
      if (existing.next()) throw new SQLException("Restore requires a fresh, empty PostgreSQL database.");
    }
  }

  static Map<String, String> validateTables(Connection connection, Set<String> entries, String schema, String version)
      throws SQLException, IOException {
    if (!version.equals(BackupDatabase.version(connection, schema))) {
      throw new IOException("The backup migration version is unavailable in this backend build.");
    }
    var tables = BackupDatabase.tables(connection, schema);
    var expected = new HashSet<String>();
    for (String table : tables.keySet()) expected.add("database/" + table + ".csv");
    var actual = new HashSet<>(entries);
    actual.removeIf(name -> !name.startsWith("database/") || MANIFEST.equals(name));
    if (!actual.equals(expected)) throw new IOException("Backup tables do not match the migrated schema.");
    return tables;
  }

  static void restoreTables(Connection connection, ZipFile zip, Set<String> entries,
                            Properties manifest, String schema, String version) throws SQLException, IOException {
    var tables = validateTables(connection, entries, schema, version);

    // Copy all tables in one transaction and validate their foreign keys before committing.
    var foreignKeys = new ArrayList<String>();
    try (var query = connection.prepareStatement("""
        SELECT n.nspname, c.relname, k.conname FROM pg_constraint k
        JOIN pg_class c ON c.oid = k.conrelid JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE k.contype = 'f' AND NOT k.condeferrable
        """)) {
      try (var keys = query.executeQuery()) {
        while (keys.next()) {
          String table = BackupDatabase.name(keys.getString(1), keys.getString(2));
          if (tables.containsValue(table)) foreignKeys.add("ALTER TABLE " + table
              + " ALTER CONSTRAINT " + BackupDatabase.quote(keys.getString(3)));
        }
      }
    }
    var copy = connection.unwrap(PGConnection.class).getCopyAPI();
    try (var statement = connection.createStatement()) {
      for (String key : foreignKeys) statement.execute(key + " DEFERRABLE INITIALLY IMMEDIATE");
      statement.execute("SET CONSTRAINTS ALL DEFERRED");
      statement.execute("TRUNCATE " + String.join(", ", tables.values()));
      String stockTable = tables.containsKey("kiosk_stock_history") ? tables.get("product_location_stock") : null;
      if (stockTable != null) statement.execute("ALTER TABLE " + stockTable + " DISABLE TRIGGER kiosk_stock_history_trigger");
      String historyTable = tables.containsKey("kiosk_daily_stock") ? tables.get("kiosk_stock_history") : null;
      if (historyTable != null) statement.execute("ALTER TABLE " + historyTable + " DISABLE TRIGGER kiosk_daily_stock_trigger");
      for (var table : tables.entrySet()) {
        try (var csv = zip.getInputStream(zip.getEntry("database/" + table.getKey() + ".csv"))) {
          copy.copyIn("COPY " + table.getValue()
              + " FROM STDIN WITH (FORMAT CSV, HEADER TRUE, ENCODING 'UTF8')", csv);
        }
      }
      statement.execute("SET CONSTRAINTS ALL IMMEDIATE");
      if (stockTable != null) statement.execute("ALTER TABLE " + stockTable + " ENABLE TRIGGER kiosk_stock_history_trigger");
      if (historyTable != null) statement.execute("ALTER TABLE " + historyTable + " ENABLE TRIGGER kiosk_daily_stock_trigger");
      for (String key : foreignKeys) statement.execute(key + " NOT DEFERRABLE");
      for (var sequence : BackupDatabase.sequences(connection, schema).entrySet()) {
        long next = Long.parseLong(manifest.getProperty("sequence." + sequence.getKey()));
        statement.execute("ALTER SEQUENCE " + sequence.getValue().qualifiedName() + " RESTART WITH " + next);
      }
    }
  }

  private static String requiredEnv(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank()) throw new IllegalArgumentException("Set " + name + " for the recovery database.");
    return value;
  }
}
