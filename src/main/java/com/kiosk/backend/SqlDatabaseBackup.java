package com.kiosk.backend;

import org.postgresql.copy.CopyManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

final class SqlDatabaseBackup {
  static final String ENTRY = "database.sql";
  static final String HEADER = "-- UDI PostgreSQL database backup v1";
  private static final String IDENTIFIER = "[a-z_][a-z0-9_]{0,62}";
  private static final String QUALIFIED = "\"(" + IDENTIFIER + ")\"\\.\"(" + IDENTIFIER + ")\"";
  private static final String COPY_OPTIONS = " FROM STDIN WITH (FORMAT TEXT, ENCODING 'UTF8')";
  private static final Pattern COPY = Pattern.compile("COPY " + QUALIFIED + Pattern.quote(COPY_OPTIONS) + ";");
  private static final Pattern SEQUENCE = Pattern.compile("ALTER SEQUENCE " + QUALIFIED + " RESTART WITH (-?[0-9]+);");

  private SqlDatabaseBackup() {}

  static void writeLine(OutputStream output, String line) throws IOException {
    output.write((line + "\n").getBytes(StandardCharsets.UTF_8));
  }

  static String copyFrom(String table) {
    return "COPY " + table + COPY_OPTIONS;
  }

  static Properties readHeader(BufferedReader sql) throws IOException {
    if (!HEADER.equals(sql.readLine())) throw new IOException("The ZIP must contain a UDI PostgreSQL backup.");
    var metadata = new Properties();
    metadata.setProperty("schema", value(sql.readLine(), "-- schema=", IDENTIFIER));
    metadata.setProperty("version", value(sql.readLine(), "-- version=", "[0-9]+(?:\\.[0-9]+)*"));
    return metadata;
  }

  static void readData(BufferedReader sql, Properties metadata, Map<String, String> tables,
                       Map<String, BackupDatabase.Sequence> sequences, String targetSchema, CopyManager copy)
      throws IOException, SQLException {
    var foundTables = new HashSet<String>();
    var foundSequences = new HashSet<String>();
    var sourceSchema = metadata.getProperty("schema");
    for (String line; (line = sql.readLine()) != null; ) {
      if (line.startsWith("-- table=") && foundSequences.isEmpty()) {
        String key = value(line, "-- table=", IDENTIFIER);
        var statement = COPY.matcher(requiredLine(sql));
        if (!foundTables.add(key) || !statement.matches()) throw new IOException("Invalid SQL backup table.");
        String target = tables == null ? null : tables.get(key);
        if (tables != null && !matchesTarget(statement.group(1), statement.group(2), sourceSchema, targetSchema, target)) {
          throw new IOException("Backup tables do not match the migrated schema.");
        }
        readRows(sql, copy, target == null ? null : copyFrom(target));
      } else {
        String key = value(line, "-- sequence=", IDENTIFIER);
        var statement = SEQUENCE.matcher(requiredLine(sql));
        if (!foundSequences.add(key) || !statement.matches()) throw new IOException("Invalid SQL backup sequence.");
        if (sequences != null) {
          var target = sequences.get(key);
          if (target == null || !matchesTarget(statement.group(1), statement.group(2), sourceSchema, targetSchema, target.qualifiedName())) {
            throw new IOException("Backup sequences do not match the migrated schema.");
          }
        }
        try {
          metadata.setProperty("sequence." + key, Long.toString(Long.parseLong(statement.group(3))));
        } catch (NumberFormatException invalid) {
          throw new IOException("Invalid SQL backup sequence value.", invalid);
        }
      }
    }
    if (foundTables.isEmpty() || (tables != null && !foundTables.equals(tables.keySet()))
        || (sequences != null && !foundSequences.equals(sequences.keySet()))) {
      throw new IOException("Backup tables or sequences do not match the migrated schema.");
    }
  }

  static void readRows(BufferedReader sql, CopyManager copy, String command) throws IOException, SQLException {
    readRows(sql, copy, command, null);
  }

  static void readRows(BufferedReader sql, CopyManager copy, String command, boolean[] keep) throws IOException, SQLException {
    var operation = command == null ? null : copy.copyIn(command);
    try {
      for (String row; !"\\.".equals(row = requiredLine(sql)); ) {
        if (operation != null) {
          if (keep != null) row = project(row, keep);
          byte[] bytes = (row + "\n").getBytes(StandardCharsets.UTF_8);
          operation.writeToCopy(bytes, 0, bytes.length);
        }
      }
      if (operation != null) operation.endCopy();
    } finally {
      if (operation != null && operation.isActive()) operation.cancelCopy();
    }
  }

  // COPY text escapes tabs and line breaks within values. Preserve all escapes and NULL markers.
  static String project(String row, boolean[] keep) throws IOException {
    String[] fields = row.split("\t", -1);
    if (fields.length != keep.length) throw new IOException("Incorrect number of fields in dump row.");
    var result = new java.util.StringJoiner("\t");
    for (int i = 0; i < keep.length; i++) if (keep[i]) result.add(fields[i]);
    return result.toString();
  }

  private static boolean matchesTarget(String schema, String table, String sourceSchema, String targetSchema, String target) {
    String qualified = BackupDatabase.name(schema, table);
    return qualified.equals(target)
        || (schema.equals(sourceSchema) && BackupDatabase.name(targetSchema, table).equals(target));
  }

  private static String requiredLine(BufferedReader sql) throws IOException {
    String line = sql.readLine();
    if (line == null) throw new IOException("The SQL backup ended unexpectedly.");
    return line;
  }

  private static String value(String line, String prefix, String pattern) throws IOException {
    if (line == null || !line.startsWith(prefix) || !line.substring(prefix.length()).matches(pattern)) {
      throw new IOException("The SQL backup contains invalid metadata or an unsupported statement.");
    }
    return line.substring(prefix.length());
  }
}
