package com.kiosk.backend;

import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

final class SqlBackupReader {
  private static final int MAX_BYTES = 20 * 1024 * 1024;
  private static final Map<String, String> SCHEMAS = Map.of(
      "kiosk_export_sales", "owner_id TEXT, access_id TEXT, sale_id TEXT, server_transaction_id TEXT, created_at_utc TEXT, status TEXT, items_json TEXT",
      "kiosk_export_presence", "owner_id TEXT, access_id TEXT, presence_id TEXT, presence_json TEXT",
      "kiosk_export_location_events", "owner_id TEXT, access_id TEXT, event_id TEXT, captured_at_utc TEXT, latitude TEXT, longitude TEXT, accuracy_meters TEXT, source TEXT, mock_location TEXT, device_id TEXT, sequence_number TEXT");
  private static final Pattern CREATE = Pattern.compile("CREATE TABLE (kiosk_export_[a-z_]+) \\(([^;]+)\\)", Pattern.CASE_INSENSITIVE);
  private static final Pattern INSERT = Pattern.compile("INSERT INTO (kiosk_export_[a-z_]+) \\(([^)]+)\\) VALUES \\((.*)\\)", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

  static Map<String, List<Map<String, String>>> read(List<MultipartFile> files) throws IOException {
    if (files.isEmpty() || files.size() > 2) throw invalid("Select one ZIP or both sales and presence SQL files.");
    Map<String, byte[]> contents = new LinkedHashMap<>();
    int total = 0;
    for (MultipartFile file : files) {
      String name = Objects.toString(file.getOriginalFilename(), "").toLowerCase(Locale.ROOT);
      if (name.endsWith(".zip")) {
        if (files.size() != 1) throw invalid("Select only the ZIP file.");
        try (var zip = new ZipInputStream(file.getInputStream())) {
          for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
            if (!Set.of("sales.sql", "presence.sql").contains(entry.getName())) {
              throw invalid("The ZIP must contain only sales.sql and presence.sql.");
            }
            byte[] bytes = zip.readNBytes(MAX_BYTES - total + 1);
            total += bytes.length;
            if (total > MAX_BYTES) throw invalid("Backup exceeds 20 MB when extracted.");
            if (contents.putIfAbsent(entry.getName(), bytes) != null) throw invalid("Duplicate ZIP entry.");
          }
        }
      } else {
        if (!name.endsWith(".sql")) throw invalid("Use the SQL files or ZIP exported by the app.");
        byte[] bytes;
        try (var input = file.getInputStream()) {
          bytes = input.readNBytes(MAX_BYTES - total + 1);
        }
        total += bytes.length;
        if (total > MAX_BYTES) throw invalid("Backup exceeds 20 MB.");
        if (contents.putIfAbsent(name, bytes) != null) throw invalid("Duplicate SQL file.");
      }
    }
    Map<String, List<Map<String, String>>> rows = new HashMap<>();
    Set<String> declared = new HashSet<>();
    for (byte[] bytes : contents.values()) {
      String sql;
      try {
        sql = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString().replaceFirst("^\\uFEFF", "");
      } catch (CharacterCodingException error) {
        throw invalid("SQL files must use UTF-8.");
      }
      for (String statement : split(sql, ';')) {
        if (statement.isBlank()) continue;
        var create = CREATE.matcher(statement.trim());
        if (create.matches()) {
          String table = create.group(1).toLowerCase(Locale.ROOT);
          String expected = SCHEMAS.get(table);
          if (expected == null || !normalize(expected).equals(normalize(create.group(2))) || !declared.add(table)) {
            throw invalid("Unexpected or duplicate export table.");
          }
          rows.putIfAbsent(table, new ArrayList<>());
          continue;
        }
        var insert = INSERT.matcher(statement.trim());
        if (!insert.matches()) throw invalid("Only Kiosk export table definitions and data inserts are accepted.");
        String table = insert.group(1).toLowerCase(Locale.ROOT);
        String schema = SCHEMAS.get(table);
        if (schema == null) throw invalid("Unexpected export table.");
        List<String> columns = Arrays.stream(schema.split(", ")).map(column -> column.split(" ")[0]).toList();
        List<String> actual = Arrays.stream(insert.group(2).split(",")).map(String::trim).toList();
        if (!columns.equals(actual)) throw invalid("Unexpected export columns.");
        List<String> values = split(insert.group(3), ',');
        if (values.size() != columns.size()) throw invalid("Invalid number of SQL values.");
        Map<String, String> row = new HashMap<>();
        for (int index = 0; index < columns.size(); index++) row.put(columns.get(index), value(values.get(index)));
        rows.computeIfAbsent(table, ignored -> new ArrayList<>()).add(row);
      }
    }
    Set<String> required = Set.of("kiosk_export_sales", "kiosk_export_presence");
    if (!declared.containsAll(required) || !SCHEMAS.keySet().containsAll(declared)) throw invalid("Include sales.sql and presence.sql together.");
    rows.putIfAbsent("kiosk_export_location_events", new ArrayList<>());
    return rows;
  }

  private static String normalize(String text) {
    return text.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
  }

  private static List<String> split(String text, char delimiter) {
    List<String> parts = new ArrayList<>();
    boolean quoted = false;
    int start = 0;
    for (int index = 0; index < text.length(); index++) {
      char current = text.charAt(index);
      if (current == '\'') {
        if (quoted && index + 1 < text.length() && text.charAt(index + 1) == '\'') index++;
        else quoted = !quoted;
      } else if (current == delimiter && !quoted) {
        parts.add(text.substring(start, index));
        start = index + 1;
      }
    }
    if (quoted) throw invalid("Unclosed SQL string.");
    parts.add(text.substring(start));
    return parts;
  }

  private static String value(String raw) {
    String text = raw.trim();
    if (text.equalsIgnoreCase("NULL")) return null;
    if (text.matches("-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?")) return text;
    if (text.matches("(?s)'(?:[^']|'')*'")) return text.substring(1, text.length() - 1).replace("''", "'");
    throw invalid("Only literal values are allowed in SQL imports.");
  }

  static IllegalArgumentException invalid(String message) {
    return new IllegalArgumentException(message);
  }
}
