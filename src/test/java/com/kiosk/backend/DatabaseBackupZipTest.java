package com.kiosk.backend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DatabaseBackupZipTest {
  @TempDir Path directory;

  @Test void keepsOnlyDatabaseEntriesFromNestedLegacyZip() throws Exception {
    var source = archive(Map.of(
        "old-backup/database/backup.properties", "format=kiosk-csv-1\nschema=public\nversion=42\n",
        "old-backup/database/locations.csv", "id,name\nstore,Store\n",
        "old-backup/images/work/photo.jpg", "photo",
        "old-backup/notes.sql", "SELECT 1;"));
    var output = directory.resolve("database.zip");
    DatabaseBackupZip.copyDatabase(source, output);
    try (var zip = new ZipFile(output.toFile())) {
      assertEquals(List.of("database/backup.properties", "database/locations.csv"),
          zip.stream().map(ZipEntry::getName).sorted().toList());
      assertEquals("42", DatabaseBackupZip.inspect(zip).metadata().getProperty("version"));
    }
  }

  private Path archive(Map<String, String> entries) throws Exception {
    var path = directory.resolve("uploaded.zip");
    try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
      for (var entry : entries.entrySet()) {
        zip.putNextEntry(new ZipEntry(entry.getKey()));
        zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
      }
    }
    return path;
  }
}
