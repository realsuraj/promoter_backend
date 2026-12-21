package com.kiosk.backend;

import org.postgresql.PGConnection;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Component
final class BackupArchive {
  void write(Path archive, Connection connection) throws IOException, InterruptedException, SQLException {
    try (var zip = new ZipOutputStream(Files.newOutputStream(archive, StandardOpenOption.CREATE_NEW))) {
      writeDatabase(zip, connection);
    }
  }

  private void writeDatabase(ZipOutputStream zip, Connection connection) throws IOException, SQLException, InterruptedException {
    String schema = connection.getSchema();
    zip.putNextEntry(new ZipEntry(SqlDatabaseBackup.ENTRY));
    SqlDatabaseBackup.writeLine(zip, SqlDatabaseBackup.HEADER);
    SqlDatabaseBackup.writeLine(zip, "-- schema=" + schema);
    SqlDatabaseBackup.writeLine(zip, "-- version=" + BackupDatabase.version(connection, schema));

    var copy = connection.unwrap(PGConnection.class).getCopyAPI();
    for (var table : BackupDatabase.tables(connection, schema).entrySet()) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
      SqlDatabaseBackup.writeLine(zip, "-- table=" + table.getKey());
      SqlDatabaseBackup.writeLine(zip, SqlDatabaseBackup.copyFrom(table.getValue()) + ";");
      copy.copyOut("COPY " + table.getValue()
          + " TO STDOUT WITH (FORMAT TEXT, ENCODING 'UTF8')", zip);
      SqlDatabaseBackup.writeLine(zip, "\\.");
    }
    for (var sequence : BackupDatabase.sequences(connection, schema).entrySet()) {
      try (var statement = connection.createStatement();
           var row = statement.executeQuery("SELECT last_value, is_called FROM "
               + sequence.getValue().qualifiedName())) {
        row.next();
        long next = row.getLong(1);
        if (row.getBoolean(2)) next = Math.addExact(next, sequence.getValue().increment());
        SqlDatabaseBackup.writeLine(zip, "-- sequence=" + sequence.getKey());
        SqlDatabaseBackup.writeLine(zip, "ALTER SEQUENCE " + sequence.getValue().qualifiedName() + " RESTART WITH " + next + ";");
      }
    }
    zip.closeEntry();
  }
}
