package com.kiosk.backend;

import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

record DatabaseBackupZip(Properties metadata, ZipEntry sql, ZipEntry nativeDump, Map<String, ZipEntry> legacy) {
  private static final String MANIFEST = "database/backup.properties";
  private static final String NATIVE_DUMP = "database.dump";
  private static final long MAX_DATABASE_BYTES = 512L * 1024 * 1024;

  static DatabaseBackupZip inspect(ZipFile zip) throws IOException {
    String legacyPrefix = null;
    ZipEntry sql = null;
    ZipEntry nativeDump = null;
    boolean multipleSql = false;
    boolean multipleDumps = false;
    var entries = zip.entries();
    while (entries.hasMoreElements()) {
      var entry = entries.nextElement();
      if (entry.isDirectory()) continue;
      String name = entry.getName();
      if (name.equals(MANIFEST) || name.endsWith("/" + MANIFEST)) {
        if (legacyPrefix != null) throw new IOException("Multiple legacy database backups in the ZIP.");
        legacyPrefix = name.substring(0, name.length() - MANIFEST.length());
      } else if (name.toLowerCase(Locale.ROOT).endsWith(".sql")) {
        try (var input = entryStream(zip, entry)) {
          byte[] signature = input.readNBytes(SqlDatabaseBackup.HEADER.length());
          if (SqlDatabaseBackup.HEADER.equals(new String(signature, StandardCharsets.US_ASCII))) {
            multipleSql |= sql != null;
            sql = entry;
          }
        }
      } else if (name.toLowerCase(Locale.ROOT).endsWith(".dump")) {
        try (var input = entryStream(zip, entry)) {
          if ("PGDMP".equals(new String(input.readNBytes(5), StandardCharsets.US_ASCII))) {
            multipleDumps |= nativeDump != null;
            nativeDump = entry;
          }
        }
      }
    }
    if (multipleSql || multipleDumps || (sql != null && legacyPrefix != null)
        || (nativeDump != null && (sql != null || legacyPrefix != null))) {
      throw new IOException("The ZIP contains multiple database backups. Choose a ZIP with one backup.");
    }
    if (legacyPrefix != null) {
      var legacy = new LinkedHashMap<String, ZipEntry>();
      entries = zip.entries();
      while (entries.hasMoreElements()) {
        var entry = entries.nextElement();
        if (entry.isDirectory() || !entry.getName().startsWith(legacyPrefix)) continue;
        String name = entry.getName().substring(legacyPrefix.length());
        if ((name.equals(MANIFEST) || name.matches("database/[a-z_][a-z0-9_]{0,62}\\.csv"))
            && legacy.putIfAbsent(name, entry) != null) {
          throw new IOException("Duplicate database entry in the ZIP.");
        }
      }
      var manifest = legacy.get(MANIFEST);
      if (manifest.getSize() < 1 || manifest.getSize() > 65536 || legacy.size() < 2) {
        throw new IOException("The legacy ZIP is missing its database backup.");
      }
      checkSize(legacy.values());
      var metadata = new Properties();
      try (var input = entryStream(zip, manifest)) {
        metadata.load(input);
      } catch (IllegalArgumentException invalid) {
        throw new IOException("Invalid legacy backup metadata.", invalid);
      }
      if (!"kiosk-csv-1".equals(metadata.getProperty("format"))
          || !metadata.getProperty("schema", "").matches("[a-z_][a-z0-9_]{0,62}")
          || !metadata.getProperty("version", "").matches("[0-9]+(?:\\.[0-9]+)*")) {
        throw new IOException("Invalid legacy backup metadata.");
      }
      return new DatabaseBackupZip(metadata, null, null, legacy);
    }
    if (nativeDump != null) {
      checkSize(List.of(nativeDump));
      return new DatabaseBackupZip(new Properties(), null, nativeDump, Map.of());
    }
    if (sql == null) throw new IOException("The ZIP does not contain a supported UDI database backup.");
    checkSize(List.of(sql));
    try (var reader = sqlReader(zip, sql)) {
      return new DatabaseBackupZip(SqlDatabaseBackup.readHeader(reader), sql, null, Map.of());
    }
  }

  static void copyDatabase(Path source, Path output) throws IOException {
    try (var zip = new ZipFile(source.toFile());
         var destination = new ZipOutputStream(Files.newOutputStream(output))) {
      var backup = inspect(zip);
      var selected = backup.legacy;
      if (backup.sql != null) selected = Map.of(SqlDatabaseBackup.ENTRY, backup.sql);
      if (backup.nativeDump != null) selected = Map.of(NATIVE_DUMP, backup.nativeDump);
      for (var selectedEntry : selected.entrySet()) {
        var entry = selectedEntry.getValue();
        destination.putNextEntry(new ZipEntry(selectedEntry.getKey()));
        try (var input = entryStream(zip, entry)) {
          input.transferTo(destination);
        }
        destination.closeEntry();
      }
    }
    try (var zip = new ZipFile(output.toFile())) {
      var backup = inspect(zip);
      if (backup.sql != null) {
        try (var reader = sqlReader(zip, backup.sql)) {
          SqlDatabaseBackup.readData(reader, SqlDatabaseBackup.readHeader(reader), null, null, null, null);
        } catch (SQLException impossible) {
          throw new IOException("Could not validate the database backup.", impossible);
        }
      }
    }
  }

  static BufferedReader sqlReader(ZipFile zip, ZipEntry entry) throws IOException {
    return new BufferedReader(new InputStreamReader(entryStream(zip, entry), StandardCharsets.UTF_8.newDecoder()));
  }

  static InputStream entryStream(ZipFile zip, ZipEntry entry) throws IOException {
    var checked = new CheckedInputStream(zip.getInputStream(entry), new CRC32());
    return new FilterInputStream(checked) {
      private long length;

      @Override public int read() throws IOException {
        int value = checked.read();
        verify(value == -1 ? -1 : 1);
        return value;
      }

      @Override public int read(byte[] bytes, int offset, int count) throws IOException {
        int read = checked.read(bytes, offset, count);
        verify(read);
        return read;
      }

      private void verify(int count) throws IOException {
        if (count >= 0) {
          length += count;
          if (length > entry.getSize()) throw new IOException("A database entry exceeds its declared size.");
        } else if (length != entry.getSize() || checked.getChecksum().getValue() != entry.getCrc()) {
          throw new IOException("The database backup is damaged.");
        }
      }
    };
  }

  private static void checkSize(Iterable<ZipEntry> entries) throws IOException {
    long total = 0;
    for (var entry : entries) {
      if (entry.getSize() < 0 || entry.getSize() > MAX_DATABASE_BYTES - total) {
        throw new IOException("The extracted database backup must be 512 MB or less.");
      }
      total += entry.getSize();
    }
  }

  ZipEntry table(String name) {
    return legacy.get("database/" + name + ".csv");
  }
}
