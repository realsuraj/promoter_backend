package com.kiosk.backend;

import jakarta.annotation.PreDestroy;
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
import java.security.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
final class FinanceImports {
  private static final Logger log = LoggerFactory.getLogger(FinanceImports.class);
  static final long MAX_BYTES = 512L << 20;
  private static final long MAX_ROWS = 10_000_000L;
  private static final long MAX_STORED_ROWS = 50_000_000L;
  private final JdbcTemplate db;
  private final TransactionTemplate transaction;
  private final Path directory;
  private final AtomicBoolean active = new AtomicBoolean();
  private final Semaphore uploads = new Semaphore(2);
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

  UUID enqueue(String filename, long length, InputStream input, Principal actor) throws IOException {
    String lower = filename.toLowerCase(Locale.ROOT);
    if (filename.isBlank() || filename.length() > 255 || filename.chars().anyMatch(Character::isISOControl)
        || !(lower.endsWith(".csv") || lower.endsWith(".xlsx"))) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a .csv or .xlsx file with a valid filename.");
    }
    if (length > MAX_BYTES) throw tooLarge();
    if (!uploads.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Two uploads are active. Retry shortly.");
    UUID id = UUID.randomUUID();
    Path file = spool(id);
    boolean queued = false;
    try {
      Files.createDirectories(directory);
      MessageDigest digest = sha256();
      long received = 0;
      try (var output = new DigestOutputStream(Files.newOutputStream(file, StandardOpenOption.CREATE_NEW), digest)) {
        var buffer = new byte[128 * 1024];
        for (int count; (count = input.read(buffer)) != -1; ) {
          received += count;
          if (received > MAX_BYTES) throw tooLarge();
          output.write(buffer, 0, count);
        }
      }
      if (received == 0 || (length >= 0 && received != length))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The uploaded file is empty or incomplete.");
      int inserted = db.update("""
          INSERT INTO finance.finance_imports(id, filename, file_sha256, uploaded_by)
          VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
          """, id, filename, HexFormat.of().formatHex(digest.digest()), actor.id());
      if (inserted == 0)
        throw new ResponseStatusException(HttpStatus.CONFLICT, "This exact file is already queued or imported.");
      queued = true;
      return id;
    } finally {
      try {
        if (!queued) remove(file);
      } finally {
        uploads.release();
      }
    }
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
        SELECT id, filename FROM finance.finance_imports WHERE status = 'QUEUED'
        ORDER BY created_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
        """);
    if (pending.isEmpty()) return null;
    var job = pending.get(0);
    UUID id = (UUID) job.get("id");
    return db.execute((org.springframework.jdbc.core.ConnectionCallback<UUID>) connection -> {
      var savepoint = connection.setSavepoint();
      try {
        long count = load(connection, spool(id), job.get("filename").toString().toLowerCase(Locale.ROOT).endsWith(".xlsx"));
        db.update("UPDATE finance.finance_imports SET status = 'COMPLETED', row_count = ? WHERE id = ?", count, id);
      } catch (FinanceFile.Invalid | java.nio.charset.CharacterCodingException error) {
        connection.rollback(savepoint);
        fail(id, error instanceof FinanceFile.Invalid ? error.getMessage() : "CSV must be encoded as UTF-8.");
      } catch (NoSuchFileException error) {
        connection.rollback(savepoint);
        fail(id, "The staged file is unavailable. Upload the file again.");
      } catch (IOException error) {
        connection.rollback(savepoint);
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Finance import interrupted", error);
        log.warn("Finance import {} encountered a file read error.", id, error);
        fail(id, "Could not read the uploaded file. Check the file and retry.");
      }
      connection.releaseSavepoint(savepoint);
      return id;
    });
  }

  private long load(Connection connection, Path file, boolean workbook) throws IOException, SQLException {
    // The worker holds the import lock until both entries and daily totals commit.
    long stored = db.queryForObject("SELECT COALESCE(sum(row_count), 0) FROM finance.finance_daily", Long.class);
    long remaining = Math.max(0, MAX_STORED_ROWS - stored);
    if (remaining == 0) throw capacityError(remaining);
    db.execute("CREATE TEMP TABLE finance_stage ON COMMIT DROP AS SELECT " +
        FinanceFile.COLUMN_LIST + " FROM finance.finance_entries WITH NO DATA");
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
    return rows[0];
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

  private static ResponseStatusException tooLarge() {
    return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Each file must be 512 MiB or smaller.");
  }

  private static MessageDigest sha256() {
    try { return MessageDigest.getInstance("SHA-256"); }
    catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
  }
}
