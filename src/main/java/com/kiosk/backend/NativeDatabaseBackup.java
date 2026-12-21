package com.kiosk.backend;

import org.postgresql.copy.CopyManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

final class NativeDatabaseBackup {
  private static final String IDENTIFIER = "(?:[a-z_][a-z0-9_]{0,62}|\"[a-z_][a-z0-9_]{0,62}\")";
  private static final String QUALIFIED = "(" + IDENTIFIER + ")\\.(" + IDENTIFIER + ")";
  private static final Pattern RELATION = Pattern.compile(QUALIFIED);
  private static final Pattern COPY = Pattern.compile("COPY " + QUALIFIED + " \\((.+)\\) FROM stdin;");
  private static final Pattern SEQUENCE = Pattern.compile(
      "SELECT pg_catalog\\.setval\\('" + QUALIFIED + "', (-?[0-9]+), (true|false)\\);");
  private static final Pattern SETTING = Pattern.compile("SET [a-z_]+ = [^;]+;");
  private static final Pattern RESTRICT = Pattern.compile("\\\\(?:un)?restrict [A-Za-z0-9]+");
  private static final long MAX_SQL_BYTES = 512L * 1024 * 1024;
  private record Relation(String schema, String name) {}
  private record SequenceState(long value, boolean called) {}

  private final Map<Relation, List<String>> sourceTables = new HashMap<>();
  private final Map<Relation, SequenceState> sourceSequences = new HashMap<>();
  private String sourceSchema;
  private String version;
  private int installedRank = Integer.MIN_VALUE;

  private NativeDatabaseBackup() {}

  static void decode(Path dump, Path script) throws IOException, InterruptedException {
    // Script mode runs offline. The resulting commands are parsed below and never executed.
    var tool = new ProcessBuilder("pg_restore", "--data-only", "--no-owner", "--no-privileges",
        "--exit-on-error", "--file=-", dump.toString())
        .redirectOutput(script.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
    tool.environment().clear();
    // Windows needs SystemRoot for the child process environment.
    if (System.getenv("SystemRoot") != null) tool.environment().put("SystemRoot", System.getenv("SystemRoot"));
    var process = tool.start();
    try {
      for (int attempts = 0; !process.waitFor(250, TimeUnit.MILLISECONDS); attempts++) {
        if (attempts >= 479 || Files.size(script) > MAX_SQL_BYTES) {
          throw new IOException("The expanded PostgreSQL backup is too large or took too long to read.");
        }
      }
      if (process.exitValue() != 0 || Files.size(script) > MAX_SQL_BYTES) {
        throw new IOException("PostgreSQL could not read this dump or it exceeds the restore limit.");
      }
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
        process.waitFor(5, TimeUnit.SECONDS);
      }
    }
  }

  static NativeDatabaseBackup inspect(Path script) throws IOException, SQLException {
    var backup = new NativeDatabaseBackup();
    backup.scan(script, null, Map.of());
    if (backup.version == null) throw new IOException("The dump does not contain the UDI database migration history.");
    return backup;
  }

  private record Plan(String command, boolean[] keep) {}

  void restore(Path script, Connection connection, String schema) throws IOException, SQLException {
    var tables = BackupDatabase.tables(connection, schema);
    var sequences = BackupDatabase.sequences(connection, schema);
    var copyCommands = new HashMap<Relation, Plan>();
    var preserved = new ArrayList<String>();
    for (String core : List.of("app_users", "super_admins", "locations", "products")) {
      if (!sourceTables.containsKey(sourceRelation(tables.get(core), schema))) {
        throw new IOException("Missing core UDI table: " + core);
      }
    }
    try (var columns = connection.prepareStatement("""
        SELECT attname FROM pg_attribute
        WHERE attrelid = to_regclass(?) AND attnum > 0 AND NOT attisdropped AND attgenerated = ''
        ORDER BY attnum
        """)) {
      for (String target : tables.values()) {
        var source = sourceRelation(target, schema);
        var expected = new ArrayList<String>();
        columns.setString(1, target);
        try (var rows = columns.executeQuery()) {
          while (rows.next()) expected.add(rows.getString(1));
        }
        var incoming = sourceTables.get(source);
        if (incoming == null) {
          // TRUNCATE must cover the entire FK graph. Retain target-only tables in this transaction.
          var temp = BackupDatabase.quote("udi_preserved_" + preserved.size());
          var names = expected.stream().map(BackupDatabase::quote).toList();
          String list = String.join(", ", names);
          try (var statement = connection.createStatement()) {
            statement.execute("CREATE TEMP TABLE " + temp + " ON COMMIT DROP AS SELECT " + list + " FROM " + target);
          }
          preserved.add("INSERT INTO " + target + " (" + list + ") OVERRIDING SYSTEM VALUE SELECT * FROM pg_temp." + temp);
          continue;
        }
        var shared = new ArrayList<String>();
        boolean[] keep = new boolean[incoming.size()];
        for (int i = 0; i < incoming.size(); i++) {
          String name = compatibleColumn(source.name(), incoming.get(i), expected);
          keep[i] = expected.contains(name);
          if (keep[i]) shared.add(BackupDatabase.quote(name));
        }
        if (shared.isEmpty()) throw new IOException("No compatible columns in " + target);
        String command = SqlDatabaseBackup.copyFrom(target + " (" + String.join(", ", shared) + ")");
        copyCommands.put(source, new Plan(command, shared.size() == incoming.size() ? null : keep));
      }
    }
    var metadata = new Properties();
    var iterator = sequences.entrySet().iterator();
    while (iterator.hasNext()) {
      var sequence = iterator.next();
      var target = sequence.getValue();
      var source = sourceSequences.get(sourceRelation(target.qualifiedName(), schema));
      if (source == null) {
        iterator.remove();
        continue;
      }
      long next;
      try {
        next = source.called() ? Math.addExact(source.value(), target.increment()) : source.value();
      } catch (ArithmeticException invalid) {
        throw new IOException("Invalid database sequence value.", invalid);
      }
      metadata.setProperty("sequence." + sequence.getKey(), Long.toString(next));
    }
    BackupRestore.restoreTables(connection, tables, sequences, metadata, copy -> {
      try (var statement = connection.createStatement()) {
        for (String insert : preserved) statement.execute(insert);
      }
      scan(script, copy, copyCommands);
    });
  }

  private Relation sourceRelation(String qualifiedTarget, String targetSchema) throws IOException {
    var match = RELATION.matcher(qualifiedTarget);
    if (!match.matches()) throw new IOException("Unexpected database relation.");
    var relation = relation(match.group(1), match.group(2));
    if (relation.schema().equals(targetSchema)) return new Relation(sourceSchema, relation.name());
    // V42 moved existing operations tables and their owned sequences out of the primary schema.
    if (relation.schema().equals("operations") && !sourceTables.containsKey(relation)
        && !sourceSequences.containsKey(relation)) return new Relation(sourceSchema, relation.name());
    return relation;
  }

  private static String compatibleColumn(String table, String column, List<String> expected) {
    if (expected.contains(column)) return column;
    String previousPcs = switch (table) {
      case "back_office_location_stock" -> "loose_minis";
      case "back_office_transfers" -> "loose_units";
      default -> null;
    };
    if (previousPcs != null) {
      if (column.equals(previousPcs) && expected.contains("pcs")) return "pcs";
      if (column.equals("pcs") && expected.contains(previousPcs)) return previousPcs;
    }
    // V49 renamed the existing carton quantities without changing their meaning.
    String previous = table.equals("products") ? "units_per_box" : "boxes";
    String current = table.equals("products") ? "units_per_carton" : "cartons";
    if (table.equals("products") || Set.of("back_office_stock", "back_office_location_stock", "back_office_transfers").contains(table)) {
      if (column.equals(previous) && expected.contains(current)) return current;
      if (column.equals(current) && expected.contains(previous)) return previous;
    }
    return column;
  }

  private void scan(Path script, CopyManager copy, Map<Relation, Plan> commands) throws IOException, SQLException {
    boolean utf8 = false;
    try (var sql = Files.newBufferedReader(script)) {
      for (String line; (line = sql.readLine()) != null; ) {
        if (line.isBlank() || line.startsWith("--") || RESTRICT.matcher(line).matches()
            || line.equals("SELECT pg_catalog.set_config('search_path', '', false);")) continue;
        if (SETTING.matcher(line).matches()) {
          if (line.equals("SET client_encoding = 'UTF8';")) utf8 = true;
          continue;
        }
        var table = COPY.matcher(line);
        var sequence = SEQUENCE.matcher(line);
        if (utf8 && table.matches()) {
          var relation = relation(table.group(1), table.group(2));
          if (copy != null) {
            var plan = commands.get(relation);
            if (plan == null) SqlDatabaseBackup.readRows(sql, null, null);
            else SqlDatabaseBackup.readRows(sql, copy, plan.command(), plan.keep());
            continue;
          }
          var names = table.group(3).split(", ", -1);
          for (String name : names) if (!name.matches(IDENTIFIER)) throw new IOException("Invalid dump column.");
          var columns = Arrays.stream(names).map(NativeDatabaseBackup::unquote).toList();
          if (new HashSet<>(columns).size() != columns.size()) throw new IOException("Duplicate dump column.");
          if (sourceTables.putIfAbsent(relation, columns) != null) throw new IOException("Duplicate table data in dump.");
          if (relation.name().equals("flyway_schema_history")) {
            readHistory(sql, relation, columns);
          } else {
            SqlDatabaseBackup.readRows(sql, null, null);
          }
        } else if (utf8 && sequence.matches()) {
          if (copy == null) {
            var name = relation(sequence.group(1), sequence.group(2));
            try {
              var value = new SequenceState(Long.parseLong(sequence.group(3)), Boolean.parseBoolean(sequence.group(4)));
              if (sourceSequences.putIfAbsent(name, value) != null) throw new IOException("Duplicate sequence in dump.");
            } catch (NumberFormatException invalid) {
              throw new IOException("Invalid sequence value in dump.", invalid);
            }
          }
        } else {
          throw new IOException("The dump must contain UTF-8 PostgreSQL COPY data.");
        }
      }
    }
  }

  private void readHistory(BufferedReader sql, Relation relation, List<String> columns) throws IOException {
    if (sourceSchema != null) throw new IOException("The dump contains multiple Flyway histories.");
    sourceSchema = relation.schema();
    int rank = columns.indexOf("installed_rank");
    int versionColumn = columns.indexOf("version");
    int success = columns.indexOf("success");
    if (rank < 0 || versionColumn < 0 || success < 0) throw new IOException("Invalid UDI migration history.");
    for (String line; (line = sql.readLine()) != null; ) {
      if (line.equals("\\.")) return;
      var values = line.split("\\t", -1);
      if (values.length != columns.size()) throw new IOException("Invalid UDI migration history.");
      if (!values[success].equals("t") || !values[versionColumn].matches("[0-9]+(?:\\.[0-9]+)*")) continue;
      try {
        int rowRank = Integer.parseInt(values[rank]);
        if (rowRank > installedRank) {
          installedRank = rowRank;
          version = values[versionColumn];
        }
      } catch (NumberFormatException invalid) {
        throw new IOException("Invalid UDI migration history.", invalid);
      }
    }
    throw new IOException("The dump ended inside the UDI migration history.");
  }

  private static Relation relation(String schema, String name) {
    return new Relation(unquote(schema), unquote(name));
  }

  private static String unquote(String name) {
    return name.replace("\"", "");
  }
}
