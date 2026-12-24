package com.kiosk.backend;

import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.*;
import java.util.*;

final class FinanceFile {
  static final List<String> HEADERS = List.of("Source.Name", "DATE", "PARTY NAME", "PARTY CODE",
      "ITEM NAME", "ITEM CODE", "QUANTITY", "ALT. QUANTITY", "RATE", "VALUE", "VOUCHER TYPE",
      "VOUCHER NO.", "LEDGER", "SKU", "Brand", "City", "Region", "State");
  static final List<String> COLUMNS = List.of("source_name", "transaction_date", "party_name", "party_code",
      "item_name", "item_code", "quantity", "alt_quantity", "rate", "value", "voucher_type",
      "voucher_no", "ledger", "sku", "brand", "city", "region", "state");
  static final String COLUMN_LIST = String.join(", ", COLUMNS);
  private static final List<DateTimeFormatter> TEXT_DATES = List.of(
      DateTimeFormatter.ISO_LOCAL_DATE, dateFormat("d/M/uuuu"), dateFormat("d-M-uuuu"),
      dateFormat("d-MMM-uuuu"), dateFormat("uuuu/M/d"));

  private FinanceFile() {}

  static final class Invalid extends IOException {
    Invalid(String reason) { super(reason); }
  }

  @FunctionalInterface
  interface RowSink {
    void accept(String[] row) throws IOException;
  }

  static void read(Path file, boolean workbook, RowSink sink) throws IOException {
    if (workbook) {
      FinanceWorkbook.read(file, sink);
      return;
    }
    try (var reader = new PushbackReader(Files.newBufferedReader(file, StandardCharsets.UTF_8), 1)) {
      int first = reader.read();
      if (first >= 0 && first != 0xfeff) reader.unread(first);
      var sheet = new InputRows("CSV", false, sink);
      for (long row = 1; ; row++) {
        var fields = csvRow(reader, row);
        if (fields == null) break;
        sheet.accept(fields, row, null);
      }
      sheet.requireDataHeader();
    }
  }

  private static List<String> csvRow(PushbackReader reader, long row) throws IOException {
    var fields = new ArrayList<String>(HEADERS.size());
    var value = new StringBuilder();
    boolean quoted = false, closed = false, seen = false;
    for (int ch; (ch = reader.read()) != -1; ) {
      seen = true;
      if (quoted) {
        if (ch == '"') {
          int next = reader.read();
          if (next == '"') value.append('"');
          else {
            if (next >= 0) reader.unread(next);
            quoted = false;
            closed = true;
          }
        } else value.append((char) ch);
      } else if (ch == ',') {
        fields.add(value.toString());
        value.setLength(0);
        closed = false;
        if (fields.size() >= 256) throw new Invalid("CSV row " + row + " has too many columns.");
      } else if (ch == '\r' || ch == '\n') {
        if (ch == '\r') {
          int next = reader.read();
          if (next >= 0 && next != '\n') reader.unread(next);
        }
        break;
      } else if (closed || (ch == '"' && !value.isEmpty())) {
        throw new Invalid("CSV row " + row + " has invalid quoting.");
      } else if (ch == '"') {
        quoted = true;
      } else value.append((char) ch);
      if (value.length() > 32767) throw new Invalid("CSV row " + row + " has a cell longer than 32,767 characters.");
    }
    if (quoted) throw new Invalid("CSV row " + row + " has an unclosed quoted cell.");
    if (!seen) return null;
    fields.add(value.toString());
    return fields;
  }

  static final class InputRows {
    private final String sheet;
    private final boolean date1904;
    private final RowSink sink;
    private int[] mapping;

    InputRows(String sheet, boolean date1904, RowSink sink) {
      this.sheet = sheet;
      this.date1904 = date1904;
      this.sink = sink;
    }

    void accept(List<String> fields, long line, BitSet numeric) throws IOException {
      if (fields.stream().allMatch(value -> value == null || value.isBlank())) return;
      if (mapping == null) {
        var positions = new int[HEADERS.size()];
        Arrays.fill(positions, -1);
        for (int col = 0; col < fields.size(); col++) {
          String header = normalize(fields.get(col));
          for (int index = 0; index < HEADERS.size(); index++) {
            if (!header.equals(normalize(HEADERS.get(index)))) continue;
            if (positions[index] != -1) throw invalid(line, "duplicate column " + HEADERS.get(index));
            positions[index] = col;
          }
        }
        var missing = new ArrayList<String>();
        for (int index = 0; index < positions.length; index++) {
          if (positions[index] < 0) missing.add(HEADERS.get(index));
        }
        if (!missing.isEmpty()) throw invalid(line, "missing columns " + String.join(", ", missing));
        mapping = positions;
        return;
      }
      var row = new String[HEADERS.size()];
      for (int index = 0; index < mapping.length; index++) {
        int col = mapping[index];
        row[index] = col < fields.size() ? fields.get(col) : null;
      }
      sink.accept(normalizeRow(row, numeric != null && numeric.get(mapping[1]), date1904, sheet + " row " + line));
    }

    void requireDataHeader() throws Invalid {
      if (mapping == null) throw new Invalid(sheet + " has no finance header.");
    }

    private Invalid invalid(long row, String reason) {
      return invalidRow(sheet + " row " + row, reason);
    }
  }

  static String[] normalizeRow(String[] fields, boolean excelDate, boolean date1904, String location) throws Invalid {
      var row = new String[HEADERS.size()];
      for (int index = 0; index < row.length; index++) {
        String value = fields[index];
        String header = HEADERS.get(index);
        if (value != null && (value.indexOf(0) >= 0 || value.length() > 32767))
          throw invalidRow(location, "invalid text in " + header);
        if (index == 1) {
          try {
            row[index] = parseDate(value, excelDate, date1904).toString();
          } catch (RuntimeException error) {
            throw invalidRow(location, "invalid DATE. Use an Excel date, yyyy-mm-dd, or day/month/year");
          }
        } else if (index >= 6 && index <= 9) {
          if (value == null || value.isBlank()) continue;
          try {
            var number = new BigDecimal(value.strip());
            if (number.precision() > 38 || number.scale() > 18 || (long) number.precision() - number.scale() > 38)
              throw new NumberFormatException();
            row[index] = number.toPlainString();
          } catch (NumberFormatException error) {
            throw invalidRow(location, "invalid number in " + header);
          }
        } else if (index >= 14) {
          row[index] = Objects.toString(value, "").strip();
          if (row[index].length() > 128) throw invalidRow(location, header + " is longer than 128 characters");
        } else {
          row[index] = value == null || value.isEmpty() ? null : value;
        }
      }
      return row;
  }

  private static Invalid invalidRow(String location, String reason) {
    return new Invalid(location + ": " + reason + ".");
  }

  private static LocalDate parseDate(String raw, boolean numeric, boolean date1904) {
    String value = raw.strip();
    if (numeric) {
      long days = new BigDecimal(value).longValue();
      if (days < 0 || days > (date1904 ? 2_957_003 : 2_958_465) || (!date1904 && days == 60)) throw new DateTimeParseException("Invalid Excel date", value, 0);
      return date1904 ? LocalDate.of(1904, 1, 1).plusDays(days)
          : LocalDate.of(1899, 12, 31).plusDays(days > 60 ? days - 1 : days);
    }
    for (var format : TEXT_DATES) {
      try {
        LocalDate date = LocalDate.parse(value, format);
        if (date.getYear() >= 1 && date.getYear() <= 9999) return date;
      } catch (DateTimeParseException ignored) {}
    }
    try {
      LocalDate date = LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME).toLocalDate();
      if (date.getYear() >= 1 && date.getYear() <= 9999) return date;
    } catch (DateTimeParseException ignored) {}
    throw new DateTimeParseException("Invalid date", value, 0);
  }

  private static DateTimeFormatter dateFormat(String pattern) {
    return new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(pattern)
        .toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT);
  }

  private static String normalize(String header) {
    return Objects.toString(header, "").replace('\u00a0', ' ').strip().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
  }

  static void writeCopyRow(Writer writer, String[] row) throws IOException {
    for (int i = 0; i < row.length; i++) {
      if (i > 0) writer.write(',');
      String value = row[i];
      if (value == null) continue;
      writer.write('"');
      for (int j = 0; j < value.length(); j++) {
        char ch = value.charAt(j);
        if (ch == '"') writer.write('"');
        writer.write(ch);
      }
      writer.write('"');
    }
    writer.write('\n');
  }
}
