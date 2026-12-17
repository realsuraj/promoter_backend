package com.kiosk.backend;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Component
final class BackupArchive {
  private final String jdbcUrl;
  private final String username;
  private final String password;
  private final Path images;

  BackupArchive(@Value("${spring.datasource.url}") String jdbcUrl,
                @Value("${spring.datasource.username}") String username,
                @Value("${spring.datasource.password}") String password,
                @Value("${kiosk.promoter-images-dir}") String images) {
    this.jdbcUrl = jdbcUrl;
    this.username = username;
    this.password = password;
    this.images = Path.of(images).toAbsolutePath().normalize();
  }

  void write(Path dump, Path archive) throws IOException, InterruptedException {
    var database = URI.create(jdbcUrl.substring("jdbc:".length()));
    if (!"postgresql".equals(database.getScheme()) || database.getHost() == null
        || database.getPath() == null || database.getPath().length() <= 1) {
      throw new IOException("The backup requires a PostgreSQL connection URL with a host and database.");
    }
    var settings = query(database.getRawQuery());
    var command = new ArrayList<>(List.of("pg_dump", "--format=custom", "--no-password",
        "--lock-wait-timeout=30s", "--file=" + dump));
    // Production shares a database with other applications. Export only the configured kiosk schema.
    if (settings.containsKey("currentSchema")) {
      command.add("--strict-names");
      for (String schema : settings.get("currentSchema").split(",", -1)) {
        if (schema.isBlank()) throw new IOException("The backup database schema is empty.");
        command.add("--schema=\"" + schema.strip().replace("\"", "\"\"") + "\"");
      }
    }

    var environment = new HashMap<>(Map.of("PGHOST", database.getHost(),
        "PGPORT", Integer.toString(database.getPort() < 0 ? 5432 : database.getPort()),
        "PGDATABASE", database.getPath().substring(1), "PGUSER", username, "PGPASSWORD", password,
        "PGCONNECT_TIMEOUT", "10", "PGSSLMODE", settings.getOrDefault("sslmode",
            "true".equalsIgnoreCase(settings.get("ssl")) ? "verify-full" : "prefer")));
    for (String option : List.of("sslcert", "sslkey", "sslrootcert", "sslcrl")) {
      if (settings.containsKey(option)) environment.put("PG" + option.toUpperCase(java.util.Locale.ROOT), settings.get(option));
    }
    run(command, environment);
    run(List.of("pg_restore", "--exit-on-error", "--file=-", dump.toString()), Map.of());

    try (var zip = new ZipOutputStream(Files.newOutputStream(archive, StandardOpenOption.CREATE_NEW))) {
      zip.setLevel(0); // The database dump and JPEGs are already compressed.
      add(zip, "database.dump", dump);
      for (String category : List.of("profile", "work")) {
        Path directory = images.resolve(category);
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) continue;
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid photo directory.");
        try (var photos = Files.newDirectoryStream(directory, "*.jpg")) {
          for (Path photo : photos) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (Files.isRegularFile(photo, LinkOption.NOFOLLOW_LINKS)) {
              add(zip, "images/" + category + "/" + photo.getFileName(), photo);
            }
          }
        }
      }
    }
  }

  private static Map<String, String> query(String query) {
    var result = new HashMap<String, String>();
    if (query != null) for (String parameter : query.split("&")) {
      String[] parts = parameter.split("=", 2);
      result.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
          parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "");
    }
    return result;
  }

  private static void run(List<String> command, Map<String, String> environment)
      throws IOException, InterruptedException {
    var builder = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD);
    builder.environment().putAll(environment);
    var process = builder.start();
    try {
      if (!process.waitFor(10, TimeUnit.MINUTES)) throw new IOException(command.get(0) + " timed out.");
      if (process.exitValue() != 0) throw new IOException(command.get(0) + " failed with exit code " + process.exitValue());
    } finally {
      if (process.isAlive()) process.destroyForcibly();
    }
  }

  private static void add(ZipOutputStream zip, String name, Path file) throws IOException {
    try (var source = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
      zip.putNextEntry(new ZipEntry(name));
      source.transferTo(zip);
      zip.closeEntry();
    }
  }
}
