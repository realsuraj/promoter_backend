package com.kiosk.backend;

import org.postgresql.PGConnection;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Component
final class BackupArchive {
  private final DataSource database;
  private final Path images;

  BackupArchive(DataSource database,
                @Value("${kiosk.promoter-images-dir}") String images) {
    this.database = database;
    this.images = Path.of(images).toAbsolutePath().normalize();
  }

  void write(Path archive) throws IOException, InterruptedException {
    try (var zip = new ZipOutputStream(Files.newOutputStream(archive, StandardOpenOption.CREATE_NEW))) {
      writeDatabase(zip);
      writePhotos(zip);
    }
  }

  void write(Path archive, Connection connection) throws IOException, InterruptedException, SQLException {
    try (var zip = new ZipOutputStream(Files.newOutputStream(archive, StandardOpenOption.CREATE_NEW))) {
      writeDatabase(zip, connection);
      writePhotos(zip);
    }
  }

  private void writePhotos(ZipOutputStream zip) throws IOException, InterruptedException {
    for (String category : List.of("profile", "work")) {
      Path directory = images.resolve(category);
      if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) continue;
      if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid photo directory.");
      try (var photos = Files.newDirectoryStream(directory, "*.jpg")) {
        for (Path photo : photos) {
          if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
          String entry = "images/" + category + "/" + photo.getFileName();
          if (BackupDatabase.PHOTO.matcher(entry).matches() && Files.isRegularFile(photo, LinkOption.NOFOLLOW_LINKS)) {
            zip.putNextEntry(new ZipEntry(entry));
            try (var source = Files.newInputStream(photo, LinkOption.NOFOLLOW_LINKS)) {
              source.transferTo(zip);
            }
            zip.closeEntry();
          }
        }
      }
    }
  }

  private void writeDatabase(ZipOutputStream zip) throws IOException, InterruptedException {
    try (var connection = database.getConnection()) {
      connection.setReadOnly(true);
      connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
      connection.setAutoCommit(false);
      writeDatabase(zip, connection);
      connection.commit();
    } catch (SQLException error) {
      throw new IOException("Could not export the kiosk database.", error);
    }
  }

  private void writeDatabase(ZipOutputStream zip, Connection connection) throws IOException, SQLException, InterruptedException {
    String schema = connection.getSchema();
    var metadata = new Properties();
    metadata.setProperty("format", "kiosk-csv-1");
    metadata.setProperty("schema", schema);
    metadata.setProperty("version", BackupDatabase.version(connection, schema));

    var copy = connection.unwrap(PGConnection.class).getCopyAPI();
    for (String table : BackupDatabase.tables(connection, schema)) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
      zip.putNextEntry(new ZipEntry("database/" + table + ".csv"));
      copy.copyOut("COPY " + BackupDatabase.name(schema, table)
          + " TO STDOUT WITH (FORMAT CSV, HEADER TRUE, ENCODING 'UTF8')", zip);
      zip.closeEntry();
    }
    for (var sequence : BackupDatabase.sequences(connection, schema).entrySet()) {
      try (var statement = connection.createStatement();
           var row = statement.executeQuery("SELECT last_value, is_called FROM "
               + BackupDatabase.name(schema, sequence.getKey()))) {
        row.next();
        long next = row.getLong(1);
        if (row.getBoolean(2)) next = Math.addExact(next, sequence.getValue());
        metadata.setProperty("sequence." + sequence.getKey(), Long.toString(next));
      }
    }
    zip.putNextEntry(new ZipEntry("database/backup.properties"));
    metadata.store(zip, null);
    zip.closeEntry();
  }
}
