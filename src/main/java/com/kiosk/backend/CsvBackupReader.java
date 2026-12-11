package com.kiosk.backend;

import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Reads the single-file, UTF-8 CSV return format produced by the mobile app. */
final class CsvBackupReader {
  private static final int MAX_BYTES = 20 * 1024 * 1024;
  private static final List<String> COLUMNS = List.of(
      "record_type", "owner_id", "access_id", "sale_id", "server_transaction_id", "created_at_utc", "status", "items_json",
      "presence_id", "presence_json", "event_id", "captured_at_utc", "latitude", "longitude", "accuracy_meters", "source", "mock_location", "device_id", "sequence_number");
  private static final Map<String, List<String>> FIELDS = Map.of(
      "sales", List.of("owner_id", "access_id", "sale_id", "server_transaction_id", "created_at_utc", "status", "items_json"),
      "presence", List.of("owner_id", "access_id", "presence_id", "presence_json"),
      "location_event", List.of("owner_id", "access_id", "event_id", "captured_at_utc", "latitude", "longitude", "accuracy_meters", "source", "mock_location", "device_id", "sequence_number"));

  static Map<String, List<Map<String, String>>> read(List<MultipartFile> files) throws IOException {
    if (files.size() != 1) throw invalid("Select one CSV file containing sales, presence, and location records.");
    MultipartFile file = files.get(0);
    String name = Objects.toString(file.getOriginalFilename(), "").toLowerCase(Locale.ROOT);
    if (!name.endsWith(".csv")) throw invalid("Only CSV files are accepted.");
    byte[] bytes;
    try (var input = file.getInputStream()) { bytes = input.readNBytes(MAX_BYTES + 1); }
    if (bytes.length > MAX_BYTES) throw invalid("CSV backup exceeds 20 MB.");
    String csv;
    try {
      csv = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes)).toString().replaceFirst("^\\uFEFF", "");
    } catch (CharacterCodingException error) { throw invalid("CSV files must use UTF-8."); }
    List<List<String>> records = parse(csv);
    if (records.isEmpty() || !records.get(0).equals(COLUMNS)) throw invalid("Unexpected CSV columns. Select a Kiosk sales and presence CSV export.");
    Map<String, List<Map<String, String>>> result = new HashMap<>();
    FIELDS.keySet().forEach(type -> result.put(table(type), new ArrayList<>()));
    for (int i = 1; i < records.size(); i++) {
      List<String> record = records.get(i);
      if (record.size() == 1 && record.get(0).isEmpty()) continue;
      if (record.size() != COLUMNS.size()) throw invalid("CSV row " + (i + 1) + " has an unexpected number of columns.");
      Map<String, String> values = new HashMap<>();
      for (int j = 0; j < COLUMNS.size(); j++) values.put(COLUMNS.get(j), record.get(j).isEmpty() ? null : record.get(j));
      String type = values.get("record_type");
      List<String> fields = FIELDS.get(type);
      if (fields == null) throw invalid("CSV row " + (i + 1) + " has an unknown record_type.");
      Map<String, String> row = new HashMap<>();
      for (String field : fields) row.put(field, values.get(field));
      result.get(table(type)).add(row);
    }
    return result;
  }

  private static String table(String type) {
    return switch (type) {
      case "sales" -> "kiosk_export_sales";
      case "presence" -> "kiosk_export_presence";
      default -> "kiosk_export_location_events";
    };
  }

  private static List<List<String>> parse(String text) {
    List<List<String>> rows = new ArrayList<>();
    List<String> row = new ArrayList<>();
    StringBuilder field = new StringBuilder();
    boolean quoted = false;
    boolean closedQuote = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (quoted) {
        if (c == '"') {
          if (i + 1 < text.length() && text.charAt(i + 1) == '"') { field.append('"'); i++; }
          else { quoted = false; closedQuote = true; }
        } else field.append(c);
      } else if (closedQuote && c != ',' && c != '\r' && c != '\n') {
        throw invalid("Invalid CSV quoting.");
      } else if (c == '"') {
        if (field.length() != 0 || closedQuote) throw invalid("Invalid CSV quoting.");
        quoted = true;
      } else if (c == ',') {
        row.add(field.toString()); field.setLength(0); closedQuote = false;
      } else if (c == '\r' || c == '\n') {
        if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
        row.add(field.toString()); field.setLength(0); closedQuote = false;
        rows.add(row); row = new ArrayList<>();
      } else field.append(c);
    }
    if (quoted) throw invalid("Unclosed quoted field in CSV.");
    if (field.length() > 0 || !row.isEmpty() || closedQuote) { row.add(field.toString()); rows.add(row); }
    return rows;
  }

  static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
}
