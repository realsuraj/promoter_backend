package com.kiosk.backend;

import org.postgresql.Driver;
import org.postgresql.PGProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

@Component
final class PostgresBackup {
  private final DataSource database;
  private final String password;

  PostgresBackup(DataSource database, @Value("${spring.datasource.password:}") String password) {
    this.database = database;
    this.password = password;
  }

  void write(Path archive) throws IOException, InterruptedException {
    ProcessBuilder dump;
    try (var connection = database.getConnection()) {
      String schema = connection.getSchema();
      if (schema == null || !schema.matches("[a-z_][a-z0-9_]{0,62}")) {
        throw new IOException("The UDI database schema is unavailable.");
      }
      var metadata = connection.getMetaData();
      var settings = Driver.parseURL(metadata.getURL(), new Properties());
      if (settings == null) throw new IOException("The PostgreSQL connection settings are unavailable.");
      var command = new ArrayList<>(List.of("pg_dump", "--format=custom", "--encoding=UTF8",
          "--strict-names", "--no-password", "--lock-wait-timeout=30s", "--file=" + archive,
          "--exclude-table-data=" + schema + ".uploaded_backup"));
      for (String applicationSchema : schemas(connection, schema)) {
        command.add("--schema=" + applicationSchema);
      }
      dump = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
          .redirectError(ProcessBuilder.Redirect.DISCARD);
      configure(dump.environment(), settings, connection.getCatalog(), metadata.getUserName());
    } catch (SQLException failure) {
      throw new IOException("Could not read the PostgreSQL backup settings.", failure);
    }
    run(dump);
  }

  private static LinkedHashSet<String> schemas(Connection connection, String primary) throws SQLException {
    var schemas = new LinkedHashSet<String>();
    schemas.add(primary);
    try (var statement = connection.createStatement();
         var rows = statement.executeQuery("""
             SELECT nspname FROM pg_namespace WHERE nspname IN ('operations', 'finance', 'field_ops') ORDER BY nspname
             """)) {
      while (rows.next()) schemas.add(rows.getString(1));
    }
    return schemas;
  }

  private void configure(Map<String, String> environment, Properties settings, String databaseName, String user) {
    environment.keySet().removeIf(key -> key.regionMatches(true, 0, "PG", 0, 2));
    environment.put("PGHOST", PGProperty.PG_HOST.getOrDefault(settings).replace("[", "").replace("]", ""));
    environment.put("PGPORT", PGProperty.PG_PORT.getOrDefault(settings));
    environment.put("PGDATABASE", databaseName);
    environment.put("PGUSER", user);
    environment.put("PGPASSWORD", settings.getProperty("password", password));
    environment.put("PGCONNECT_TIMEOUT", "15");
    var tls = Map.of("sslmode", "PGSSLMODE", "sslcert", "PGSSLCERT",
        "sslkey", "PGSSLKEY", "sslrootcert", "PGSSLROOTCERT");
    tls.forEach((jdbc, libpq) -> {
      String value = settings.getProperty(jdbc);
      if (value != null && !value.isEmpty()) environment.put(libpq, value);
    });
    String ssl = settings.getProperty("ssl");
    if (!environment.containsKey("PGSSLMODE") && ssl != null && (ssl.isEmpty() || Boolean.parseBoolean(ssl))) {
      environment.put("PGSSLMODE", "verify-full");
    }
  }

  private static void run(ProcessBuilder dump) throws IOException, InterruptedException {
    var process = dump.start();
    try {
      if (!process.waitFor(10, TimeUnit.MINUTES)) throw new IOException("The PostgreSQL backup timed out.");
      if (process.exitValue() != 0) throw new IOException("pg_dump failed with exit code " + process.exitValue() + ".");
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
        process.waitFor(5, TimeUnit.SECONDS);
      }
    }
  }
}
