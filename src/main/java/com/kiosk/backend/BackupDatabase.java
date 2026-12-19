package com.kiosk.backend;

import org.flywaydb.core.api.MigrationVersion;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

final class BackupDatabase {
  static final Pattern PHOTO = Pattern.compile(
      "images/(profile|work)/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}(?:-thumb)?\\.jpg");

  private BackupDatabase() {}

  static String quote(String identifier) {
    return "\"" + identifier.replace("\"", "\"\"") + "\"";
  }

  static String name(String schema, String identifier) {
    return quote(schema) + "." + quote(identifier);
  }

  static Map<String, String> tables(Connection connection, String schema) throws SQLException {
    var tables = new LinkedHashMap<String, String>();
    try (var query = connection.prepareStatement("""
        SELECT tablename FROM pg_tables
        WHERE schemaname = ? AND tablename NOT IN ('flyway_schema_history', 'uploaded_backup')
        ORDER BY tablename
        """)) {
      query.setString(1, schema);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          String table = rows.getString(1);
          tables.put(table, name(schema, table));
        }
      }
    }
    if (MigrationVersion.fromVersion(version(connection, schema)).compareTo(MigrationVersion.fromVersion("36")) >= 0) {
      tables.put("finance_imports", name("finance", "finance_imports"));
      tables.put("finance_entries", name("finance", "finance_entries"));
      tables.put("finance_daily", name("finance", "finance_daily"));
    }
    if (MigrationVersion.fromVersion(version(connection, schema)).compareTo(MigrationVersion.fromVersion("38")) >= 0) {
      tables.put("field_counters", name("field_ops", "counters"));
      tables.put("field_activities", name("field_ops", "activities"));
    }
    return tables;
  }

  static Map<String, Long> sequences(Connection connection, String schema) throws SQLException {
    var sequences = new LinkedHashMap<String, Long>();
    try (var query = connection.prepareStatement("""
        SELECT sequencename, increment_by FROM pg_sequences WHERE schemaname = ? ORDER BY sequencename
        """)) {
      query.setString(1, schema);
      try (var rows = query.executeQuery()) {
        while (rows.next()) sequences.put(rows.getString(1), rows.getLong(2));
      }
    }
    return sequences;
  }

  static String version(Connection connection, String schema) throws SQLException {
    try (var query = connection.createStatement();
         var rows = query.executeQuery("SELECT version FROM " + name(schema, "flyway_schema_history")
             + " WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1")) {
      if (!rows.next()) throw new SQLException("The database has no installed Flyway version.");
      return rows.getString(1);
    }
  }
}
