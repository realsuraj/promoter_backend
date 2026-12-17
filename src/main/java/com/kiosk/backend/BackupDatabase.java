package com.kiosk.backend;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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

  static List<String> tables(Connection connection, String schema) throws SQLException {
    var tables = new ArrayList<String>();
    try (var query = connection.prepareStatement("""
        SELECT tablename FROM pg_tables
        WHERE schemaname = ? AND tablename NOT IN ('flyway_schema_history', 'uploaded_backup')
        ORDER BY tablename
        """)) {
      query.setString(1, schema);
      try (var rows = query.executeQuery()) {
        while (rows.next()) tables.add(rows.getString(1));
      }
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
