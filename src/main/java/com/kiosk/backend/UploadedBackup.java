package com.kiosk.backend;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

@Service
class UploadedBackup {
  record Archive(String filename, byte[] bytes) {}

  static final int MAX_UPLOAD_MB = 64;

  private final JdbcTemplate db;
  private final AuditEvents audit;

  UploadedBackup(JdbcTemplate db, AuditEvents audit) {
    this.db = db;
    this.audit = audit;
  }

  Archive download(Principal actor) throws IOException {
    var archive = db.query("SELECT filename, archive FROM uploaded_backup WHERE singleton",
        (row, index) -> new Archive(row.getString(1), row.getBytes(2)))
        .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No uploaded backup is available."));
    var staged = Files.createTempFile("udi-saved-backup-", ".zip");
    try {
      Files.write(staged, archive.bytes());
      byte[] bytes = databaseBytes(staged);
      audit.record(actor, AuditEvents.Action.EXPORT, AuditEvents.Resource.BACKUP, null, archive.filename(),
          Map.of("bytes", bytes.length, "source", "uploaded"));
      return new Archive(archive.filename(), bytes);
    } finally {
      Files.deleteIfExists(staged);
    }
  }

  private static byte[] databaseBytes(Path staged) throws IOException {
    var normalized = Files.createTempFile("udi-database-backup-", ".zip");
    try {
      try {
        DatabaseBackupZip.copyDatabase(staged, normalized);
      } catch (IOException invalid) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "Choose an intact ZIP containing a UDI database backup. The extracted database must be 512 MB or less.", invalid);
      }
      return Files.readAllBytes(normalized);
    } finally {
      Files.deleteIfExists(normalized);
    }
  }
}
