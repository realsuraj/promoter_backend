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
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.zip.ZipFile;

@Service
class UploadedBackupRestore {
  record Result(String filename, String safetyFilename, String restoredAdmin) {}
  private record Saved(String filename, OffsetDateTime uploadedAt, byte[] archive) {}
  private static final String SAFETY_PATTERN = "before-restore-[0-9]{8}T[0-9]{6}Z-[0-9a-f-]{36}\\.zip";
  private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
  private static final org.slf4j.Logger log = LoggerFactory.getLogger(UploadedBackupRestore.class);
  private final DataSource database;
  private final JdbcTemplate db;
  private final BackupArchive backupArchive;
  private final BackupService backups;
  private final AuditEvents audit;
  private final Path images;
  private final Path safetyDirectory;

  UploadedBackupRestore(DataSource database, JdbcTemplate db, BackupArchive backupArchive, BackupService backups, AuditEvents audit,
      @Value("${kiosk.promoter-images-dir}") String images, @Value("${kiosk.web-backup-dir}") String backupDirectory) {
    this.database = database;
    this.db = db;
    this.backupArchive = backupArchive;
    this.backups = backups;
    this.audit = audit;
    this.images = Path.of(images).toAbsolutePath().normalize();
    this.safetyDirectory = Path.of(backupDirectory).toAbsolutePath().normalize().resolve("recovery");
  }

  @Transactional(rollbackFor = {IOException.class, SQLException.class, InterruptedException.class})
  public Result restore(Principal actor, OffsetDateTime selectedUpload) throws IOException, SQLException, InterruptedException {
    if (actor == null || !"SUPER_ADMIN".equals(actor.role())) throw forbidden("Only super admins can restore backups.");
    backups.requireIdleForRestore();
    Connection connection = DataSourceUtils.getConnection(database);
    Path staged = Files.createTempFile("kiosk-restore-", ".zip");
    var installed = new ArrayList<Path>();
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override public void afterCommit() { backups.invalidateAfterRestore(); }
      @Override public void afterCompletion(int status) {
        if (status == STATUS_ROLLED_BACK) for (Path photo : installed) {
          try { Files.deleteIfExists(photo); }
          catch (IOException failure) { log.warn("Unable to remove an uncommitted restored photo", failure); }
        }
      }
    });
    try {
      String schema = connection.getSchema();
      lockDatabase(connection, schema);
      Saved saved = db.query("SELECT filename,uploaded_at,archive FROM uploaded_backup WHERE singleton",
          (row, index) -> new Saved(row.getString(1),row.getObject(2,OffsetDateTime.class),row.getBytes(3)))
          .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"Upload a backup ZIP before restoring."));
      if (selectedUpload == null || !saved.uploadedAt().toInstant().equals(selectedUpload.toInstant()))
        throw new ResponseStatusException(HttpStatus.CONFLICT,"The saved backup has changed. Reload and confirm the selected ZIP.");
      Files.write(staged,saved.archive());
      try { UploadedBackup.validate(staged); }
      catch (IOException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"The saved ZIP is invalid or damaged."); }
      try (var zip = new ZipFile(staged.toFile())) {
        var manifest = new Properties();
        try (var input = zip.getInputStream(zip.getEntry("database/backup.properties"))) { manifest.load(input); }
        var entries = new HashSet<String>();
        zip.stream().forEach(entry -> entries.add(entry.getName()));
        String version = manifest.getProperty("version");
        String currentVersion = BackupDatabase.version(connection,schema);
        if (!currentVersion.equals(version)) throw new ResponseStatusException(HttpStatus.CONFLICT,
            "This backup is database version " + version + ", but this server is version " + currentVersion + ". Use a matching backup or restore the older archive into an empty recovery database.");
        try { BackupRestore.validateTables(connection,entries,schema,version); }
        catch (IOException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST,invalid.getMessage()); }

        String safety = createSafetyBackup(connection);
        BackupRestore.restoreTables(connection,zip,entries,manifest,schema,version);
        var restoredAdmins = db.queryForList("SELECT login FROM authenticated_users WHERE role='SUPER_ADMIN'",String.class);
        if (restoredAdmins.size() != 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"The backup must contain its super admin account.");
        restoreReferencedPhotos(zip,entries,installed);
        db.update("DELETE FROM auth_sessions");
        audit.record(actor,AuditEvents.Action.IMPORT,AuditEvents.Resource.BACKUP,null,saved.filename(),
            Map.of("restored",true,"safetyBackup",safety,"restoredVersion",version));
        return new Result(saved.filename(),safety,restoredAdmins.get(0));
      }
    } finally {
      try { Files.deleteIfExists(staged); }
      finally { DataSourceUtils.releaseConnection(connection,database); }
    }
  }

  private void lockDatabase(Connection connection, String schema) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute("SET LOCAL lock_timeout = '15s'");
      try (var lock = statement.executeQuery("SELECT pg_try_advisory_xact_lock(458393092180731942)")) {
        lock.next();
        if (!lock.getBoolean(1)) throw new ResponseStatusException(HttpStatus.CONFLICT,"A database restore is already running.");
      }
      var tables = new ArrayList<>(BackupDatabase.tables(connection,schema));
      tables.add("uploaded_backup");
      statement.execute("LOCK TABLE " + String.join(", ",tables.stream().map(table -> BackupDatabase.name(schema,table)).toList()) + " IN ACCESS EXCLUSIVE MODE");
    }
  }

  private String createSafetyBackup(Connection connection) throws IOException, SQLException, InterruptedException {
    if (safetyDirectory.getFileSystem().supportedFileAttributeViews().contains("posix"))
      Files.createDirectories(safetyDirectory,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    else Files.createDirectories(safetyDirectory);
    if (!Files.isDirectory(safetyDirectory,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Recovery directory is unavailable.");
    String filename = "before-restore-" + STAMP.format(Instant.now()) + "-" + UUID.randomUUID() + ".zip";
    Path temporary = safetyDirectory.resolve(filename + ".part");
    try {
      backupArchive.write(temporary,connection);
      Files.move(temporary,safetyDirectory.resolve(filename));
      return filename;
    } finally { Files.deleteIfExists(temporary); }
  }

  private void restoreReferencedPhotos(ZipFile zip, Set<String> entries, List<Path> installed) throws IOException {
    for (var row : db.queryForList("SELECT id,kind FROM promoter_photos")) {
      String category = "PROFILE".equals(row.get("kind")) ? "profile" : "work";
      String id = row.get("id").toString();
      for (String suffix : List.of(".jpg","-thumb.jpg")) {
        String name = "images/" + category + "/" + id + suffix;
        if (!BackupDatabase.PHOTO.matcher(name).matches() || !entries.contains(name))
          throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"A referenced promoter photo is missing from the backup ZIP.");
        installPhoto(zip,name,installed);
      }
    }
  }

  private void installPhoto(ZipFile zip, String name, List<Path> installed) throws IOException {
    Path target = images.resolve(name.substring("images/".length()));
    Files.createDirectories(images);
    if (!Files.isDirectory(images,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Photo directory is invalid.");
    Files.createDirectories(target.getParent());
    if (!Files.isDirectory(target.getParent(),LinkOption.NOFOLLOW_LINKS)) throw new IOException("Photo directory is invalid.");
    Path temporary = Files.createTempFile(target.getParent(),"restore-photo-",".tmp");
    try {
      try (var input = zip.getInputStream(zip.getEntry(name))) { Files.copy(input,temporary,StandardCopyOption.REPLACE_EXISTING); }
      if (Files.exists(target,LinkOption.NOFOLLOW_LINKS)) {
        if (!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS) || Files.mismatch(temporary,target) != -1)
          throw new ResponseStatusException(HttpStatus.CONFLICT,"A stored photo conflicts with the backup. Restore into a fresh recovery database and photo directory.");
      } else {
        Files.move(temporary,target);
        installed.add(target);
      }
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
