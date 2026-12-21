package com.kiosk.backend;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.zip.ZipFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Service
class UploadedBackupRestore {
  record Result(String filename, String safetyFilename, String restoredAdmin) {}
  private static final String SAFETY_PATTERN = "before-restore-(?:db-)?[0-9]{8}T[0-9]{6}Z-[0-9a-f-]{36}\\.zip";
  static final String SQL_SAFETY_PREFIX = "before-restore-db-";
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
  private static final org.slf4j.Logger log = LoggerFactory.getLogger(UploadedBackupRestore.class);
  private final DataSource database;
  private final JdbcTemplate db;
  private final BackupArchive backupArchive;
  private final BackupService backups;
  private final AuditEvents audit;
  private final Path safetyDirectory;

  UploadedBackupRestore(DataSource database, JdbcTemplate db, BackupArchive backupArchive, BackupService backups, AuditEvents audit,
      @Value("${kiosk.web-backup-dir}") String backupDirectory) {
    this.database = database;
    this.db = db;
    this.backupArchive = backupArchive;
    this.backups = backups;
    this.audit = audit;
    this.safetyDirectory = Path.of(backupDirectory).toAbsolutePath().normalize().resolve("recovery");
  }

  @Transactional(rollbackFor = {IOException.class, SQLException.class, InterruptedException.class})
  public Result restore(Principal actor, MultipartFile archive) throws IOException, SQLException, InterruptedException {
    if (actor == null || !"SUPER_ADMIN".equals(actor.role())) throw forbidden("Only super admins can restore backups.");
    if (archive.isEmpty()) throw invalid("Select a database backup file.");
    if (archive.getSize() > UploadedBackup.MAX_UPLOAD_MB * 1024L * 1024) {
      throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Select a backup file of " + UploadedBackup.MAX_UPLOAD_MB + " MB or less.");
    }
    String filename = AuditEvents.safeFilename(archive.getOriginalFilename());
    String extension = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    if (!Set.of("zip", "dump", "sql").contains(extension)) throw invalid("Select a .dump, .zip or UDI .sql backup.");
    backups.requireIdleForRestore();
    Connection connection = DataSourceUtils.getConnection(database);
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override public void afterCommit() { backups.invalidateAfterRestore(); }
    });
    try {
      String schema = connection.getSchema();
      lockDatabase(connection, schema);
      String currentVersion = BackupDatabase.version(connection, schema);
      String safety = restoreSelected(connection, schema, currentVersion, archive, extension);
      var restoredAdmins = db.queryForList("SELECT login FROM authenticated_users WHERE role='SUPER_ADMIN'", String.class);
      if (restoredAdmins.size() != 1) throw invalid("The backup must contain its super admin account.");
      db.update("DELETE FROM auth_sessions");
      audit.record(actor, AuditEvents.Action.IMPORT, AuditEvents.Resource.BACKUP, null, filename,
          Map.of("restored", true, "safetyBackup", safety, "restoredVersion", currentVersion));
      return new Result(filename, safety, restoredAdmins.get(0));
    } finally {
      DataSourceUtils.releaseConnection(connection, database);
    }
  }

  private String restoreSelected(Connection connection, String schema, String version, MultipartFile archive,
                                 String extension) throws IOException, SQLException, InterruptedException {
    var staged = Files.createTempFile("udi-restore-", "." + extension);
    try {
      if (extension.equals("sql")) {
        try (var zip = new ZipOutputStream(Files.newOutputStream(staged)); var input = archive.getInputStream()) {
          zip.putNextEntry(new ZipEntry(SqlDatabaseBackup.ENTRY));
          input.transferTo(zip);
        }
      } else {
        archive.transferTo(staged);
      }
      if (extension.equals("dump")) return restoreDump(connection, schema, version, staged);

      try (var zip = new ZipFile(staged.toFile())) {
        var backup = DatabaseBackupZip.inspect(zip);
        if (backup.nativeDump() != null) {
          var dump = Files.createTempFile("udi-restore-", ".dump");
          try {
            try (var input = DatabaseBackupZip.entryStream(zip, backup.nativeDump())) {
              Files.copy(input, dump, StandardCopyOption.REPLACE_EXISTING);
            }
            return restoreDump(connection, schema, version, dump);
          } finally {
            Files.deleteIfExists(dump);
          }
        }
        requireVersion(backup.metadata().getProperty("version"), version);
        String safety = createSafetyBackup(connection);
        BackupRestore.restoreTables(connection, zip, backup, schema, version);
        return safety;
      } catch (IOException invalid) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The file is damaged or does not contain a compatible UDI database backup.", invalid);
      }
    } finally {
      Files.deleteIfExists(staged);
    }
  }

  private String restoreDump(Connection connection, String schema, String version, Path dump)
      throws IOException, SQLException, InterruptedException {
    var script = Files.createTempFile("udi-restore-", ".sql");
    try {
      NativeDatabaseBackup backup;
      try {
        NativeDatabaseBackup.decode(dump, script);
        backup = NativeDatabaseBackup.inspect(script);
      } catch (IOException invalid) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select a readable PostgreSQL dump containing a UDI database backup.", invalid);
      }
      requireVersion(backup.version(), version);
      String safety = createSafetyBackup(connection);
      try {
        backup.restore(script, connection, schema);
      } catch (IOException invalid) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The dump is damaged or its tables do not match this server.", invalid);
      }
      return safety;
    } finally {
      Files.deleteIfExists(script);
    }
  }

  private static void requireVersion(String archive, String current) {
    if (!current.equals(archive)) throw new ResponseStatusException(HttpStatus.CONFLICT,
        "This backup is database version " + archive + ", but this server is version " + current + ". Select a backup from the matching version.");
  }

  private static ResponseStatusException invalid(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  private void lockDatabase(Connection connection, String schema) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute("SET LOCAL lock_timeout = '15s'");
      try (var lock = statement.executeQuery("SELECT pg_try_advisory_xact_lock(458393092180731942)")) {
        lock.next();
        if (!lock.getBoolean(1)) throw new ResponseStatusException(HttpStatus.CONFLICT,"A database restore is already running.");
      }
      var tables = new ArrayList<>(BackupDatabase.tables(connection,schema).values());
      tables.add(BackupDatabase.name(schema,"uploaded_backup"));
      statement.execute("LOCK TABLE " + String.join(", ",tables) + " IN ACCESS EXCLUSIVE MODE");
    }
  }

  private String createSafetyBackup(Connection connection) throws IOException, SQLException, InterruptedException {
    if (safetyDirectory.getFileSystem().supportedFileAttributeViews().contains("posix"))
      Files.createDirectories(safetyDirectory,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    else Files.createDirectories(safetyDirectory);
    if (!Files.isDirectory(safetyDirectory,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Recovery directory is unavailable.");
    String filename = SQL_SAFETY_PREFIX + STAMP.format(Instant.now()) + "-" + UUID.randomUUID() + ".zip";
    Path temporary = safetyDirectory.resolve(filename + ".part");
    try {
      backupArchive.write(temporary,connection);
      Files.move(temporary,safetyDirectory.resolve(filename));
      return filename;
    } finally { Files.deleteIfExists(temporary); }
  }

  String latestSafetyBackup() {
    if (!Files.isDirectory(safetyDirectory,LinkOption.NOFOLLOW_LINKS)) return null;
    try (var files = Files.list(safetyDirectory)) {
      return files.filter(path -> path.getFileName().toString().matches(SAFETY_PATTERN) && Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
          .map(path -> path.getFileName().toString()).max(Comparator.naturalOrder()).orElse(null);
    } catch (IOException failure) { log.warn("Could not list recovery backups",failure); return null; }
  }

  Path safetyDownload(Principal actor, String filename) throws IOException {
    if (actor == null || !"SUPER_ADMIN".equals(actor.role())) throw forbidden("Only super admins can download recovery backups.");
    if (filename == null || !filename.matches(SAFETY_PATTERN) || !Files.isDirectory(safetyDirectory,LinkOption.NOFOLLOW_LINKS))
      throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Recovery backup unavailable.");
    Path path = safetyDirectory.resolve(filename);
    if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Recovery backup unavailable.");
    audit.record(actor,AuditEvents.Action.EXPORT,AuditEvents.Resource.BACKUP,null,filename,Map.of("source","before restore","bytes",Files.size(path)));
    return path;
  }

  private static ResponseStatusException forbidden(String message) { return new ResponseStatusException(HttpStatus.FORBIDDEN,message); }
}
