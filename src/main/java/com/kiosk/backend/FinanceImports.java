package com.kiosk.backend;

import jakarta.annotation.PreDestroy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.postgresql.PGConnection;
import org.postgresql.copy.PGCopyOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import java.util.stream.Collectors;

@Service
final class FinanceImports {
  private static final Logger log = LoggerFactory.getLogger(FinanceImports.class);
  static final int MAX_BATCH_BYTES = 512 * 1024;
  private static final long MAX_ROWS = 10_000_000L;
  private static final long MAX_STORED_ROWS = 50_000_000L;
  private static final int MAX_BATCH_ROWS = 1000;
  private static final ObjectMapper JSON = new ObjectMapper();
  private final JdbcTemplate db;
  private final TransactionTemplate transaction;
  private final Path directory;
  private final AtomicBoolean active = new AtomicBoolean();
  private final ExecutorService worker = Executors.newSingleThreadExecutor(job -> new Thread(job, "finance-import"));

  FinanceImports(JdbcTemplate db, TransactionTemplate transaction,
                 @Value("${kiosk.finance-import-dir}") String directory) {
    this.db = db;
    this.transaction = transaction;
    this.directory = Path.of(directory).toAbsolutePath().normalize();
  }

  List<Map<String, Object>> history() {
    return db.queryForList("""
        SELECT id, filename, created_at, status, row_count, error
        FROM finance.finance_imports ORDER BY created_at DESC, id DESC LIMIT 100
        """);
  }

  void begin(UUID id, String filename, String digest, long rowCount, Principal actor) {
    if (filename == null || filename.isBlank() || filename.length() > 255 ||
        filename.chars().anyMatch(Character::isISOControl) || !filename.matches("(?is).+\\.(csv|xlsx)")) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a .csv or .xlsx file with a valid filename.");
    }
    if (digest == null || !digest.matches("[0-9a-f]{64}") || rowCount < 1 || rowCount > MAX_ROWS)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid finance import fingerprint or row count.");
    transaction.executeWithoutResult(tx -> {
      int inserted = db.update("""
          INSERT INTO finance.finance_imports(id, filename, file_sha256, uploaded_by, status, expected_rows)
          VALUES (?, ?, ?, ?, 'RECEIVING', ?) ON CONFLICT DO NOTHING
          """, id, filename, digest, actor.id(), rowCount);
      if (inserted == 0 && !Boolean.TRUE.equals(db.queryForObject("""
          SELECT EXISTS (SELECT 1 FROM finance.finance_imports
            WHERE id = ? AND uploaded_by = ? AND filename = ? AND file_sha256 = ?
              AND expected_rows = ? AND status = 'RECEIVING')
          """, Boolean.class, id, actor.id(), filename, digest, rowCount))) {
        throw conflict("This file is already being imported or has been imported.");
      }
    });
  }

  void append(UUID id, int index, InputStream input, Principal actor) throws IOException {
    byte[] bytes = input.readNBytes(MAX_BATCH_BYTES + 1);
    if (bytes.length > MAX_BATCH_BYTES)
      throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Finance row batches must be 512 KiB or smaller.");

    JsonNode batch;
    try {
      batch = JSON.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .readTree(bytes);
    } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid finance row data.");
    }
    if (index < 0 || batch == null || !batch.isArray() || batch.isEmpty() || batch.size() > MAX_BATCH_ROWS)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A finance batch must contain 1 to 1,000 rows.");
    transaction.executeWithoutResult(tx -> {
      var job = lockRowImport(id, actor);
      if (!"RECEIVING".equals(job.get("status"))) throw conflict("This import is no longer receiving rows.");
      int next = ((Number) job.get("next_batch")).intValue();
      long received = ((Number) job.get("received_rows")).longValue();
      long expected = ((Number) job.get("expected_rows")).longValue();
      if (index > next || (index == next && received + batch.size() > expected))
        throw conflict("Finance batches must arrive in order and match the declared row count.");
      String payload = normalizedBatch(batch, index == next ? received : -1);
      if (index < next) {
        boolean replay = Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM finance.finance_import_batches
              WHERE import_id = ? AND batch_index = ? AND payload = CAST(? AS jsonb))
            """, Boolean.class, id, index, payload));
        if (!replay) throw conflict("This batch does not match the rows already received.");
        return;
      }
      db.update("INSERT INTO finance.finance_import_batches VALUES (?, ?, CAST(? AS jsonb))", id, index, payload);
      db.update("""
          UPDATE finance.finance_imports SET received_rows = received_rows + ?,
            next_batch = next_batch + 1, updated_at = now() WHERE id = ?
          """, batch.size(), id);
    });
  }

  private static String normalizedBatch(JsonNode batch, long offset) {
    var result = JSON.createArrayNode();
    int position = 0;
    for (JsonNode record : batch) {
      position++;
      String rowLabel = offset < 0 ? "Batch row " + position : "Finance row " + (offset + position);
      if (!record.isArray() || record.size() != FinanceFile.COLUMNS.size())
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, rowLabel + " must contain 18 fields.");
      var fields = new String[record.size()];
      for (int i = 0; i < fields.length; i++) {
        if (record.get(i).isNull()) continue;
        if (!record.get(i).isTextual())
          throw new ResponseStatusException(HttpStatus.BAD_REQUEST, rowLabel + " must contain text or null values.");
        fields[i] = record.get(i).textValue();
      }
      try {
        var normalized = result.addArray();
        for (String value : FinanceFile.normalizeRow(fields, false, false, rowLabel)) normalized.add(value);
      } catch (FinanceFile.Invalid error) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage());
      }
    }
    return result.toString();
  }

  void complete(UUID id, Principal actor) {
    transaction.executeWithoutResult(tx -> {
      var job = lockRowImport(id, actor);
      String status = job.get("status").toString();
      if (status.equals("QUEUED") || status.equals("COMPLETED")) return;
      if (status.equals("FAILED")) throw conflict("This finance import failed. Review its details in Recent imports.");
      if (!job.get("received_rows").equals(job.get("expected_rows")))
        throw conflict("Some finance rows are missing. Reimport the file.");
      db.update("UPDATE finance.finance_imports SET status = 'QUEUED', updated_at = now() WHERE id = ?", id);
    });
  }

  void cancel(UUID id, Principal actor) {
    db.update("DELETE FROM finance.finance_imports WHERE id = ? AND uploaded_by = ? AND status = 'RECEIVING'",
        id, actor.id());
  }

  private Map<String, Object> lockRowImport(UUID id, Principal actor) {
    var matches = db.queryForList("""
        SELECT status, received_rows, expected_rows, next_batch FROM finance.finance_imports
        WHERE id = ? AND uploaded_by = ? AND expected_rows IS NOT NULL FOR UPDATE
        """, id, actor.id());
    if (matches.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Finance import not found.");
    return matches.get(0);
  }

  @Scheduled(fixedDelay = 3600000)
  void expireIncompleteImports() {
    db.update("DELETE FROM finance.finance_imports WHERE status = 'RECEIVING' AND updated_at < now() - interval '1 day'");
  }

  @Scheduled(fixedDelay = 3000)
  void poll() {
    if (!active.compareAndSet(false, true)) return;
    worker.execute(() -> {
      try {
        UUID finished = transaction.execute(status -> processNext());
        if (finished != null) remove(spool(finished));
      } catch (DataAccessException error) {
        log.error("Finance import worker could not commit. A queued import will be retried.", error);
      } finally {
        active.set(false);
      }
    });
  }

  @PreDestroy
  void shutdown() { worker.shutdownNow(); }

  private UUID processNext() {
    // A transaction lock keeps the file queued across an interrupted worker and serializes summary updates.
    if (!Boolean.TRUE.equals(db.queryForObject("SELECT pg_try_advisory_xact_lock(7811300127)", Boolean.class))) return null;
    var pending = db.queryForList("""
        SELECT id, filename, expected_rows FROM finance.finance_imports WHERE status = 'QUEUED'
        ORDER BY created_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
        """);
    if (pending.isEmpty()) return null;
    var job = pending.get(0);
    UUID id = (UUID) job.get("id");
    Long expectedRows = (Long) job.get("expected_rows");
    return db.execute((org.springframework.jdbc.core.ConnectionCallback<UUID>) connection -> {
      var savepoint = connection.setSavepoint();
      try {
        long count = expectedRows == null
            ? loadLegacy(connection, spool(id), job.get("filename").toString().toLowerCase(Locale.ROOT).endsWith(".xlsx"))
            : loadBatches(id, expectedRows);
        publish();
        db.update("UPDATE finance.finance_imports SET status = 'COMPLETED', row_count = ? WHERE id = ?", count, id);
      } catch (FinanceFile.Invalid | java.nio.charset.CharacterCodingException error) {
        connection.rollback(savepoint);
        fail(id, error instanceof FinanceFile.Invalid ? error.getMessage() : "CSV must be encoded as UTF-8.");
      } catch (NoSuchFileException error) {
        connection.rollback(savepoint);
        fail(id, "The staged file is unavailable. Import the file again.");
      } catch (IOException error) {
        connection.rollback(savepoint);
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Finance import interrupted", error);
        log.warn("Finance import {} encountered a file read error.", id, error);
        fail(id, "Could not read the uploaded file. Check the file and retry.");
      }
      connection.releaseSavepoint(savepoint);
      if (expectedRows == null) return id;
      db.update("DELETE FROM finance.finance_import_batches WHERE import_id = ?", id);
      return null;
    });
  }

  private long remainingRows() {
    long stored = db.queryForObject("SELECT COALESCE(sum(row_count), 0) FROM finance.finance_daily", Long.class);
    return Math.max(0, MAX_STORED_ROWS - stored);
  }

  private void createStage() {
    db.execute("CREATE TEMP TABLE finance_stage ON COMMIT DROP AS SELECT " +
        FinanceFile.COLUMN_LIST + " FROM finance.finance_entries WITH NO DATA");
  }

  private long loadBatches(UUID id, long expected) throws FinanceFile.Invalid {
    long remaining = remainingRows();
    if (expected > remaining) throw capacityError(remaining);
    createStage();
    String values = IntStream.range(0, FinanceFile.COLUMNS.size()).mapToObj(i -> {
      String value = "(finance_row.fields ->> " + i + ")";
      if (i == 1) return value + "::date";
      if (i >= 6 && i <= 9) return value + "::numeric";
      return value;
    }).collect(Collectors.joining(", "));
    long inserted = db.update("""
        INSERT INTO finance_stage (%s)
        SELECT %s
        FROM finance.finance_import_batches AS batch
        CROSS JOIN LATERAL jsonb_array_elements(batch.payload) AS finance_row(fields)
        WHERE batch.import_id = ?
        """.formatted(FinanceFile.COLUMN_LIST, values), id);
    if (inserted != expected) throw new FinanceFile.Invalid("The staged finance rows are incomplete. Import the file again.");
    return inserted;
  }

  private long loadLegacy(Connection connection, Path file, boolean workbook) throws IOException, SQLException {
    // The worker holds the import lock until both entries and daily totals commit.
    long remaining = remainingRows();
    if (remaining == 0) throw capacityError(remaining);
    createStage();
    var pg = connection.unwrap(PGConnection.class);
    var copy = new PGCopyOutputStream(pg, "COPY finance_stage (" + FinanceFile.COLUMN_LIST + ") FROM STDIN WITH (FORMAT csv)", 128 * 1024);
    var output = new BufferedWriter(new OutputStreamWriter(copy, StandardCharsets.UTF_8), 64 * 1024);
    var rows = new long[1];
    try {
      FinanceFile.read(file, workbook, row -> {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Import interrupted.");
        if (++rows[0] > MAX_ROWS) throw new FinanceFile.Invalid("Split the data into files of at most 10 million rows.");
        if (rows[0] > remaining) throw capacityError(remaining);
        FinanceFile.writeCopyRow(output, row);
      });
      output.close();
    } finally {
      if (copy.isActive()) copy.cancelCopy();
    }
    if (rows[0] == 0) throw new FinanceFile.Invalid("The file contains no finance rows.");
    return rows[0];
  }

  private void publish() {
    db.execute("""
        INSERT INTO finance.finance_daily AS daily (transaction_date, brand, city, region, state, row_count, quantity, alt_quantity, value)
        SELECT transaction_date, brand, city, region, state, count(*),
               COALESCE(sum(quantity),0), COALESCE(sum(alt_quantity),0), COALESCE(sum(value),0)
        FROM finance_stage GROUP BY transaction_date, brand, city, region, state
        ON CONFLICT (transaction_date, brand, city, region, state) DO UPDATE SET
          row_count = daily.row_count + EXCLUDED.row_count,
          quantity = daily.quantity + EXCLUDED.quantity,
          alt_quantity = daily.alt_quantity + EXCLUDED.alt_quantity,
          value = daily.value + EXCLUDED.value
        """);
    db.execute("INSERT INTO finance.finance_entries (" + FinanceFile.COLUMN_LIST + ") SELECT "
        + FinanceFile.COLUMN_LIST + " FROM finance_stage ORDER BY transaction_date");
  }

  private static FinanceFile.Invalid capacityError(long remaining) {
    return new FinanceFile.Invalid("Finance capacity is 5 crore rows. Space remaining for " + remaining + " rows.");
  }

  private void fail(UUID id, String message) {
    db.update("UPDATE finance.finance_imports SET status = 'FAILED', error = ? WHERE id = ?", message, id);
  }

  private Path spool(UUID id) { return directory.resolve(id + ".upload"); }

  private void remove(Path file) {
    try { Files.deleteIfExists(file); }
    catch (IOException error) { log.warn("Could not remove staged finance file {}", file.getFileName(), error); }
  }

  private static ResponseStatusException conflict(String reason) {
    return new ResponseStatusException(HttpStatus.CONFLICT, reason);
  }
}
