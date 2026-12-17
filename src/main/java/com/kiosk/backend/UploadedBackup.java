package com.kiosk.backend;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipFile;

@Service
class UploadedBackup {
  record Info(String filename, OffsetDateTime uploadedAt) {}
  record Archive(String filename, byte[] bytes) {}

  private static final String MANIFEST = "database/backup.properties";
  private static final long MAX_ARCHIVE_BYTES = 20L * 1024 * 1024;
  private static final long MAX_EXPANDED_BYTES = 512L * 1024 * 1024;

  private final JdbcTemplate db;
  private final AuditEvents audit;

  UploadedBackup(JdbcTemplate db, AuditEvents audit) {
    this.db = db;
    this.audit = audit;
  }

  Info info() {
    return db.query("SELECT filename, uploaded_at FROM uploaded_backup WHERE singleton",
        (row, index) -> new Info(row.getString(1), row.getObject(2, OffsetDateTime.class)))
        .stream().findFirst().orElse(null);
  }

  Archive download(Principal actor) {
    var archive = db.query("SELECT filename, archive FROM uploaded_backup WHERE singleton",
        (row, index) -> new Archive(row.getString(1), row.getBytes(2)))
        .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No uploaded backup is available."));
    audit.record(actor, AuditEvents.Action.EXPORT, AuditEvents.Resource.BACKUP, null, archive.filename(),
        Map.of("bytes", archive.bytes().length, "source", "uploaded"));
    return archive;
  }

  @Transactional
  public void update(Principal actor, MultipartFile file) throws IOException {
    if (file.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a kiosk backup ZIP.");
    if (file.getSize() > MAX_ARCHIVE_BYTES) {
      throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Choose a backup ZIP of 20 MB or less.");
    }
    String filename = AuditEvents.safeFilename(file.getOriginalFilename());
    if (!filename.toLowerCase(Locale.ROOT).endsWith(".zip")) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a kiosk backup ZIP.");
    }

    var staged = Files.createTempFile("kiosk-uploaded-backup-", ".zip");
    byte[] bytes;
    try {
      file.transferTo(staged);
      try {
        validate(staged);
      } catch (IOException | IllegalArgumentException invalid) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "Choose an intact ZIP created by Create full backup. The uncompressed archive must be 512 MB or less.");
      }
      bytes = Files.readAllBytes(staged);
    } finally {
      Files.deleteIfExists(staged);
    }
    db.update("""
        INSERT INTO uploaded_backup (filename, uploaded_by, archive) VALUES (?, ?, ?)
        ON CONFLICT (singleton) DO UPDATE SET filename = EXCLUDED.filename,
          uploaded_by = EXCLUDED.uploaded_by, archive = EXCLUDED.archive, uploaded_at = clock_timestamp()
        """, filename, actor.id(), bytes);
    audit.record(actor, AuditEvents.Action.IMPORT, AuditEvents.Resource.BACKUP, null, filename,
        Map.of("bytes", bytes.length));
  }

  static void validate(Path staged) throws IOException {
    try (var zip = new ZipFile(staged.toFile())) {
      var manifest = zip.getEntry(MANIFEST);
      if (manifest == null || manifest.getSize() < 1 || manifest.getSize() > 65536) {
        throw new IOException("Missing or invalid backup manifest.");
      }
      var names = new HashSet<String>();
      var properties = new Properties();
      var buffer = new byte[8192];
      long expandedBytes = 0;
      boolean hasDatabase = false;
      var entries = zip.entries();
      while (entries.hasMoreElements()) {
        var entry = entries.nextElement();
        String name = entry.getName();
        boolean database = name.matches("database/[a-z_][a-z0-9_]{0,62}\\.csv");
        if (!names.add(name) || (!database && !name.equals(MANIFEST) && !BackupDatabase.PHOTO.matcher(name).matches())) {
          throw new IOException("Unexpected backup entry.");
        }
        hasDatabase |= database;
        try (var input = new CheckedInputStream(zip.getInputStream(entry), new CRC32())) {
          long length = 0;
          int count;
          while ((count = input.read(buffer)) != -1) {
            length += count;
            if (length > entry.getSize() || expandedBytes + length > MAX_EXPANDED_BYTES) {
              throw new IOException("Backup entry exceeds its allowed size.");
            }
          }
          if (length != entry.getSize() || input.getChecksum().getValue() != entry.getCrc()) {
            throw new IOException("Corrupt backup entry.");
          }
          expandedBytes += length;
        }
      }
      try (var input = zip.getInputStream(manifest)) {
        properties.load(input);
      }
      if (!hasDatabase || !"kiosk-csv-1".equals(properties.getProperty("format"))
          || !properties.getProperty("schema", "").matches("[a-z_][a-z0-9_]{0,62}")
          || !properties.getProperty("version", "").matches("[0-9]+(?:\\.[0-9]+)*")) {
        throw new IOException("Invalid backup manifest.");
      }
    }
  }
}
