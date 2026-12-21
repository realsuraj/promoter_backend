package com.kiosk.backend;

import org.flywaydb.core.Flyway;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyManager;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Map;
import java.util.Properties;
import java.util.zip.ZipFile;

final class BackupRestore {
  private BackupRestore() {}

  static void run(String[] args) throws IOException, SQLException {
    if (args.length != 2) {
      throw new IllegalArgumentException("Usage: java -jar kiosk-backend.jar restore-backup BACKUP.zip");
    }
    String url = requiredEnv("DATABASE_URL");
    String user = requiredEnv("DATABASE_USER");
    String password = requiredEnv("DATABASE_PASSWORD");

    try (var zip = new ZipFile(args[1])) {
      var backup = DatabaseBackupZip.inspect(zip);
      if (backup.nativeDump() != null) throw new IOException("Use pg_restore in an empty recovery database for native PostgreSQL dumps.");
      String schema = backup.metadata().getProperty("schema");
      String version = backup.metadata().getProperty("version");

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
          restoreTables(connection, zip, backup, schema, version);
          connection.commit();
        } catch (IOException | SQLException | RuntimeException failure) {
          connection.rollback();
          throw failure;
        }
      }
    }
    System.out.println("Kiosk database restored.");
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

  private static Map<String, String> validateTables(Connection connection, DatabaseBackupZip backup, String schema, String version)
      throws SQLException, IOException {
    if (!version.equals(BackupDatabase.version(connection, schema))) {
      throw new IOException("The backup migration version is unavailable in this backend build.");
    }
    var tables = BackupDatabase.tables(connection, schema);
    if (backup.sql() == null && (backup.legacy().size() != tables.size() + 1
        || tables.keySet().stream().anyMatch(table -> backup.table(table) == null))) {
      throw new IOException("Backup tables do not match the migrated schema.");
    }
    return tables;
  }

  static void restoreTables(Connection connection, ZipFile zip, DatabaseBackupZip backup,
                            String schema, String version) throws SQLException, IOException {
    var tables = validateTables(connection, backup, schema, version);
    var sequences = BackupDatabase.sequences(connection, schema);
    var metadata = backup.metadata();
    restoreTables(connection, tables, sequences, metadata, copy -> {
      if (backup.sql() != null) {
        try (var reader = DatabaseBackupZip.sqlReader(zip, backup.sql())) {
          SqlDatabaseBackup.readHeader(reader);
          SqlDatabaseBackup.readData(reader, metadata, tables, sequences, schema, copy);
        }
      } else {
        for (var table : tables.entrySet()) {
          try (var csv = DatabaseBackupZip.entryStream(zip, backup.table(table.getKey()))) {
            copy.copyIn("COPY " + table.getValue()
                + " FROM STDIN WITH (FORMAT CSV, HEADER TRUE, ENCODING 'UTF8')", csv);
          }
        }
      }
    });
  }

  @FunctionalInterface
  interface LoadTables {
    void copy(CopyManager copy) throws IOException, SQLException;
  }

  static void restoreTables(Connection connection, Map<String, String> tables,
                            Map<String, BackupDatabase.Sequence> sequences, Properties metadata, LoadTables loader)
      throws SQLException, IOException {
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
      loader.copy(copy);
      statement.execute("SET CONSTRAINTS ALL IMMEDIATE");
      if (stockTable != null) statement.execute("ALTER TABLE " + stockTable + " ENABLE TRIGGER kiosk_stock_history_trigger");
      if (historyTable != null) statement.execute("ALTER TABLE " + historyTable + " ENABLE TRIGGER kiosk_daily_stock_trigger");
      for (String key : foreignKeys) statement.execute(key + " NOT DEFERRABLE");
      for (var sequence : sequences.entrySet()) {
        long next;
        try {
          next = Long.parseLong(metadata.getProperty("sequence." + sequence.getKey()));
        } catch (NumberFormatException invalid) {
          throw new IOException("Missing or invalid backup sequence value.", invalid);
        }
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
