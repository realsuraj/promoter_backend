package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.postgresql.PGConnection;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.*;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.zip.GZIPOutputStream;

@RestController
@RequestMapping("/api/v1")
final class FinanceController {
  static final String DOWNLOAD_PATH = "/api/v1/auth/admin/finance-export";
  private static final Set<String> DIMENSIONS = Set.of("brand", "city", "region", "state");
  private final JdbcTemplate db;
  private final FinanceImports imports;
  private final TokenService tokens;
  private final Semaphore exports = new Semaphore(2);

  FinanceController(JdbcTemplate db, FinanceImports imports, TokenService tokens) {
    this.db = db;
    this.imports = imports;
    this.tokens = tokens;
  }

  @GetMapping("/admin/finance/imports")
  ResponseEntity<List<Map<String, Object>>> history(HttpServletRequest request) {
    authorize((Principal) request.getAttribute("principal"));
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(imports.history());
  }

  @PostMapping(value = "/admin/finance/imports", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  ResponseEntity<Map<String, UUID>> upload(HttpServletRequest request, @RequestParam String filename) throws IOException {
    var actor = authorize((Principal) request.getAttribute("principal"));
    var id = imports.enqueue(filename, request.getContentLengthLong(), request.getInputStream(), actor);
    return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(Map.of("id", id));
  }

  record Dashboard(Map<String, Object> totals, List<Map<String, Object>> months, List<Map<String, Object>> breakdown) {}

  @GetMapping("/admin/finance/dashboard")
  ResponseEntity<Dashboard> dashboard(HttpServletRequest request, @ModelAttribute Filters filters,
                                     @RequestParam(defaultValue = "brand") String group) {
    authorize((Principal) request.getAttribute("principal"));
    if (!DIMENSIONS.contains(group)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown finance breakdown.");
    var where = filters.where();
    // A single snapshot supplies the totals, monthly trend, and leading groups.
    String sql = """
        WITH grouped AS (
          SELECT CASE WHEN GROUPING(date_trunc('month', transaction_date)) = 0 THEN 'month'
                      WHEN GROUPING(%1$s) = 0 THEN 'group' ELSE 'total' END AS kind,
                 to_char(date_trunc('month', transaction_date), 'YYYY-MM') AS month,
                 %1$s AS label, COALESCE(sum(row_count),0)::text AS rows,
                 COALESCE(sum(quantity),0)::text AS quantity,
                 COALESCE(sum(alt_quantity),0)::text AS alt_quantity,
                 COALESCE(sum(value),0)::text AS value
          FROM finance.finance_daily %2$s
          GROUP BY GROUPING SETS ((), (date_trunc('month', transaction_date)), (%1$s))
        )
        SELECT * FROM grouped WHERE kind <> 'group'
        UNION ALL
        (SELECT * FROM grouped WHERE kind = 'group' ORDER BY value::numeric DESC, label LIMIT 20)
        """.formatted(group, where.sql());
    var totals = Map.<String, Object>of();
    var months = new ArrayList<Map<String, Object>>();
    var breakdown = new ArrayList<Map<String, Object>>();
    for (var row : db.queryForList(sql, where.values().toArray())) {
      switch (row.get("kind").toString()) {
        case "total" -> totals = row;
        case "month" -> months.add(row);
        case "group" -> breakdown.add(row);
        default -> throw new IllegalStateException("Unknown finance aggregate");
      }
    }
    months.sort(Comparator.comparing(row -> row.get("month").toString()));
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Dashboard(totals, months, breakdown));
  }

  @GetMapping("/auth/admin/finance-export")
  void export(HttpServletRequest request, HttpServletResponse response, @ModelAttribute Filters filters,
              @RequestParam(defaultValue = "true") boolean compressed,
              @CookieValue(name = AdminSessionController.COOKIE, required = false) String session) throws IOException {
    if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site")))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cross-site downloads are unavailable.");
    authorize(tokens.backupDownloadUser(session));
    var where = filters.where();
    if (!exports.tryAcquire())
      throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Two exports are active. Retry shortly.");
    try {
      response.setContentType(compressed ? "application/gzip" : "text/csv;charset=UTF-8");
      response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
          .filename(compressed ? "finance-export.csv.gz" : "finance-export.csv").build().toString());
      response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
      response.setHeader("X-Accel-Buffering", "no");
      response.setHeader("X-Content-Type-Options", "nosniff");
      var destination = new BufferedOutputStream(response.getOutputStream(), 128 * 1024);
      try (OutputStream output = compressed ? new GZIPOutputStream(destination, 128 * 1024) : destination) {
        // A UTF-8 BOM lets Excel detect the encoding when opening plain CSV.
        output.write(new byte[]{(byte) 0xef, (byte) 0xbb, (byte) 0xbf});
        db.execute((ConnectionCallback<Long>) connection -> {
          try {
            return connection.unwrap(PGConnection.class).getCopyAPI().copyOut(
                "COPY (SELECT " + exportColumns() + " FROM finance.finance_entries " + where.forCopy() +
                    ") TO STDOUT WITH (FORMAT csv, HEADER true)", output);
          } catch (IOException error) {
            throw new UncheckedIOException(error);
          }
        });
      } catch (UncheckedIOException error) {
        throw error.getCause();
      }
    } finally {
      exports.release();
    }
  }

  private static String exportColumns() {
    var columns = new StringJoiner(", ");
    for (int i = 0; i < FinanceFile.COLUMNS.size(); i++) {
      String field = FinanceFile.COLUMNS.get(i);
      String expression = (i == 1 || (i >= 6 && i <= 9)) ? field
          : "CASE WHEN " + field + " ~ '^[[:space:]]*[=+@-]|^[[:cntrl:]]' THEN chr(39) || " + field + " ELSE " + field + " END";
      columns.add(expression + " AS \"" + FinanceFile.HEADERS.get(i) + "\"");
    }
    return columns.toString();
  }

  record Filters(@DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                 @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                 String brand, String city, String region, String state) {
    Where where() {
      if (from != null && to != null && from.isAfter(to))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The start date must be on or before the end date.");
      var conditions = new ArrayList<String>();
      var values = new ArrayList<Object>();
      if (from != null) {
        conditions.add("transaction_date >= ?");
        values.add(from);
      }
      if (to != null) {
        conditions.add("transaction_date <= ?");
        values.add(to);
      }
      addDimension(conditions, values, "brand", brand);
      addDimension(conditions, values, "city", city);
      addDimension(conditions, values, "region", region);
      addDimension(conditions, values, "state", state);
      return new Where(conditions, values);
    }

    private static void addDimension(List<String> conditions, List<Object> values, String name, String value) {
      if (value == null || value.isBlank()) return;
      if (value.length() > 128 || value.indexOf(0) >= 0)
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid finance filter.");
      conditions.add(name + " = ?");
      values.add(value.strip());
    }
  }

  private record Where(List<String> conditions, List<Object> values) {
    String sql() { return conditions.isEmpty() ? "" : "WHERE " + String.join(" AND ", conditions); }

    String forCopy() {
      if (conditions.isEmpty()) return "";
      var result = new StringJoiner(" AND ", "WHERE ", "");
      for (int i = 0; i < conditions.size(); i++) {
        Object value = values.get(i);
        // COPY has no bind parameters. Encode user text as hex so it cannot alter the SQL.
        String literal = value instanceof LocalDate date ? "DATE '" + date + "'"
            : "convert_from(decode('" + HexFormat.of().formatHex(value.toString().getBytes(StandardCharsets.UTF_8)) + "','hex'),'UTF8')";
        result.add(conditions.get(i).replace("?", literal));
      }
      return result.toString();
    }
  }

  private static Principal authorize(Principal principal) {
    if (principal == null || !AccessRoles.canUseFinance(principal.role()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Finance access required.");
    return principal;
  }
}
